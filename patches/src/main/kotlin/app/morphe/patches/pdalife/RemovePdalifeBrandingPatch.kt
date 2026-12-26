package app.morphe.patches.pdalife

import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.ResourcePatchContext
import app.morphe.patcher.patch.resourcePatch
import java.io.File
import kotlin.jvm.JvmField
import kotlin.math.min

/**
 * Remove the PDALIFE banner and toast injected by pdalife.com into its modded APKs.
 *
 * PATCH STRATEGY (surgical, keeps the app working):
 *   - lib/arm64-v8a/libPDALIFE.so is left COMPLETELY intact except for NOP-ing
 *     the hook-installer function entries. JNI_OnLoad runs fully, so RegisterNatives
 *     registers all native methods (including com.android.support.Main.tst()) and
 *     the app does not crash.
 *   - assets/PDALIFE.conf and assets/PDALIFE.bin are left COMPLETELY intact. Valid
 *     config means the PDALIFE background thread does not crash with JNI errors.
 *   - Hook-installer functions (mprotect+memcpy inline hook installation) have their
 *     entry replaced with ARM64 `ret`, so inline banner/toast hooks are never installed.
 *   - Hook installer entry points are identified per-game by matching the .so build ID
 *     against a table of known offsets.
 *
 * Nothing in the mods' own single-player modifications is touched.
 */
@Suppress("DEPRECATION")
@JvmField
val removePdalifeBrandingPatch: Patch<ResourcePatchContext> = resourcePatch(
    name = "Remove PDALIFE banner and toast",
    description = "Universal patch: Keeps libPDALIFE.so and PDALIFE config assets intact (no crash). NOPs the mprotect-based hook-installer functions so PDALIFE inline hooks are never installed — no banner, no toast. Hook installer offsets are matched per-game via .so build ID.",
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

        // --- 2. Identify game by .so build ID ---
        val buildId = findBuildId(soBytes)
            ?: throw PatchException("Cannot read build ID from $soPath")
        val hookAddrs = HOOK_INSTALLER_OFFSETS[buildId]
            ?: throw PatchException("Unknown build ID $buildId — cannot determine hook installer offsets")

        // --- 3. NOP hook-installer function entries ---
        val retBytes = byteArrayOf(0xc0.toByte(), 0x03.toByte(), 0x5f.toByte(), 0xd6.toByte())
        for (vaddr in hookAddrs) {
            val fileOffset = vaddrToFileOffset(soBytes, vaddr.toLong())
                ?: throw PatchException("Hook installer at 0x${vaddr.toString(16).padStart(8, '0')} not found in $soPath")
            if (fileOffset + 4 > soBytes.size) {
                throw PatchException("Hook installer at 0x${vaddr.toString(16).padStart(8, '0')} extends beyond end of $soPath")
            }
            // Verify this is a function prologue (sub sp, sp, #imm) before NOP-ing
            val instr = readU32(soBytes, fileOffset)
            if ((instr and 0xFFC003FF.toInt()) != 0xD1000000.toInt()) {
                throw PatchException("Hook installer at 0x${vaddr.toString(16).padStart(8, '0')} is not a function prologue — build ID mismatch")
            }
            for (j in retBytes.indices) {
                soBytes[fileOffset + j] = retBytes[j]
            }
        }
        soFile.writeBytes(soBytes)
    }
}

// Known hook-installer offsets per game, keyed by .so build ID prefix.
// Offsets are virtual addresses (= file offsets, since PT_LOAD maps 0x0 -> 0x0).
private val HOOK_INSTALLER_OFFSETS: Map<String, List<Int>> = mapOf(
    // Slime Rancher 1.1.1103
    "138f984c314ecee49b3819c2d31cd008b14056a8" to listOf(0x8bb9c, 0x8bfbc, 0x8c0fc),
    // Don't Starve Pocket 1.19.22
    "8cf6ca236a969a6512853a17ab335b6f7111505e" to listOf(0x8bbd4, 0x8bff4, 0x8d0a0),
    // World of Goo 2 1.0.29878322
    "1b807c32a7164b8e7dd938d193eec530bd9050c5" to listOf(0x8b624),
    // Subnautica 1.22.83811
    "8640cc2312125e48aabc7b1b02a6ed9aa2053cc8" to listOf(0x8c09c, 0x8c4bc, 0x8d568),
)

