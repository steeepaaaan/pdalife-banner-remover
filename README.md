# pdalife-banner-remover — patches for Morphe Manager

Removes the **PDALIFE banner** and **PDALIFE toast** injected by pdalife.com into its modded APKs
(Slime Rancher 1.1.1103, Subnautica 1.22.83811, World of Goo 2 1.0.29878322, and Don't Starve
Pocket 1.19.22 verified), without touching the mods' own single-player modifications.

## How the injection works

Static analysis of the four pdalife mods showed the **identical** native injection:

- `lib/arm64-v8a/libPDALIFE.so` — a native injector (~1 MB) that exports `JNI_OnLoad` and imports
  `A64HookFunction` / `A64HookFunctionV` (Substrate-style AArch64 inline hooking).
- `assets/PDALIFE.conf` — encrypted config, **byte-identical** across all four games.
- `assets/PDALIFE.bin` — per-game encrypted blob.
- `com.pdalife.PdaApplication` declared as `<application android:name=...>` — the trigger; its
  `onCreate` loads `libPDALIFE.so`.

At startup, `JNI_OnLoad` runs, reads the config and installs AArch64 inline hooks; those hooks
display / schedule the PDALIFE banner and toast.

There is **no fingerprinterable Java call site** (all DEXes are encrypted at rest) and no added
manifest components beyond `PdaApplication`, so the patch works on the native injector itself.

## Patch included

| Patch | Type | Target | Mechanism | Default |
|-------|------|--------|-----------|---------|
| Remove PDALIFE banner and toast | `rawResourcePatch` | `lib/arm64-v8a/libPDALIFE.so` + `assets/PDALIFE.conf/.bin` | Neutralizes `JNI_OnLoad` so it returns `JNI_VERSION_1_4` immediately (no hooks installed) and deletes the dead config assets. The `.so` stays in the APK so `System.loadLibrary("PDALIFE")` still resolves (no `UnsatisfiedLinkError`). | **No** |

The `JNI_OnLoad` file offset differs per build, so it is located at patch time through the ELF
dynamic symbol table (`JNI_OnLoad` is an exported dynamic symbol) — not at a hard-coded offset.
The patch fingerprints `libPDALIFE.so` (must export `JNI_OnLoad` and import `A64HookFunction`)
plus `assets/PDALIFE.conf`, and fails loudly with `PatchException` when any is absent. That makes
clean reference APKs and Shovel Knight Dig (different/no injection) correctly **fail** this patch
— the required self-test.

## Why the previous version did not work

The earlier patch attempted to neutralize `JNI_OnLoad`, but it had two bugs:

1. It searched for the literal string `"JNI_OnLoad"` inside the `.so` and patched bytes there.
   That string lives in the symbol-name table (`.dynstr`), **not** in the function code, so patching
   it only corrupted the symbol name and left the real `JNI_OnLoad` untouched — the banner/toast
   kept showing.
2. It read/wrote `java.io.File("lib/arm64-v8a/libPDALIFE.so")`, a relative filesystem path that
   does not refer to the APK entry being patched, so nothing was actually changed.

This rewrite locates `JNI_OnLoad` via the ELF dynamic symbol table and replaces the first 12 bytes
of the **function code** with an ARM64 `return JNI_VERSION_1_4` sequence
(`movz w0, #0x4 / movk w0, #0x1, lsl #16 / ret`), then deletes `assets/PDALIFE.conf` and
`assets/PDALIFE.bin`. Verified end-to-end on World of Goo 2 (APK repackages cleanly; `JNI_OnLoad`
disassembles to the immediate-return sequence).

## Build

1. Clone/copy the Morphe patch project template:
   `https://github.com/MorpheApp/morphe-patches-template`

2. Copy `gradle.properties.example` to an untracked `gradle.properties` and fill in:
   - `gpr.user` / `gpr.key` — GitHub Packages credentials for Morphe Patcher
     (`maven.pkg.github.com/MorpheApp/registry`), or export `GPR_USER` / `GPR_KEY`.
     (Morphe Patcher 2.x is on Maven Central, so recent versions need no credentials.)
   - `android.sdk` — path to your Android SDK (`local.properties`).

3. Build:
   ```
   ./gradlew :patches:buildAndroid
   ```

   The built `.mpp` is output to `patches/build/libs/patches.mpp` (and versioned `patches-1.0.0.mpp`).

   The `generatePatchesList` task (`./gradlew :patches:generatePatchesList`) also writes
   `patches-list.json` for use as a remote patch source in Morphe Manager.

## Using the patch in Morphe Manager

1. Obtain the built `.mpp` file.
2. Open Morphe Manager → Patch sources → add the `.mpp` as a **local patch source**
   (or host `patches-bundle.json` + `.mpp` on a GitHub release as a remote source).
