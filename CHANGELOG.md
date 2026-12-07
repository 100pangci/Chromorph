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
  120,719,944 B, sha256 `0bc0e203…2643`, 25 C ABI exports, build-id
  `faaf06e5233755167e0d4b540a7ffadaf39f2735`. See `docs/STATUS.md` §7.
- Engine smoke result on a real Android process: `dlopen` succeeds, all 25
  exports resolve, `cem_engine_abi_version()=1`, `cem_engine_init()` returns
  `CEM_OK`, a second init returns `ALREADY_INITIALIZED` (3), `cem_profile_create(NULL)`
  returns `INVALID_ARGUMENT` (1), `cem_engine_shutdown()` returns `CEM_OK`.
  Raw log in `artifacts/engine-smoke-logcat.txt`.
- Prebuilt-artifact management: `artifacts.lock` records identity and
  measured facts, `verify-artifacts` is an executable `exact`-grade gate for
  engine inputs, and `binary-diff` reproduces the cross-build comparisons
  (see `docs/ARTIFACTS.md`).
- Runtime JNI Zero switch resolution in the module: `HostDex` reads the
  installed `classes*.dex`, matching the callee's declaring class and the
  register passed to `invoke-static`, so no switch number is hard-coded.

### Known limitations

- The extension system is not compiled into official phone Chrome. The engine
  cannot initialise against an unpatched host, and this release does not
  claim otherwise.
- The native engine requires a Linux build host and a patched Chromium tree.
- Activity-level (T2) hooks do not resolve `finishNativeInitialization` on
  Chrome 157; see `docs/STATUS.md`.

[Unreleased]: https://github.com/100pangci/Chromorph/commits/main
