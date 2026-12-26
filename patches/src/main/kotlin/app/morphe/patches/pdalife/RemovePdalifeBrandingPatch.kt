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
 * JNI_OnLoad caches JNIEnv, runs setup, then installs AArch64 inline hooks via A64HookFunction;
 * those hooks show / schedule the PDALIFE banner and toast. Neutralizing JNI_OnLoad so it
 * returns JNI_VERSION_1_4 immediately prevents hook installation — no banner, no toast — while
 * keeping libPDALIFE.so in the APK so System.loadLibrary("PDALIFE") still resolves
 * (no UnsatisfiedLinkError). The now-dead config assets are removed too.
 *
 * UNIVERSAL PATCH: no compatibleWith() declarations, so Morphe Manager will offer it for any
 * app. The actual detection happens at patch time via fingerprinting — if the PDALIFE injector
 * artifacts are absent, the patch throws PatchException and fails loudly. This means clean APKs
 * and apps that use a different injection mechanism (e.g. Shovel Knight Dig) will correctly
 * reject this patch instead of being silently modified.
 *
 * The JNI_OnLoad file offset differs per build, so it is located at patch time through the ELF
 * dynamic symbol table (JNI_OnLoad is an exported dynamic symbol), not at a hard-coded offset.
 *
 * Nothing in the mods' own single-player modifications is touched.
 */
@Suppress("DEPRECATION")
@JvmField
val removePdalifeBrandingPatch: Patch<ResourcePatchContext> = resourcePatch(
    name = "Remove PDALIFE banner and toast",
    description = "Universal patch: Neutralizes the PDALIFE native injector (JNI_OnLoad in libPDALIFE.so) and removes its encrypted config assets (assets/PDALIFE.conf, assets/PDALIFE.bin), so the PDALIFE banner and toast never show. Works on any app that contains the PDALIFE injector; fails loudly if the artifacts are absent.",
    default = false
) {
    execute {
        val soPath = "lib/arm64-v8a/libPDALIFE.so"
        val confPath = "assets/PDALIFE.conf"
        val binPath = "assets/PDALIFE.bin"

        // --- 1. Fingerprint: refuse anything that is not a pdalife-modded build ---
        // this[path] throws when the entry is absent; re-throw as PatchException so
        // Morphe Manager names the missing file instead of surfacing a raw error.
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
        // assets/PDALIFE.conf must exist; name it if missing.
        try {
            this[confPath]
        } catch (_: Exception) {
            throw PatchException("Missing $confPath — not a PDALIFE-modded APK")
        }

        // --- 2. Neutralize JNI_OnLoad: return JNI_VERSION_1_4 immediately ---
        //    movz w0, #0x4 ; movk w0, #0x1, lsl #16 ; ret   =>   w0 = 0x00010004 = JNI_VERSION_1_4
        val offset = findJniOnLoadFileOffset(soBytes)
            ?: throw PatchException("JNI_OnLoad symbol not found in $soPath")
        if (offset < 0 || offset + RETURN_JNI_VERSION_1_4.size > soBytes.size) {
            throw PatchException("JNI_OnLoad offset $offset is outside $soPath")
        }
        for (i in RETURN_JNI_VERSION_1_4.indices) {
            soBytes[offset + i] = RETURN_JNI_VERSION_1_4[i]
        }
        soFile.writeBytes(soBytes)

        // --- 3. Remove the now-dead config assets ---
        delete(confPath)
        delete(binPath)
    }
}

/** JNI_VERSION_1_4 = 0x00010004, returned by a neutralized JNI_OnLoad to report success. */
private const val JNI_VERSION_1_4 = 0x00010004

/**
 * 12-byte ARM64 snippet placed at the start of JNI_OnLoad:
 *   movz w0, #0x4        ; w0 = 4
 *   movk w0, #0x1, lsl 16 ; w0 = 4 | 0x10000 = 0x00010004 = JNI_VERSION_1_4
 *   ret
 * Verified by disassembly: decodes to `mov w0, #0x4 / movk w0, #0x1, lsl #16 / ret`.
 */
private val RETURN_JNI_VERSION_1_4 = byteArrayOf(
    0x80.toByte(), 0x00.toByte(), 0x80.toByte(), 0x52.toByte(),
    0x20.toByte(), 0x00.toByte(), 0xa0.toByte(), 0x72.toByte(),
    0xc0.toByte(), 0x03.toByte(), 0x5f.toByte(), 0xd6.toByte()
)

/**
 * Locate the file offset of the exported `JNI_OnLoad` function in an ELF64 shared object by
 * parsing its dynamic symbol table (.dynsym / .dynstr). Returns null if not found.
 * Works on stripped libraries because JNI_OnLoad is an exported dynamic symbol.
 * Android shared objects are little-endian, so reads are little-endian.
 *
 * NOTE: the ELF64 header fields e_phentsize/e_phnum/e_shentsize/e_shnum/e_shstrndx are
 * Elf64_Half (2 bytes) at offsets 0x36-0x3e and must be read with u16(), not u32() — a u32
 * read there bleeds into the next field and produces garbage offsets (this used to read
 * section headers at out-of-bounds file offsets and crash with ArrayIndexOutOfBoundsException).
 * Every table read below is bounds-checked against so.size: if the ELF tables are truncated,
 * corrupted or otherwise unusable, this returns null and the caller fails loudly instead
 * of throwing a raw index-out-of-bounds.
 */
