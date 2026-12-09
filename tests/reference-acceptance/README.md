# Reference-runtime acceptance

This directory drives the checks that prove the extension runtime actually
works: does the shipped APK load a fixture into Chromium's own
`ExtensionRegistry`, and does that extension execute an MV3 content script,
message its service worker, round-trip `chrome.storage.local`, and enforce
`declarativeNetRequest` rules?

It runs against the **reference runtime APK** — a phone-form-factor Chromium
built from this repo's patched tree with the native extension system compiled
in — not against official Chrome. Official Chrome cannot be used for this:
`extension_service.cc` discards `--load-extension` under
`BUILDFLAG(GOOGLE_CHROME_BRANDING)`, and the extension subsystem is not in the
build at all.

Two scripts, two scopes:

| Script | Scope |
|---|---|
| `run_acceptance.py` | Level-gated acceptance: Seeded → Registered → Running, plus restart, disable/re-enable, uninstall and repeat-navigation checks |
| `run_engine_pocs.py` | Runtime PoCs for DNR (static rules, block/allow/redirect, disable control) and `chrome.tabs` lifecycle events reaching an MV3 service worker |

## Levels

Every check carries a level; the run fails non-zero if the requested level is
not fully reached. A level only counts when **all of its required checks**
pass, and an empty level never passes.

| Level | What it proves | Evidence source |
|---|---|---|
| Seeded | The bootstrap appended `--enable-features=EnableExtensionsAndroid`, `--disable-fre` and a `--load-extension` for the extracted fixture into a **resumed** browser window; Chromium did not log "Extensions are disabled". | `cr_CEM` logcat (the only log-string evidence in the harness; stated in the report) |
| Registered | `chrome://extensions-internals/` — the real ExtensionRegistry JSON — contains the fixture under the id derived from its canonical path, ENABLED, MV3, with the `storage` permission, and the profile is under the reference package's private data directory. | The browser's own registry JSON over CDP |
| Running | The content script executed in the page's isolated world, called `chrome.runtime.sendMessage` and received the service worker's echo through the sendMessage callback, read the run id out of `chrome.storage.local`, and wrote a `stage=done` marker with a fresh per-navigation nonce. The service worker target exists and its storage holds the same run id and a fresh start timestamp. Then: a second navigation with a different nonce, a warm launch, a cold restart with storage preserved, a disable/re-enable cycle (no marker while disabled), and an uninstall confirmed through Chromium's own consent dialog. | CDP: page DOM, isolated-world evaluation, target list, storage; native confirmation dialog via uiautomator |

Except for the Seeded level's `cr_CEM` bootstrap line (the only evidence that
exists for that step), everything is observed over the DevTools socket the
browser itself exposes (`adb forward` → `/json/version` → CDP). The script
checks `/json/version`'s `Android-Package` equals the expected package and
refuses to continue otherwise (fail-closed against attaching to the wrong
browser).

## What it does not prove

- It does **not** prove anything about official Chrome: no extension system is
  compiled there, and the engine `.so` is not loaded into it.
- It does **not** claim third-party extension compatibility. The fixture,
  DNR and tabs extensions are purpose-built probes. Stylus, Tampermonkey,
  AdGuard, uBlock Origin Lite and Bitwarden remain unverified.
- `run_engine_pocs.py` is not the production IPC design. The CDP channel here
  is an observation harness, not the engine↔host transport.

## Prerequisites

1. Build the reference APK on the Linux host:

   ```bash
   python tools/build/build_engine.py --gen --build --abi arm64 \
       --target chrome_public_apk \
       --args-template engine/configs/cem_reference_apk.args.gn \
       --out-name reference-apk-arm64
   ```

   The args template sets `android_custom_env` so the APK is marked
   `android:debuggable`; the acceptance script writes the flags file with
   `run-as`, which refuses a non-debuggable package.

2. A device with adb (no root needed) and internet access from the device to
   the host's adb server for the reverse/forward channel.

## Running

```bash
# Full acceptance, all levels + negative tests
python tests/reference-acceptance/run_acceptance.py \
    --apk builds/engine/reference-apk-arm64/apks/Thorium_Public_arm64.apk \
    --level running --summary-json artifacts/reference-acceptance.json

# Engine-runtime PoCs (DNR + tabs); --poc dnr|tabs to run one
python tests/reference-acceptance/run_engine_pocs.py --skip-install
```

