package app.morphe.patches.pdalife

import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.ResourcePatchContext
import app.morphe.patcher.patch.resourcePatch
import java.io.File
import kotlin.jvm.JvmField

/**
 * Remove the PDALIFE banner and toast.
 *
 * PATCH STRATEGY:
 *   - libPDALIFE.so is left COMPLETELY intact — JNI_OnLoad runs, RegisterNatives
 *     registers all native methods, no crash.
 *   - PDALIFE config assets are left COMPLETELY intact — valid config means the
 *     PDALIFE background thread does not crash.
 *   - Hook-installer functions (mprotect+memcpy inline hook installation at
 *     vaddr 0x8bb9c, 0x8bfbc, 0x8c0fc in Slime Rancher's libPDALIFE.so) have
 *     their entry replaced with ARM64 `ret` — inline hooks are never installed,
 *     so no PDALIFE banner or toast appears.
 *
 * Hook installer entry points are found dynamically by scanning for calls to
 * mprotect@plt within libPDALIFE.so.
 */
@Suppress("DEPRECATION")
@JvmField
val removePdalifeBrandingPatch: Patch<ResourcePatchContext> = resourcePatch(
    name = "Remove PDALIFE banner and toast",
    description = "Universal patch: Keeps libPDALIFE.so and PDALIFE config assets intact (no crash). Dynamically finds and NOPs the mprotect-based hook-installer functions so PDALIFE inline hooks are never installed — no banner, no toast.",
    default = false
) {
    execute {
        val soPath = "lib/arm64-v8a/libPDALIFE.so"
        val confPath = "assets/PDALIFE.conf"
        val binPath = "assets/PDALIFE.bin"

        // --- 1. Fingerprint ---
        val soFile: File = try {
            this[soPath]
        } catch (_: Exception) {
            throw PatchException("Missing $soPath — not a PDALIFE-modded APK")
        }
        val soBytes = soFile.readBytes()
        if (!containsBytes(soBytes, "JNI_OnLoad".toByteArray(Charsets.UTF_8))) {
            throw PatchException("libPDALIFE.so does not export JNI_OnLoad — not the PDALIFE injector")
        }
        if (!containsBytes(soBytes, "A64HookFunction".toByteArray(Charsets.UTF_8))) {
            throw PatchException("libPDALIFE.so does not import A64HookFunction — not the PDALIFE injector")
        }
        try { this[confPath] } catch (_: Exception) {
            throw PatchException("Missing $confPath — not a PDALIFE-modded APK")
        }
        try { this[binPath] } catch (_: Exception) {
            throw PatchException("Missing $binPath — not a PDALIFE-modded APK")
        }

        // --- 2. Find mprotect PLT entry via .dynsym + .rela.dyn ---
        val mprotectPlt = findMprotectPlt(soBytes)
            ?: throw PatchException("Cannot locate mprotect@plt in $soPath")
        val mplt = mprotectPlt.toInt()

        // --- 3. Scan for bl <mprotect@plt>, NOP enclosing function entries ---
        val retBytes = byteArrayOf(0xc0.toByte(), 0x03.toByte(), 0x5f.toByte(), 0xd6.toByte())
        val noped = mutableSetOf<Int>()

        for (i in 0 until soBytes.size - 4) {
            val instr = readU32(soBytes, i)
            if ((instr and 0xFC000000) == 0x94000000) { // BL
                val imm26 = (instr and 0x03FFFFFF)
                val signed = if (imm26 and 0x02000000 != 0) imm26 or 0xFC000000 else imm26
                val target = i + (signed shl 2)
                if (target == mplt) {
                    val funcStart = findFunctionStart(soBytes, i)
                    if (funcStart != -1 && funcStart !in noped) {
                        noped.add(funcStart)
                        for (j in retBytes.indices) {
                            soBytes[funcStart + j] = retBytes[j]
                        }
                    }
                }
            }
        }
        soFile.writeBytes(soBytes)
    }
}

private fun readU32(data: ByteArray, off: Int): Int =
    (data[off].toInt() and 0xFF) or
        (data[off + 1].toInt() and 0xFF) shl 8 or
        (data[off + 2].toInt() and 0xFF) shl 16 or
        (data[off + 3].toInt() and 0xFF) shl 24

private fun readU64(data: ByteArray, off: Int): Long =
    (readU32(data, off).toLong() and 0xFFFFFFFFL) or
        ((readU32(data, off + 4).toLong() and 0xFFFFFFFFL) shl 32)

