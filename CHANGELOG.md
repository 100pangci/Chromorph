# Changelog

All notable changes to this project are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
semantic versioning once it has usable releases. It is pre-release research
software at present.

## [Unreleased]

### Added

- Initial public source release under GPL-3.0-or-later.
- LSPosed module that identifies the host, probes its capabilities, selects an
  adapter, and installs lifecycle hooks. Attaches to official Chrome packages
  only, and refuses to claim capability it has not measured.
- Native loader and host probe. Host access goes through the host's own
  registered JNI entries: the VM resolves and calls the method, its registered
  function pointer is read from the `ArtMethod`, that pointer is checked
  against the host's executable mapping, and the direct call must agree with
  the VM-mediated result.
- Cross-version measurement: `WebContentsImpl.isIncognito` resolves under the
  same name, through `J/N.ZJ` switch 133, with the same `ArtMethod` word
  index on Chrome 157.0.8103.78 and 158.0.8127.107. Both return `0` for a
  regular tab and `1` for an incognito tab, matching the Java API.
- Build and analysis tooling with no third-party Python dependencies: patch
  stack generation and verified application, export/JNI/mangling contract
  checks, extension-closure classification, and host capability matrices.
- Test suite that fails rather than skips silently: optional inputs are
  reported as explicit `SKIP` with a reason, and `--strict` turns them into
  failures on a machine that can run them.
- Native engine built from pinned Chromium 159.0.8154.58 plus the
  `cem-minimal-extensions` stack (10 patches): `libcem_engine.so`,
  120,719,944 B, 25 C ABI exports, build-id
  `faaf06e5233755167e0d4b540a7ffadaf39f2735`. See `docs/STATUS.md` §7.
- Engine rebuilt 2026-12-08 with the initialisation ladder: 27 C ABI exports,
  sha256 `dd0177ca…577ba`, manifest `engine/manifest.properties`. The module
  APK is packaged with it and the bundled bytes match the manifest exactly.
- Reference-runtime APK configuration and acceptance driver
  (`engine/configs/cem_reference_apk.args.gn`,
  `tests/reference-acceptance/`): `chrome_public_apk` under package
  `org.cem.reference`, non-official, `android_custom_env` so the APK is
  `android:debuggable` and the flags file can be written with `run-as` rather
  than root. The driver stops at the Seeded level and states what it does not
  prove.
- `tools/build/verify_reference_runtime_chain.py`: asserts the upstream facts
  the acceptance run rests on (`--load-extension` is still consumed, the
  Google-branding gate cannot fire for these args, `kEnableExtensionsAndroid`
  is still the runtime gate, the fixture is MV3 with content scripts, the
  first-run gate exists and the script disables it), so a future upstream
  change cannot leave a passing run measuring nothing.
- The reference runtime APK is built: `Thorium_Public_arm64.apk`,
  373,245,989 B, sha256 `414e30f4…c3ad`, package `org.cem.reference`, version
  159.0.8154.58, `android:debuggable=true`, fixture assets present at
  `assets/cem-reference/extensions/hello/`, and the bootstrap string present
  in `classes.dex`. This is the host the acceptance run needs; install and
  device evidence are recorded separately.
- The reference acceptance run reaches the **Seeded** level on a real device
  (2026-12-09): `run-as` writes the two-line flags file, a cold start brings
  `ChromeTabbedActivity` up, and `cr_CEM` logs
  "reference runtime bootstrap: 3 switch(es) appended" -- the two flags plus
  one `--load-extension` for the fixture, which is extracted from the APK
  assets into `files/cem/extensions/hello/`. Registry membership and content
  script execution are **not** claimed by this level. Raw log in
  `artifacts/reference-acceptance-logcat.txt`, written by `adb logcat`.
- Three acceptance-script defects fixed after measuring them on the device,
  each of which made a working build look broken or a broken one look fine:
  the logcat tag is `cr_CEM` (`org.chromium.base.Log` prefixes `cr_`), so the
  old filter matched nothing; `run-as` must write through the real
  `/data/data/<pkg>` path because the `runas_app` domain gets EACCES through
  the `/data/user/0` symlink; and the bootstrap only runs once per process, so
  the launch must `am force-stop` first or a cleared logcat hides it.
- Engine smoke result on a real Android process (2026-12-08, assertion-based
  harness, 21 checks, 0 failures): all 27 exports resolve; the state ladder
  reads `library_loaded` before init, exactly `cem_initialized` after it, and
  back to `library_loaded` after shutdown; `bind(NULL)` really clears a prior
  binding; `filesDir` `dlopen` succeeds at targetSdk 36. Raw log in
  `artifacts/engine-smoke-logcat.txt`.
- Prebuilt-artifact management: `artifacts.lock` records identity and
  measured facts, `verify-artifacts` is an executable `exact`-grade gate for
  engine inputs, and `binary-diff` reproduces the cross-build comparisons
  (see `docs/ARTIFACTS.md`).
- Runtime JNI Zero switch resolution in the module: `HostDex` reads the
  installed `classes*.dex`, matching the callee's declaring class and the
  register passed to `invoke-static`, so no switch number is hard-coded.
  Correct decoding of `const/4` (11n) vs `const/high16` (21h) and of the 35c
  and 3rc invoke argument-count fields, covered by a synthetic-dex regression
  suite plus four real APKs.
- Engine manifest (`EngineManifest`): the module pins the bundled engine's
  SHA-256, size, ABI, build id and Chromium tag, verifies the extracted bytes
  before any `dlopen`, and replaces a stale staged copy atomically. Tamper,
  truncation and path-traversal cases are exercised on the JVM by
  `tests/EngineManifestTest.java`.