3. Select the pdalife mod APK:
   - **Slime Rancher:** patch `Slime-Rancher-v1-1-1103-pdalife.apk` directly.
   - **Subnautica:** the mod is a split APK set (`.apks`). Extract `base.apk` from the set,
     patch `base.apk`, then reinstall base + splits with an installer that handles split APKs
     (e.g. SAI). Morphe Manager patches plain APKs only.
   - **World of Goo 2:** patch `World-of-Goo-2-v1-0-29878322-patched-pdalife.apk` directly.
   - **Don't Starve Pocket:** patch `Dont-Starve-Pocket-v1-19-22-mod-pdalife.apk` directly.
4. Patch and install. The patch is disabled by default (Morphe Manager forces universal patches off) — tick it in Morphe Manager.
5. Do **not** also enable the old "Remove PDALIFE Application from manifest" patch — removing
   `android:name` prevents `libPDALIFE.so` from being loaded and causes `UnsatisfiedLinkError` for
   native `onCreate` methods.

### Signing / install warning

Morphe Manager re-signs the patched APK with its own keystore. If the pdalife mod is already
installed, Android will refuse to install over it (signature mismatch). **Uninstall the existing
copy first**, and **back up your save data before uninstalling** — single-player saves may live
in app-private storage (`Android/data/<package>/` or similar) and uninstalling can delete them.
Keep Morphe Manager's keystore backed up if you want future patched builds to install over this
one.

## Build status

The `.mpp` bundle is built by GitHub Actions CI on push to `main`/`dev` and published as a GitHub Release asset. Morphe Manager loads it from `patches-bundle.json` as a remote patch source.

## Test checklist

- [ ] Patching completes with no errors
- [ ] Patched APK installs and launches
- [ ] No banner on cold start; no toast on cold start
- [ ] No banner/toast after backgrounding and returning, screen rotation, several minutes of use,
      and moving between main screens
- [ ] The mod's features still work
- [ ] No crash; `adb logcat` shows no `AndroidRuntime`, `VerifyError`, or `ClassNotFoundException`
- [ ] Applying the patch to the clean reference APK fails with a clear message (self-test)

## Notes on other pdalife APKs

The injection is byte-identical (`PDALIFE.conf` SHA-256 `96c36587...`, same `libPDALIFE.so`
fingerprint, same `com.pdalife.PdaApplication` trigger) across all four verified games, so one
patch covers them all. New pdalife mods using the same injector artifacts will also match. The
patch fails loudly on anything else (e.g. Shovel Knight Dig, which uses a different mechanism
and is intentionally **not** covered).

If you have other pdalife mod APKs, test the patch on at least one more before relying on it.

## License

GPLv3 with the Morphe extra condition: do not name a derivative work "Morphe". This project is
named `pdalife-banner-remover` per the template's naming guidance.

<!-- PATCHES_START -->
> **[v1.1.10](https://github.com/steeepaaaan/pdalife-banner-remover/releases/tag/v1.1.10)**&nbsp;&nbsp;•&nbsp;&nbsp;`main`&nbsp;&nbsp;•&nbsp;&nbsp;4 patches total
<details open>
<summary>📦 Slime Rancher&nbsp;&nbsp;•&nbsp;&nbsp;1 patch</summary>
<br>

**🎯 Supported versions:**

| 1.1.1103 |
| :---: |

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [Remove PDALIFE banner and toast](#remove-pdalife-banner-and-toast) | Neutralizes the PDALIFE native injector (JNI_OnLoad in libPDALIFE.so) and removes its encrypted config assets (assets/PDALIFE.conf, assets/PDALIFE.bin), so the PDALIFE banner and toast never show. |  |

</details>

<details open>
<summary>📦 Subnautica&nbsp;&nbsp;•&nbsp;&nbsp;1 patch</summary>
<br>

**🎯 Supported versions:**

| 1.22.83811 |
| :---: |

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [Remove PDALIFE banner and toast](#remove-pdalife-banner-and-toast) | Neutralizes the PDALIFE native injector (JNI_OnLoad in libPDALIFE.so) and removes its encrypted config assets (assets/PDALIFE.conf, assets/PDALIFE.bin), so the PDALIFE banner and toast never show. |  |

</details>

<details open>
<summary>📦 World of Goo 2&nbsp;&nbsp;•&nbsp;&nbsp;1 patch</summary>
<br>

**🎯 Supported versions:**

| 1.0.29878322 |
| :---: |

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [Remove PDALIFE banner and toast](#remove-pdalife-banner-and-toast) | Neutralizes the PDALIFE native injector (JNI_OnLoad in libPDALIFE.so) and removes its encrypted config assets (assets/PDALIFE.conf, assets/PDALIFE.bin), so the PDALIFE banner and toast never show. |  |

</details>

<details open>
<summary>📦 Don't Starve Pocket&nbsp;&nbsp;•&nbsp;&nbsp;1 patch</summary>
<br>

**🎯 Supported versions:**

| 1.19.22 |
| :---: |

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [Remove PDALIFE banner and toast](#remove-pdalife-banner-and-toast) | Neutralizes the PDALIFE native injector (JNI_OnLoad in libPDALIFE.so) and removes its encrypted config assets (assets/PDALIFE.conf, assets/PDALIFE.bin), so the PDALIFE banner and toast never show. |  |

</details>

<!-- PATCHES_END -->
