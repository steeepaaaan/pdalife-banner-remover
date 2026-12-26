package app.morphe.patches.pdalife

import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.ResourcePatchContext
import app.morphe.patcher.patch.resourcePatch
import java.io.File
import kotlin.jvm.JvmField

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
 * PATCH STRATEGY (minimal, keeps the app working):
 *   - lib/arm64-v8a/libPDALIFE.so is left COMPLETELY intact. JNI_OnLoad runs normally,
 *     so all native methods are registered via RegisterNatives (including
 *     com.android.support.Main.tst()) and the app does not crash.
 *   - assets/PDALIFE.conf and assets/PDALIFE.bin are replaced with empty files.
 *     Without valid config, the PDALIFE injector cannot display the banner or toast.
 *     Removing the assets entirely caused a JNI crash in the Unity engine when
 *     PDALIFE's registered native methods were called; empty files avoid that.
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
    description = "Universal patch: Keeps libPDALIFE.so completely intact so JNI_OnLoad runs and all native methods are registered (no crash). Replaces PDALIFE config assets (assets/PDALIFE.conf, assets/PDALIFE.bin) with empty files so the injector has no valid config to display — no banner, no toast. Works on any app that contains the PDALIFE injector artifacts; fails loudly if they are absent.",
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

        // --- 2. Replace config assets with empty files ---
        // libPDALIFE.so is NOT modified: JNI_OnLoad runs fully, RegisterNatives
        // registers all native methods, and the app does not crash. Empty config
        // files mean the PDALIFE injector has nothing to display — no banner,
        // no toast. Removing the assets entirely caused a JNI crash when Unity
        // called PDALIFE's registered native methods.
        this[confPath].writeBytes(ByteArray(0))
        this[binPath].writeBytes(ByteArray(0))
    }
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