- Engine initialisation ladder (`cem_engine_state`, `cem_engine_get_state`,
  `cem_engine_state_name`): a rung is advanced only where the condition is
  observed — init stops at `cem_initialized`, profile binding observes
  `extension_system_ready`, a non-empty registry observes
  `extension_registered`, and `extension_running` is never claimed without a
  host signal. Compiled and asserted by `tools/build/verify_engine_ladder.py`.
- Reproducible engine smoke host in `tests/engine-smoke/`: the C harness now
  asserts (and the Java activity exits non-zero on failure) instead of only
  printing, its export list is generated from `engine/exports/cem_engine.map`,
  it proves `bind(NULL)` clears a prior binding, and it copies the engine into
  `filesDir` and `dlopen`s it to test the staging design at `targetSdk 36`.
  The build signs with the same debug key as the module and aligns for 16 KB
  pages.
- Reference-runtime bootstrap patch (`tools/build/apply_reference_runtime_patch.py`
  + `tools/build/stage_reference_extension.py`): seeds the command line from
  the app's private directory after `initCommandLine` (via
  `appendSwitchesAndArguments`), extracts the acceptance fixture from APK
  assets, and adds `--load-extension` per extension, with the fixture packaged
  through `android_assets` and `renaming_sources`. It refuses to run unless
  Thorium's `android-extensions-support.patch` (which defines
  `kEnableExtensionsAndroid`) is already applied.
- Reference runtime APK configuration (`engine/configs/cem_reference_apk.args.gn`)
  and device driver (`tests/reference-acceptance/run_acceptance.py`): a
  separately-packaged (`org.cem.reference`) Chromium that can be installed
  beside official Chrome. The driver installs it, writes the
  `--enable-features=EnableExtensionsAndroid` flags file over `run-as` (no
  root), launches it, and reads the bootstrap line from logcat. It refuses to
  install an APK whose manifest lacks `android:debuggable`, because the
  non-root route depends on it and that is a property of the built artifact,
  not of the args one believes were passed. The driver distinguishes "seeded
  `--load-extension`" from "content script executed" and never conflates them.
- `tools/build/verify_reference_runtime_chain.py`: turns the four upstream
  facts the acceptance run rests on into assertions — `--load-extension` is
  still consumed, the Google-branding gate cannot fire for this build,
  `kEnableExtensionsAndroid` still defaults off and is still consulted by
  `AreExtensionsDisabled`, and the fixture is MV3 with content scripts.

### Fixed

- Patch-stack application is now idempotent. GNU patch as a fallback is not
  atomic: re-running `--apply` on a tree where a patch is already present but
  a later patch rewrote its context re-inserted the hunks, duplicating a
  function definition and leaving 277 `.rej` files on a real checkout. Every
  write is now preceded by a non-destructive reverse check and an added-line
  content check (allowing lines a later patch deliberately removed), and the
  GNU patch fallback runs only after a successful `--dry-run`, with `.rej` /
  `.orig` suppressed. Covered by a network-free regression test.
- Reference-runtime GN asset target no longer guards its import with a
  nonexistent function. GN 2616 has neither `exists()` nor `file_exists()`
  (`gn help` says "No help" for both), so `gn gen` failed with
  "Unknown function". The staging tool now always writes the `.gni` (empty
  lists when nothing is staged) and the import is unconditional; empty
  `renaming_sources` yields an empty group, so the dependency stays valid.
- Reference-runtime linking no longer fails with `mold: error: unknown command
  line option: -z force-bti`. Chromium defaults `use_mold = true` for
  non-official Linux Android arm64 builds, while the `lld_branch_target_hardening`
  config emits lld's `-z force-bti` based on `use_lld` alone; mold 2.41.0 warns
  about the flag, and `-Wl,--fatal-warnings` turns that warning into a link
  failure. The args set `use_mold = false`, which restores lld and keeps BTI
  hardening; no compile flag changes, so already-built objects are reused.
  Turning BTI off with `arm_control_flow_integrity = "none"` would have hidden
  the problem by weakening the artifact, and was rejected.
- Non-official Android builds no longer fail `gn gen` with "Unresolved
  dependencies". `chrome/android/expectations/expectations.gni` computes
  `enable_manifest_verification` without the `is_official_build` term its
  neighbouring `enable_libs_and_assets_verification` has, so a non-official
  arm64 stable build asked `validate_expectations` for manifest targets that
  only the official bundle path creates. `build_engine.py` adds the missing
  term idempotently (marker-guarded, exact match, warns instead of guessing
  if the formula changes); it is a no-op for official builds. The reference
  APK could not have matched Google's expected manifests anyway -- different
  package name and `android:debuggable`.
- The reference acceptance run no longer reports Seeded from a log line that
  proves nothing. On a fresh install the first-run experience aborts the
  requested activity, yet the Application bootstrap has already appended its
  switches: the old script saw the bootstrap line and passed while no browser
  window ever existed and `--load-extension` was never read. The flags file
  now also carries `--disable-fre` (the first check in
  `checkIfFirstRunIsNecessary()`), the launch waits for
  `ChromeTabbedActivity` to be genuinely resumed instead of for a pid, and
  the verdict requires the appended switch count to cover at least one
  `--load-extension` and rejects Chromium's "Extensions are disabled"
  signal. `verify_reference_runtime_chain.py` now asserts the upstream
  first-run gate still exists and that the script still defeats it.

### Known limitations

- The extension system is not compiled into official phone Chrome. The engine
  cannot initialise against an unpatched host, and this release does not
  claim otherwise.
- The native engine requires a Linux build host and a patched Chromium tree.
- Activity-level (T2) hooks do not resolve `finishNativeInitialization` on
  Chrome 157; see `docs/STATUS.md`.

[Unreleased]: https://github.com/100pangci/Chromorph/commits/main