private fun findJniOnLoadFileOffset(so: ByteArray): Int? {
    if (so.size < 64) return null
    if (so[0] != 0x7f.toByte() || so[1] != 'E'.code.toByte() ||
        so[2] != 'L'.code.toByte() || so[3] != 'F'.code.toByte()) return null
    if (so[4] != 2.toByte()) return null // ELF64 class

    val e_phoff = u64(so, 0x20)
    val e_shoff = u64(so, 0x28)
    val e_phentsize = u16(so, 0x36)
    val e_phnum = u16(so, 0x38)
    val e_shentsize = u16(so, 0x3a)
    val e_shnum = u16(so, 0x3c)
    val e_shstrndx = u16(so, 0x3e)

    /** Map a virtual address to a file offset via the PT_LOAD program headers. */
    fun vaddrToOffset(vaddr: Long): Long? {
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
                    return p_offset + (vaddr - p_vaddr)
                }
            }
            i++
        }
        return null
    }

    // Section headers: [sh_name, sh_type, sh_offset, sh_size]
    if (e_shoff > so.size.toLong() || e_shentsize == 0) return null
    val maxSections = ((so.size - e_shoff) / e_shentsize).toInt()
    val sections = Array(min(e_shnum, maxSections)) { LongArray(4) }
    var i = 0
    while (i < sections.size) {
        val sh = e_shoff + i.toLong() * e_shentsize
        if (sh + 40 > so.size.toLong()) break
        sections[i][0] = u32(so, sh.toInt()).toLong() and 0xFFFFFFFFL
        sections[i][1] = u32(so, (sh + 4).toInt()).toLong() and 0xFFFFFFFFL
        sections[i][2] = u64(so, (sh + 24).toInt())
        sections[i][3] = u64(so, (sh + 32).toInt())
        i++
    }
    if (e_shstrndx >= sections.size) return null
    val shstrOff = sections[e_shstrndx][2]

    fun secName(off: Long): String {
        val start = shstrOff + off
        if (start < 0L || start > so.size.toLong()) return ""
        var p = start.toInt()
        val end = min(p + 4096, so.size)
        while (p < end && so[p] != 0.toByte()) p++
        return String(so, start.toInt(), p - start.toInt(), Charsets.UTF_8)
    }

    var dynSymOff = -1L
    var dynSymSize = 0L
    var dynStrOff = -1L
    i = 0
    while (i < sections.size) {
        val nm = secName(sections[i][0])
        when {
            sections[i][1] == 11L && nm == ".dynsym" -> { // SHT_DYNSYM
                dynSymOff = sections[i][2]
                dynSymSize = sections[i][3]
            }
            sections[i][1] == 3L && nm == ".dynstr" -> { // SHT_STRTAB
                dynStrOff = sections[i][2]
            }
        }
        i++
    }
    if (dynSymOff < 0L || dynSymOff > so.size.toLong() || dynStrOff < 0L || dynStrOff > so.size.toLong()) return null

    fun dynStr(nameOff: Long): String {
        val start = dynStrOff + nameOff
        if (start < 0L || start > so.size.toLong()) return ""
        var p = start.toInt()
        val end = min(p + 4096, so.size)
        while (p < end && so[p] != 0.toByte()) p++
        return String(so, start.toInt(), p - start.toInt(), Charsets.UTF_8)
    }

    val maxSyms = ((so.size - dynSymOff) / 24).toInt()
    val symCount = min((dynSymSize / 24).toInt(), maxSyms).coerceAtLeast(0)
    i = 0
    while (i < symCount) {
        val sym = dynSymOff + i.toLong() * 24
        if (sym + 24 > so.size.toLong()) break
        val stName = u32(so, sym.toInt()).toLong() and 0xFFFFFFFFL
        val stValue = u64(so, (sym + 8).toInt())
        if (dynStr(stName) == "JNI_OnLoad") {
            return vaddrToOffset(stValue)?.toInt()
        }
        i++
    }
    return null
}

/** Unsigned 16-bit little-endian read (Elf64_Half fields are 2 bytes). */
private fun u16(data: ByteArray, off: Int): Int =
    (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8)

/** Unsigned 32-bit little-endian read. */
private fun u32(data: ByteArray, off: Int): Int =
    (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8) or
        ((data[off + 2].toInt() and 0xFF) shl 16) or ((data[off + 3].toInt() and 0xFF) shl 24)

/** Unsigned 64-bit little-endian read. */
private fun u64(data: ByteArray, off: Int): Long =
    (u32(data, off).toLong() and 0xFFFFFFFFL) or ((u32(data, off + 4).toLong() and 0xFFFFFFFFL) shl 32)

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
