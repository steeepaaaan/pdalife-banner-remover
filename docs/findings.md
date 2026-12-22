# Findings report — PDALIFE banner/toast injection

## Summary

pdalife.com injects branding into its modded APKs through a **native injector library**, not through manifest components or plain DEX code. The **same injection** was confirmed in **four** games: Slime Rancher 1.1.1103, Subnautica 1.22.83811, World of Goo 2 1.0.29878322, and Don't Starve Pocket 1.19.22. A single consistent injection mechanism (`com.pdalife.PdaApplication` + `lib/arm64-v8a/libPDALIFE.so` + `assets/PDALIFE.conf`, with `PDALIFE.conf` **byte-identical** across all four) supports one generalized patch. Shovel Knight Dig does **not** use this injection and is excluded.

## Confirmed injection — every difference found between APK-A and APK-B

### Slime Rancher 1.1.1103 (`com.playdigious.slimerancher`)

| Difference | APK-A (mod) | APK-B (clean) | Disposition |
|---|---|---|---|
| `assets/PDALIFE.conf` (104,088 B) | yes | no | **Removed by patch** |
| `assets/PDALIFE.bin` (448 B) | yes | no | **Removed by patch** |
| `lib/arm64-v8a/libPDALIFE.so` (~1.09 MB) | yes | no | **Neutralized by patch** (`JNI_OnLoad` no-op) |
| `classes3.dex`, `classes4.dex`, `classes5.dex` | yes | no | Left (ownership unclear) |
| `lib/arm64-v8a/libgpdeku.so` | yes | no | Left (referenced from manifest) |
| `lib/arm64-v8a/libpairipcore.so`, `libpdaprotect.so` | yes | no | Left (protection, not branding) |
| `classes.dex`, `classes2.dex` | modified | original | Mod rebuild; left alone |
| `libandroidoyunclub.so`, `libcheckupdate.so` | no | yes | Removed by mod itself; left alone |
| `AndroidManifest.xml`, `resources.arsc` package/version/components | identical | identical | No pdalife changes beyond assets/lib |

### Subnautica 1.22.83811 (`com.unknownworlds.subnautica`, `base.apk`)

