# Reference-runtime acceptance

This directory drives the one check the engine smoke host cannot make:
**does a test extension actually reach a Chromium extension registry and get
loaded?**

It does so against the *reference runtime APK* — a phone-form-factor Chromium
built from this repo's patched tree with the native extension system compiled
in — not against official Chrome. Official Chrome cannot be used for this
because its `extension_service.cc` discards `--load-extension` under
`BUILDFLAG(GOOGLE_CHROME_BRANDING)`, and its extension subsystem is not in the
build at all.

## What it proves, and what it does not

| Level | Evidence | Claimed by |
|---|---|---|
| Seeded | The bootstrap logged that it appended switches, including one `--load-extension=<dir>` per extracted extension | `run_acceptance.py` (this directory) |
| Registered | The extension's id appears in the registry enumeration | the module's `AcceptanceHarness` on a host that exposes the registry |
| Running | A content script executed in a live page (writes `cem-acceptance-marker`) | not yet claimed; needs a live tab and a host signal |

`run_acceptance.py` stops at **Seeded** and says so. It never prints a
"registered" or "running" verdict.

## Prerequisites

1. Build the reference APK on the Linux host:

   ```bash
   python tools/build/build_engine.py --gen --build --abi arm64 \
       --target chrome_public_apk \
       --args-template engine/configs/cem_reference_apk.args.gn \
       --out-name reference-apk-arm64
   ```

   The args template sets `android_custom_env` so the APK is marked
   `android:debuggable`. That is required because the acceptance script writes
   the flags file with `run-as`, which refuses a non-debuggable package —
   and the acceptance claim must not depend on rooting the device.

2. A device with adb (no root needed).

## Running

```bash
python tests/reference-acceptance/run_acceptance.py \
    --apk builds/engine/reference-apk-arm64/apks/ChromePublic.apk
```

Steps: install → refuse a non-debuggable APK → `run-as` write of
`filesDir/cem-reference-flags.txt` containing
`--enable-features=EnableExtensionsAndroid` (read back to verify) → launch →
wait for the process to actually exist → read the `CEM` logcat lines.

`--dry-run` prints the exact adb commands. `--use-root` is opt-in only and
only for a device where a debuggable build genuinely cannot run; it is never
selected automatically.

## Why the feature flag is mandatory

`kEnableExtensionsAndroid` defaults to disabled, and on Android
`extension_util.cc`'s `AreExtensionsDisabled()` returns true whenever it is
off. With it off, the extension system is short-circuited before
`--load-extension` is ever consulted. So the GN args are the compile-time half
of the switch and the flags file is the runtime half; both are needed.

`tools/build/verify_reference_runtime_chain.py` asserts these upstream facts
(that the switch is still consumed, the branding gate cannot fire, the feature
is still the runtime gate, and the fixture is MV3) so a future upstream change
cannot leave the acceptance run measuring nothing while still passing.