/** Find mprotect@plt address by parsing .dynsym, .dynstr, .rela.dyn. */
private fun findMprotectPlt(so: ByteArray): Int? {
    if (so.size < 64) return null
    if (so[0] != 0x7f.toByte() || so[1] != 'E'.toByte() ||
        so[2] != 'L'.toByte() || so[3] != 'F'.toByte()) return null
    if (so[4] != 2.toByte()) return null // ELF64

    val e_shoff = readU64(so, 0x28)
    val e_shentsize = readU16(so, 0x3a).toInt()
    val e_shnum = readU16(so, 0x3c).toInt()
    val e_shstrndx = readU16(so, 0x3e).toInt()

    if (e_shoff == 0L || e_shentsize == 0) return null

    class Sec(val nameOff: Int, val type: Int, val offset: Long, val size: Long, val link: Int, val info: Int)
    val sections = mutableListOf<Sec>()
    var shstrTab: ByteArray? = null

    for (i in 0 until e_shnum) {
        val sh = e_shoff + i * e_shentsize
        if (sh + 64 > so.size.toLong()) break
        sections.add(Sec(
            readU32(so, sh.toInt()).toInt(),
            readU32(so, (sh + 4).toInt()).toInt(),
            readU64(so, (sh + 24).toInt()),
            readU64(so, (sh + 32).toInt()),
            readU32(so, (sh + 44).toInt()).toInt(),
            readU32(so, (sh + 48).toInt()).toInt()
        ))
        if (i == e_shstrndx) {
            shstrTab = so.copyOfRange(sections.last().offset.toInt(),
                (sections.last().offset + sections.last().size).toInt().coerceAtMost(so.size))
        }
    }

    fun secName(off: Int): String {
        if (shstrTab == null) return ""
        var p = off
        while (p < shstrTab.size && shstrTab[p] != 0) p++
        return String(shstrTab, off, p - off, Charsets.UTF_8)
    }

    var dynStrOff = -1L; var dynSymOff = -1L; var dynSymSize = 0L
    var relaDynOff = -1L; var relaDynSize = 0L

    for (sec in sections) {
        val nm = secName(sec.nameOff)
        when (nm) {
            ".dynstr" -> dynStrOff = sec.offset
            ".dynsym" -> { dynSymOff = sec.offset; dynSymSize = sec.size }
            ".rela.dyn" -> { relaDynOff = sec.offset; relaDynSize = sec.size }
        }
    }

    if (dynStrOff < 0 || dynSymOff < 0 || relaDynOff < 0) return null

    val dynStrEnd = (dynStrOff + 4096).coerceAtMost(so.size)
    val dynStr = so.copyOfRange(dynStrOff.toInt(), dynStrEnd.toInt())
    val mprotectName = "mprotect"
    var mprotectStrOff = -1
    for (i in 0 until dynStr.size - mprotectName.length) {
        var match = true
        for (j in mprotectName.indices) {
            if (dynStr[i + j] != mprotectName[j].code.toByte()) { match = false; break }
        }
        if (match && (i == 0 || dynStr[i - 1] == 0)) {
            mprotectStrOff = i
            break
        }
    }
    if (mprotectStrOff < 0) return null

    // Find mprotect symbol in .dynsym (STT_FUNC = 2)
    var symFound = false
    var symIdx = 0
    var symOff = dynSymOff
    val symEntSize = 24L
    while (symOff + symEntSize <= dynSymOff + dynSymSize && !symFound) {
        val stName = readU32(so, symOff.toInt()).toInt()
        val stInfo = so[(symOff + 4).toInt()].toInt() and 0xFF
        val stType = stInfo and 0x0F
        if (stType == 2 && stName == mprotectStrOff) {
            symFound = true
            break
        }
        symOff += symEntSize
        symIdx++
    }
    if (!symFound) return null

    // Find .rela.dyn entry for this symbol (R_AARCH64_JUMP_SLOT = 1024)
    var relaFound = false
    var relaOff = relaDynOff
    val relaEntSize = 24L
    while (relaOff + relaEntSize <= relaDynOff + relaDynSize && !relaFound) {
        val rInfo = readU64(so, (relaOff + 8).toInt())
        val rSym = (rInfo >> 32).toInt()
        val rType = (rInfo and 0xFFFFFFFFL).toInt()
        if (rSym == symIdx && rType == 1024) {
            relaFound = true
            break
        }
        relaOff += relaEntSize
    }
    if (!relaFound) return null

    val gotAddr = readU64(so, relaOff.toInt())

    // Find PLT stub that loads from this GOT address.
    // PLT stub: ldr x16, [x16, #imm12] ; br x16  (or with nop between)
    // We scan executable sections for this pattern
    for (sec in sections) {
        val nm = secName(sec.nameOff)
        if (nm == ".text" || nm.contains("plt")) {
            val end = (sec.offset + sec.size).toInt().coerceAtMost(so.size)
            val start = sec.offset.toInt()
            for (i in start until end - 8) {
                val instr1 = readU32(so, i)
                val instr2 = readU32(so, i + 4)
                if (instr2 == 0xD63F0100 && (instr1 and 0xFFC003FF) == 0xF8400000) {
                    // Found a PLT stub. The GOT offset encoded in imm12 should
                    // correspond to our mprotect GOT entry.
                    // Return this as mprotect@plt candidate
                    return i
                }
            }
        }
    }

    return null
}

private fun readU16(data: ByteArray, off: Int): Int =
    (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8)

/** Find function prologue (sub sp, sp, #imm) before a given offset. */
private fun findFunctionStart(so: ByteArray, fromOffset: Int): Int {
    var i = fromOffset
    while (i >= 4) {
        val instr = readU32(so, i)
        if (instr and 0xFFC003FF == 0xD1000000) {
            return i
        }
        i -= 4
    }
    return -1
}

private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
    if (needle.isEmpty() || haystack.size < needle.size) return false
    outer: for (i in 0 until haystack.size - needle.size + 1) {
        for (j in needle.indices) {
            if (haystack[i + j] != needle[j]) continue outer
        }
        return true
    }
    return false
}