/** Read the .note.gnu.build-id from an ELF64 shared object. */
private fun findBuildId(so: ByteArray): String? {
    if (so.size < 64) return null
    if (so[0] != 0x7f.toByte() || so[1] != 'E'.toByte() ||
        so[2] != 'L'.toByte() || so[3] != 'F'.toByte()) return null
    if (so[4] != 2.toByte()) return null // ELF64

    val e_shoff = readU64(so, 0x28)
    val e_shentsize = readU16(so, 0x3a).toInt()
    val e_shnum = readU16(so, 0x3c).toInt()
    val e_shstrndx = readU16(so, 0x3e).toInt()
    if (e_shoff == 0L || e_shentsize == 0) return null

    // Parse section headers to find .note.gnu.build-id and .dynstr
    class Sec(val nameOff: Int, val type: Int, val offset: Long, val size: Long)
    val sections = mutableListOf<Sec>()
    var shstrTab: ByteArray? = null

    for (i in 0 until e_shnum) {
        val sh = e_shoff + i.toLong() * e_shentsize
        if (sh + 64 > so.size.toLong()) break
        sections.add(Sec(
            readU32(so, sh.toInt()).toInt(),
            readU32(so, (sh + 4).toInt()).toInt(),
            readU64(so, (sh + 24).toInt()),
            readU64(so, (sh + 32).toInt())
        ))
        if (i == e_shstrndx) {
            val s = sections.last()
            shstrTab = so.copyOfRange(s.offset.toInt(), (s.offset + s.size).toInt().coerceAtMost(so.size))
        }
    }

    fun secName(off: Int): String {
        if (shstrTab == null) return ""
        var p = off
        while (p < shstrTab.size && shstrTab[p].toInt() != 0) p++
        return String(shstrTab, off, p - off, Charsets.UTF_8)
    }

    // Find .note.gnu.build-id
    for (sec in sections) {
        if (secName(sec.nameOff) == ".note.gnu.build-id") {
            val noteData = so.copyOfRange(sec.offset.toInt(), (sec.offset + sec.size).toInt().coerceAtMost(so.size))
            // Note header: namesz(4) descsz(4) type(4) name("GNU\0") desc(build ID bytes)
            if (noteData.size < 16) return null
            val namesz = readU32(noteData, 0).toInt()
            val descsz = readU32(noteData, 4).toInt()
            val noteType = readU32(noteData, 8).toInt()
            if (noteType != 3) return null // NT_GNU_BUILD_ID = 3
            var nameOffset = 12
            var nameEnd = nameOffset + namesz
            var descEnd = nameEnd + ((descsz + 3) and 0xFFFFFFFC.toInt())
            if (descEnd > noteData.size) return null
            val buildIdBytes = noteData.copyOfRange(nameEnd, descEnd)
            return buildIdBytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }
    }
    return null
}

/** Map a virtual address to a file offset via PT_LOAD headers. */
private fun vaddrToFileOffset(so: ByteArray, vaddr: Long): Int? {
    if (so.size < 64) return null
    if (so[0] != 0x7f.toByte() || so[1] != 'E'.toByte() ||
        so[2] != 'L'.toByte() || so[3] != 'F'.toByte()) return null
    if (so[4] != 2.toByte()) return null

    val e_phoff = readU64(so, 0x20)
    val e_phentsize = readU16(so, 0x36).toInt()
    val e_phnum = readU16(so, 0x38).toInt()
    if (e_phoff == 0L || e_phoff > so.size.toLong() || e_phentsize == 0) return null

    val maxPhnum = ((so.size - e_phoff) / e_phentsize).toInt()
    var i = 0
    val phnum = min(e_phnum, maxPhnum)
    while (i < phnum) {
        val ph = e_phoff + i.toLong() * e_phentsize
        if (ph + 56 > so.size.toLong()) break
        if (readU32(so, ph.toInt()) == 1) { // PT_LOAD
            val p_offset = readU64(so, (ph + 8).toInt())
            val p_vaddr = readU64(so, (ph + 16).toInt())
            val p_memsz = readU64(so, (ph + 32).toInt())
            if (p_vaddr <= vaddr && vaddr < p_vaddr + p_memsz) {
                return (p_offset + (vaddr - p_vaddr)).toInt()
            }
        }
        i++
    }
    return null
}

private fun readU16(data: ByteArray, off: Int): Int =
    (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8)

private fun readU32(data: ByteArray, off: Int): Int =
    (data[off].toInt() and 0xFF) or
        (data[off + 1].toInt() and 0xFF) shl 8 or
        (data[off + 2].toInt() and 0xFF) shl 16 or
        (data[off + 3].toInt() and 0xFF) shl 24

private fun readU64(data: ByteArray, off: Int): Long =
    (readU32(data, off).toLong() and 0xFFFFFFFFL) or
        ((readU32(data, off + 4).toLong() and 0xFFFFFFFFL) shl 32)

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