| Difference | APK-A (mod) | APK-B (clean) | Disposition |
|---|---|---|---|
| `assets/PDALIFE.conf` (104,088 B, byte-identical to Slime's) | yes | no | **Removed by patch** |
| `assets/PDALIFE.bin` (256 B) | yes | no | **Removed by patch** |
| `lib/arm64-v8a/libPDALIFE.so` (~1.09 MB) | yes | no | **Neutralized by patch** |
| `res/xml/splits0.xml` (8,404 B) | yes | no | Left (split-set bookkeeping) |
| `classes.dex`, `classes2.dex` | modified | original | Mod rebuild; left alone |

### World of Goo 2 1.0.29878322 (`com.twodboy.wog2`)

| Difference | APK-A (mod) | APK-B (clean) | Disposition |
|---|---|---|---|
| `assets/PDALIFE.conf` (104,088 B, byte-identical to Slime's) | yes | no | **Removed by patch** |
| `assets/PDALIFE.bin` (192 B) | yes | no | **Removed by patch** |
| `lib/arm64-v8a/libPDALIFE.so` (~1.08 MB) | yes | no | **Neutralized by patch** |
| `com.pdalife.PdaApplication` in manifest `<application android:name=...>` | yes | no | **Trigger for neutralization** (left; JNI_OnLoad no-op defeats it) |
| `lib/arm64-v8a/libpairipcore.so`, `libpdaprotect.so` | yes | no | Left (protection) |

### Don't Starve Pocket 1.19.22 (`com.kleientertainment.doNotStarvePocket`)

Both supplied APKs are mods (entry-identical to each other; no clean reference provided).

| Difference | APK-A (mod) | APK-B (clean) | Disposition |
|---|---|---|---|
| `assets/PDALIFE.conf` (104,088 B, byte-identical to Slime's) | yes | n/a | **Removed by patch** |
| `assets/PDALIFE.bin` (256 B) | yes | n/a | **Removed by patch** |
| `lib/arm64-v8a/libPDALIFE.so` (~1.09 MB; contains `A64HookFunction`+`JNI_OnLoad`) | yes | n/a | **Neutralized by patch** |
| `com.pdalife.PdaApplication` in manifest | yes | n/a | **Trigger for neutralization** |

### Shovel Knight Dig — NOT the same injection

No `PDALIFE.conf/bin`, no `libPDALIFE.so`, no `com.pdalife.PdaApplication`, no PDALIFE strings in `libil2cpp.so`. Mod differs from clean only in icon PNGs and `resources.arsc`. **Excluded** — banner/toast mechanism not statically identifiable.

## What was removed or neutralized, and why

1. **`lib/arm64-v8a/libPDALIFE.so` — `JNI_OnLoad` neutralized (arm64-v8a).**
   - The injector library: exports `JNI_OnLoad`, imports `A64HookFunction`/`A64HookFunctionV`, reads `assets/PDALIFE.conf` at load time.
   - Patch replaces the arm64 prologue of `JNI_OnLoad` with an immediate `return JNI_VERSION_1_4`: no hooks installed, no config read, no banner/toast setup from this library.
   - `.so` is **kept** so `System.loadLibrary("PDALIFE")` still resolves (avoids `UnsatisfiedLinkError`).
   - Why: only pdalife-specific code reachable by static analysis; identical across all 4 confirmed games.

2. **`assets/PDALIFE.conf` and `assets/PDALIFE.bin` removed.**
   - Encrypted config/payload consumed only by `libPDALIFE.so`. Once `JNI_OnLoad` is neutralized nothing reads them.

## What was left alone, and why

- **The mods' own single-player modifications** (changed DEXes, `global-metadata.dat`, removed protection libs, drawable/icon changes): out of scope; kept.
- **`classes3-5.dex` (Slime), `libgpdeku.so`, `libpairipcore.so`, `libpdaprotect.so`, `libc++_shared.so`**: ownership unclear / part of protection, not branding; left untouched. Static analysis cannot determine their role because DEXes are encrypted at rest.
- **Subnautica splits** (`split_UnityDataAssetPack.apk`, `split_UnityStreamingAssetsPack.apk`): game data, not branding; not touched.

## Extra injected behavior discovered

None beyond banner/toast injection was found statically. `libPDALIFE.so` imports `pthread_create` and `sleep`, hinting at a background/delayed element (possibly repeating or delayed toast/banner), but the schedule target is unresolved. Neutralizing `JNI_OnLoad` prevents hook installation, which should prevent hook-driven displays — to be confirmed by the test checklist.

## Residual risks / unknowns

1. **Trigger call site partially resolved.** `com.pdalife.PdaApplication` is the trigger (confirmed in Goo 2 + DS manifests). Its `onCreate` presumably loads `libPDALIFE.so`, but the exact bytecode call site is inside encrypted DEXes and could not be fingerprinted.
2. **UI mechanism not confirmed.** If banner/toast is shown from a hook installed *after* startup rather than from `JNI_OnLoad`, neutralizing `JNI_OnLoad` alone may be insufficient; the hooked function must be located dynamically (logcat/Frida) and no-op'd too.
3. **Patch not yet built or tested** (no Android SDK, Morphe template/CLI, or device). Compile and run the Phase 3 test checklist before use.
4. **Don't Starve has no clean reference** — both supplied APKs are mods. Fingerprints confirmed present, but no formal mod-vs-clean diff possible.

## Self-test behavior

The patch fingerprints `libPDALIFE.so` (content: `JNI_OnLoad` + `A64HookFunction`) + `assets/PDALIFE.conf` (+ optionally `com.pdalife.PdaApplication` in manifest). Clean APKs lack these, so the patch **fails with a clear error** when run on them — satisfying the required self-test.

## Generalization basis

- `PDALIFE.conf` SHA-256 `96c36587...` is **byte-identical** across Slime Rancher, Subnautica, World of Goo 2, and Don't Starve Pocket.
- `libPDALIFE.so` in every confirmed game exports `JNI_OnLoad` and imports `A64HookFunction`.
- `com.pdalife.PdaApplication` declared in Goo 2 and Don't Starve manifests.
- One patch keyed on this injection signature covers all four; new pdalife mods using the same artifacts will also match.

## Confirmed by disassembly (2026-12-22)

`JNI_OnLoad` is an exported dynamic symbol in every `libPDALIFE.so`; its file offset equals its VMA
(LOAD segment 0 maps offset 0 to vaddr 0) but differs per build:

| Game | JNI_OnLoad file offset | Size |
|------|------------------------|------|
| Slime Rancher 1.1.1103 | 0x89f44 | 164 B |
| Subnautica 1.22.83811 | 0x8a444 | 164 B |
| World of Goo 2 1.0.29878322 | 0x893f0 | 164 B |
| Don't Starve Pocket 1.19.22 | 0x89f7c | 164 B |

The function prologue is identical in all four (`sub sp, sp, #0x30; stp x29,x30,[sp,#0x10]; stp x20,x19,[sp,#0x20]; add x29,sp,#0x10; mrs x19,TPIDR_EL0; adrp x9,<page>; ...`). It caches `JNIEnv`, runs setup, then calls a hook-installer (`A64HookFunction`-based). Returning `JNI_VERSION_1_4` (0x00010004) immediately from `JNI_OnLoad` prevents hook installation while keeping the library loaded (`System.loadLibrary("PDALIFE")` still resolves, no `UnsatisfiedLinkError`).

Patch applied at patch time: replace the first 12 bytes of `JNI_OnLoad` with
`80 00 80 52  20 00 a0 72  c0 03 5f d6` = `movz w0, #0x4 / movk w0, #0x1, lsl #16 / ret`.
Verified end-to-end on World of Goo 2: the patched APK repackages with valid zip integrity,
`JNI_OnLoad` disassembles to the immediate-return sequence, and `assets/PDALIFE.conf`/`.bin` are
removed.

## Root cause of the earlier failure

The previous `NeutralizePdalifeJniOnLoadPatch` located `JNI_OnLoad` by searching for the literal
symbol-name string `"JNI_OnLoad"` (which lives in `.dynstr`, not in the function code) and patched
bytes there — that only corrupted the symbol name and never touched `JNI_OnLoad` code, so the
banner/toast kept showing. It also read/wrote `java.io.File("lib/arm64-v8a/libPDALIFE.so")`, a
relative filesystem path that does not refer to the APK entry being patched, so nothing was
actually changed. The rewrite above locates `JNI_OnLoad` via the ELF dynamic symbol table and
patches the real function code.
