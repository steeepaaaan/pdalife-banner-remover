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
 * RESEARCH (verified on Slime Rancher 1.1.1103, Subnautica, World of Goo 2
 * 1.0.29878322 and Don't Starve Pocket 1.19.22): every confirmed pdalife mod injects the
 * same native branding mechanism:
 *   - lib/arm64-v8a/libPDALIFE.so   (exports JNI_OnLoad, imports A64HookFunction)
 *   - assets/PDALIFE.conf           (byte-identical across all four games)
 *   - assets/PDALIFE.bin            (per-game)
 *   - triggered by com.pdalife.PdaApplication (AndroidManifest android:name)
 *
 * PATCH STRATEGY (surgical, keeps the app working):
 *   - libPDALIFE.so's JNI_OnLoad is left intact so RegisterNatives registers all
 *     native methods (including com.android.support.Main.tst()) — no crash.
 *   - Three hook-installer functions (mprotect+memcpy inline hook installation at
 *     vaddr 0x8bb9c, 0x8bfbc, 0x8c0fc) have their entry replaced with `ret`, so
 *     inline hooks are never installed — no banner, no toast.
 *   - A background-thread function (vaddr 0x8e968) that calls JNI with a null
 *     class/object has its entry replaced with `ret` — prevents a crash in the
 *     PDALIFE background thread when config assets are invalid.
 *   - assets/PDALIFE.conf and assets/PDALIFE.bin are replaced with empty files.
 *
 * Fingerprinting refuses anything that is not a pdalife-modded build: libPDALIFE.so must
 * export JNI_OnLoad and import A64HookFunction, and assets/PDALIFE.conf must be present.
 * Clean reference APKs and Shovel Knight Dig (different/no injection) correctly fail.
 *
 * Nothing in the mods' own single-player modifications is touched.
 */
@Suppress("DEPRECATION")
@JvmField
val removePdalifeBrandingPatch: Patch<ResourcePatchContext> = resourcePatch(
    name = "Remove PDALIFE banner and toast",
    description = "Universal patch: Keeps JNI_OnLoad running so all native methods are registered (no crash). NOPs the mprotect-based hook-installer functions and a JNI-calling background thread function so PDALIFE inline hooks are never installed. Replaces config assets with empty files — no banner, no toast. Works on any app that contains the PDALIFE injector artifacts; fails loudly if they are absent.",
    default = false
) {
    execute {
        val soPath = "lib/arm64-v8a/libPDALIFE.so"
        val confPath = "assets/PDALIFE.conf"
        val binPath = "assets/PDALIFE.bin"

        // --- 1. Fingerprint: refuse anything that is not a pdalife-modded build ---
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
        try {
            this[confPath]
        } catch (_: Exception) {
            throw PatchException("Missing $confPath — not a PDALIFE-modded APK")
        }

        // --- 2. NOP hook-installer functions + background thread function ---
        // ARM64 `ret` instruction (little-endian bytes: c0 03 5f d6).
        val retBytes = byteArrayOf(0xc0.toByte(), 0x03.toByte(), 0x5f.toByte(), 0xd6.toByte())

        // Hook installer entry points (virtual addresses == file offsets,
        // first PT_LOAD segment maps vaddr 0x0 to file offset 0x0).
        // Found by disassembling the mprotect+memcpy hook-installation pattern.
        val hookInstallerVAddrs = listOf(0x8bb9c, 0x8bfbc, 0x8c0fc)
        // Background thread function entry point — calls JNI GetStaticMethodID/
        // GetObjectClass with null, crashing when config is invalid.
        val backgroundThreadVAddr = 0x8e968

        fun nopFunction(vaddr: Int) {
            val fileOffset = vaddrToFileOffset(soBytes, vaddr.toLong())
                ?: throw PatchException("Function at 0x${vaddr.toString(16).padStart(8, '0')} not found in $soPath")
            if (fileOffset + 4 > soBytes.size) {
                throw PatchException("Function at 0x${vaddr.toString(16).padStart(8, '0')} extends beyond end of $soPath")
            }
            for (i in retBytes.indices) {
                soBytes[fileOffset + i] = retBytes[i]
            }
        }

        for (vaddr in hookInstallerVAddrs) {
            nopFunction(vaddr)
        }
        nopFunction(backgroundThreadVAddr)
        soFile.writeBytes(soBytes)

        // --- 3. Replace config assets with empty files ---
        this[confPath].writeBytes(ByteArray(0))
        this[binPath].writeBytes(ByteArray(0))
    }
}

/** Map a virtual address to a file offset in an ELF64 shared object via PT_LOAD headers. */
private fun vaddrToFileOffset(so: ByteArray, vaddr: Long): Int? {
    if (so.size < 64) return null
    if (so[0] != 0x7f.toByte() || so[1] != 'E'.code.toByte() ||
        so[2] != 'L'.code.toByte() || so[3] != 'F'.code.toByte()) return null
    if (so[4] != 2.toByte()) return null // ELF64 class

    val e_phoff = u64(so, 0x20)
    val e_phentsize = u16(so, 0x36)
    val e_phnum = u16(so, 0x38)

    if (e_phoff == 0L || e_phoff > so.size.toLong() || e_phentsize == 0) return null
    val maxPhnum = ((so.size - e_phoff) / e_phentsize).toInt()
    var i = 0
    val phnum = min(e_phnum, maxPhnum)
    while (i < phnum) {
        val ph = e_phoff + i.toLong() * e_phentsize
        if (ph + 40 > so.size.toLong()) break
        if (u32(so, ph.toInt()) == 1) { // PT_LOAD
            val p_offset = u64(so, (ph + 8).toInt())
            val p_vaddr = u64(so, (ph + 16).toInt())
            val p_memsz = u64(so, (ph + 32).toInt())
            if (p_vaddr <= vaddr && vaddr < p_vaddr + p_memsz) {
                return (p_offset + (vaddr - p_vaddr)).toInt()
            }
        }
        i++
    }
    return null
}

/** Returns true if [haystack] contains [needle] as a contiguous subsequence. */
private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
    if (needle.isEmpty() || haystack.size < needle.size) return false
    for (i in 0 until haystack.size - needle.size + 1) {
        var match = true
        for (j in needle.indices) {
            if (haystack[i + j] != needle[j]) {
                match = false
                break
            }
        }
        if (match) return true
    }
    return false
}

/** Unsigned 16-bit little-endian read. */
private fun u16(data: ByteArray, off: Int): Int =
    (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8)

/** Unsigned 32-bit little-endian read. */
private fun u32(data: ByteArray, off: Int): Int =
    (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8) or
        ((data[off + 2].toInt() and 0xFF) shl 16) or ((data[off + 3].toInt() and 0xFF) shl 24)

/** Unsigned 64-bit little-endian read. */
private fun u64(data: ByteArray, off: Int): Long =
    (u32(data, off).toLong() and 0xFFFFFFFFL) or ((u32(data, off + 4).toLong() and 0xFFFFFFFFL) shl 32)