Useful flags: `--dry-run` prints the exact adb commands; `--skip-install` uses
the installed APK; `--timeout` widens the start/evidence window; `--repeat N`
adds content-script navigations; `--no-fixture-refresh` runs the APK's
installed fixture as-is; `--no-negative-tests` skips disable/uninstall;
`--use-root` is opt-in only and only for a device where a debuggable build
cannot run.

Exit codes: `0` the requested level (or both PoCs) was achieved, `1` it was
not, `2` the run could not start (no device, missing APK, package not
installed).

## Fixture refresh and why it is visible

The installed reference APK was built before the messaging fix. Its extracted
copy of the fixture therefore still waits for an `onMessage` event that never
arrives (the `sendMessage` callback *is* the reply). On every cold start the
bootstrap re-extracts fixtures from the APK assets, which would overwrite a
device-side edit, so the running level does what a rebuilt APK will do:

1. `adb push` the repository fixture to `/data/local/tmp/cem-accept-<run>`;
2. `run-as <pkg> sh -c` copies it over `files/cem/extensions/hello` and reads
   back SHA-256;
3. the harness requires the read-back hash to equal the repository hash;
4. the extension is reloaded through `chrome.developerPrivate.reload`.

The report records both hashes: `remote_before` (APK asset) and `remote_after`
(refreshed). Once the APK is rebuilt with the current assets, the refresh is a
no-op and the pre-refresh hash matches.

The fixture `content.js` was itself wrong before 2026-12-09 (it waited for a
second `runtime.onMessage` event for the service worker's reply). The harness
now requires the `stage=done` marker with run id, extension id, storage value,
echo and nonce, so that false-failure shape cannot come back unnoticed.

## Evidence layout

```
artifacts/reference-acceptance/runs/<run-id>/   # raw, per-run, gitignored
  report.json                 # full report, every check + device identity
  registry-*.json             # registry snapshots exactly as read
  logcat-bootstrap.txt        # cr_CEM lines from the seeded check
  logcat-chromium.txt         # Chromium log tail
  logcat-full-tail.txt        # full logcat tail
artifacts/reference-acceptance/pocs/<run>/      # PoC evidence, gitignored
artifacts/reference-acceptance.json             # committed compact summary
artifacts/reference-acceptance-pocs.json        # committed PoC summary
```

The committed summaries intentionally omit device model and ABI; the full
report (gitignored) keeps them for local diagnosis. The compact summary
retains Android release, APK SHA-256, fixture hashes and every check result,
which is what a reader needs to judge reproducibility.

## APK and engine identity

- Reference APK: `Thorium_Public_arm64.apk`, 373,245,989 B, sha256
  `414e30f44f893ce3dc5dfdd5e764dc9ff60f4c91841d2ac4b11220d159b6c3ad`,
  package `org.cem.reference`, version `159.0.8154.58`,
  `android:debuggable=true`.
- Engine `.so`: `libcem_engine.so`, 120,719,944 B, sha256
  `dd0177ca7f28b109353d61d48f7fd6ce3b0e77d246a6696e8c32a8270af577ba`,
  27 C ABI exports. The engine `.so` is **not** used by this acceptance run;
  the run exercises the same upstream extension code as compiled into the
  reference APK.

## Why the feature flag is mandatory

`kEnableExtensionsAndroid` defaults to disabled, and on Android
`extension_util.cc`'s `AreExtensionsDisabled()` returns true whenever it is
off. With it off, the extension system is short-circuited before
`--load-extension` is ever consulted. The GN args are the compile-time half
of the switch and the flags file is the runtime half; both are needed.

`tools/build/verify_reference_runtime_chain.py` asserts these upstream facts
(that the switch is still consumed, the branding gate cannot fire, the feature
is still the runtime gate, and the fixture is MV3) so a future upstream change
cannot leave the acceptance run measuring nothing while still passing.

## Uninstall consent is not bypassed

`chrome.management.uninstall` refuses without a user gesture. The harness uses
`chrome.developerPrivate.removeMultipleExtensions`, which brings up Chromium's
native confirmation dialog; the script locates the positive button via
`uiautomator dump` (`<pkg>:id/positive_button`) and taps it. The tab that made
the request stays open — closing it cancels the dialog. This is a genuine
consent flow, not a bypass.
