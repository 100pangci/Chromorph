# Chrome 158 reliable LSPosed hook points — evidence dossier

Target: `com.android.chrome` 158.0.8127.107 (versionCode 812710704), arm64-v8a.
Scope: read-only analysis. This is the only file written.

Toolchain: `aapt2.exe` and `dexdump.exe` from `$ANDROID_SDK_ROOT/build-tools/36.0.0`
(resolved via `tools.lib.cem_common.android_build_tools()`); ELF data from
`artifacts/elf/` (produced with NDK llvm-readelf; see `artifacts/elf-evidence.txt`).
All Python parsing was run with `-I`; dex files were extracted with `zipfile`, never `/tmp`.

## 0. Inputs and integrity

| APK | entry | bytes | SHA-256 |
|---|---|---|---|
| `artifacts/chrome-apks/base.apk` | `classes.dex` | 3,681,772 | `107c97af0cf670efb4c2c4818b2e641f2ea4227ea176d911aefafe2b932a63c2` |
| `artifacts/chrome-apks/split_chrome.apk` | `classes.dex` | 8,383,324 | `fe81bff0d656385cefe3a6b31175461593d9aa5ae943604376b9dde2631a84c7` |
| `artifacts/chrome-apks/split_on_demand.apk` | `classes.dex` | 6,952,904 | `65c33858a3ef6773970f78a68e99aacef25b3c919dc52f8d1b466549e37aea35` |

`libchrome.so` from `base.apk` (`lib/arm64-v8a/libchrome.so`):
207,227,464 bytes, SHA-256 `538a21c5d15e5c21ee99b760d2482217c37e445799001a63b1914c731b3e301f`
(already verified in `artifacts/elf-evidence.json`).

Class-definition counts from `dexdump -n` on the three dex files:

- base `classes.dex`: 6,215
- `split_chrome` `classes.dex`: 15,417
- `split_on_demand` `classes.dex`: 12,117
- total: 6,215 + 15,417 + 12,117 = **33,749**, exactly the line count of
  `artifacts/all-dex-classes.txt`.

Because the sum of per-dex class-def counts equals the merged unique count, the merged
list contains every class definition of the three APKs and no extra entries. Presence /
absence in `all-dex-classes.txt` is therefore exact for these inputs.

## 1. AndroidManifest components (aapt2 dump xmltree)

Commands:

```
aapt2 dump xmltree --file AndroidManifest.xml artifacts/chrome-apks/base.apk
aapt2 dump xmltree --file AndroidManifest.xml artifacts/chrome-apks/split_chrome.apk
```

Base manifest — 35 component elements, all unique `android:name`s:

| type | line | android:name | cross-reference |
|---|---|---|---|
| service | 106 | `org.chromium.content.app.SandboxedProcessService0` | present: yes |
| service | 107 | `org.chromium.content.app.SandboxedProcessService1` | present: yes |
| service | 108 | `org.chromium.content.app.NativeOnlySandboxedProcessService0` | present: **NO** |
| service | 112 | `org.chromium.content.app.NativeOnlySandboxedProcessService1` | present: **NO** |
| service | 119 | `org.chromium.content.app.PrivilegedProcessService0` | present: yes |
| service | 120 | `org.chromium.content.app.PrivilegedProcessService1` | present: yes |
| service | 121 | `org.chromium.content.app.PrivilegedProcessService2` | present: yes |
| service | 122 | `org.chromium.content.app.PrivilegedProcessService3` | present: yes |
| service | 123 | `org.chromium.content.app.PrivilegedProcessService4` | present: yes |
| service | 124 | `org.chromium.content.app.PrivilegedProcessService5` | present: yes |
| service | 125 | `org.chromium.content.app.PrivilegedProcessService6` | present: yes |
| service | 126 | `org.chromium.content.app.PrivilegedProcessService7` | present: yes |
| service | 127 | `org.chromium.content.app.PrivilegedProcessService8` | present: yes |
| service | 128 | `org.chromium.content.app.PrivilegedProcessService9` | present: yes |
| provider | 143 | `org.chromium.chrome.browser.util.ChromeFileProvider` | present: yes |
| provider | 146 | `org.chromium.chrome.browser.download.DownloadFileProvider` | present: yes |
| provider | 149 | `org.chromium.ui.dragdrop.DropDataContentProvider` | present: yes |
| provider | 151 | `org.chromium.ui.base.ClipboardTextDataProvider` | present: yes |
| provider | 153 | `org.chromium.chrome.browser.pdf.PdfContentProvider` | present: yes |
| provider | 155 | `org.chromium.chrome.browser.provider.ChromeBrowserProvider` | present: yes |
| provider | 158 | `org.chromium.chrome.browser.provider.PageContentProvider` | present: yes |
| provider | 160 | `org.chromium.chrome.browser.screenshotprovider.ScreenshotContentProvider` | present: yes |
| provider | 162 | `org.chromium.chrome.browser.autofill.AutofillThirdPartyModeContentProvider` | present: yes |
| service | 165 | `com.google.android.libraries.phenotype.registration.PhenotypeMetadataHolderService` | present: yes |
| activity | 177 | `com.google.android.play.core.common.PlayCoreDialogWrapperActivity` | present: yes |
| activity | 178 | `com.google.android.play.core.missingsplits.PlayCoreMissingSplitsActivity` | present: yes |
| activity | 179 | `com.google.android.gms.common.api.GoogleApiActivity` | present: yes |
| service | 183 | `com.google.firebase.components.ComponentDiscoveryService` | present: yes |
| receiver | 190 | `com.google.firebase.iid.FirebaseInstanceIdReceiver` | present: yes |
| service | 196 | `com.google.firebase.messaging.FirebaseMessagingService` | present: yes |
| service | 201 | `com.google.android.datatransport.runtime.backends.TransportBackendDiscovery` | present: yes |
| service | 204 | `com.google.android.datatransport.runtime.scheduling.jobscheduling.JobInfoSchedulerService` | present: yes |
| receiver | 207 | `com.google.android.datatransport.runtime.scheduling.jobscheduling.AlarmManagerSchedulerBroadcastReceiver` | present: yes |
| service | 209 | `org.chromium.components.background_task_scheduler.internal.BackgroundTaskJobService` | present: yes |
| receiver | 211 | `org.chromium.components.background_task_scheduler.internal.BackgroundTaskBroadcastReceiver` | present: yes |

`split_chrome` manifest — 113 component elements, all unique `android:name`s:

| type | line | android:name | cross-reference |
|---|---|---|---|
| activity | 20 | `org.chromium.chrome.browser.document.ChromeLauncherActivity` | present: yes |
| activity-alias | 23 | `org.chromium.chrome.browser.document.PdfLauncherActivityAlias` | alias -> `org.chromium.chrome.browser.document.ChromeLauncherActivity` (target present: yes) |
| activity-alias | 33 | `com.google.android.apps.chrome.IntentDispatcher` | alias -> `org.chromium.chrome.browser.document.ChromeLauncherActivity` (target present: yes) |
| activity | 202 | `org.chromium.chrome.browser.media.MediaLauncherActivity` | present: yes |
| activity-alias | 235 | `org.chromium.chrome.browser.media.AudioLauncherActivity` | alias -> `org.chromium.chrome.browser.media.MediaLauncherActivity` (target present: yes) |
| activity | 260 | `org.chromium.chrome.browser.media.DocumentPictureInPictureActivity` | present: yes |
| activity | 262 | `org.chromium.chrome.browser.media.PictureInPictureActivity` | present: yes |
| activity | 264 | `org.chromium.chrome.browser.LauncherShortcutActivity` | present: yes |
| activity | 267 | `org.chromium.chrome.browser.dragdrop.DragAndDropLauncherActivity` | present: yes |
| activity | 279 | `org.chromium.chrome.browser.incognito.IncognitoTabLauncher` | present: yes |
| activity | 286 | `org.chromium.chrome.browser.AutofillOptionsLauncher` | present: yes |
| activity | 295 | `org.chromium.chrome.browser.app.reengagement.ReengagementActivity` | present: yes |
| receiver | 297 | `org.chromium.chrome.browser.safe_browsing.PasswordProtectionBroadcastReceiver` | present: yes |
| receiver | 302 | `org.chromium.chrome.browser.upgrade.PackageReplacedBroadcastReceiver` | present: yes |
| receiver | 307 | `org.chromium.chrome.browser.notifications.channels.LocaleChangedBroadcastReceiver` | present: yes |
| receiver | 312 | `org.chromium.chrome.browser.actor.notifications.ActorBroadcastReceiver` | present: yes |
| activity | 320 | `org.chromium.chrome.browser.customtabs.CustomTabActivity` | present: yes |
| activity | 333 | `org.chromium.chrome.browser.customtabs.TranslucentCustomTabActivity` | present: yes |
| activity | 346 | `org.chromium.chrome.browser.ChromeTabbedActivity` | present: yes |
| activity-alias | 364 | `com.google.android.apps.chrome.Main` | alias -> `org.chromium.chrome.browser.ChromeTabbedActivity` (target present: yes) |
| activity | 391 | `org.chromium.chrome.browser.ChromeTabbedActivity2` | present: yes |
| activity | 404 | `org.chromium.chrome.browser.sync.ui.SyncTrustedVaultProxyActivity` | present: yes |
| activity | 406 | `org.chromium.chrome.browser.sync.ui.PassphraseActivity` | present: yes |
| activity | 408 | `org.chromium.chrome.browser.firstrun.LightweightFirstRunActivity` | present: yes |
| activity | 410 | `org.chromium.chrome.browser.firstrun.FirstRunActivity` | present: yes |
| activity | 412 | `com.google.cardboard.sdk.QrCodeCaptureActivity` | present: yes |
| activity | 414 | `org.chromium.chrome.browser.signin.SigninAndHistorySyncActivity` | present: yes |
| activity | 416 | `org.chromium.chrome.browser.device_lock.DeviceLockActivity` | present: yes |
| activity | 418 | `org.chromium.chrome.browser.settings.SettingsActivity` | present: yes |
| activity | 420 | `org.chromium.chrome.browser.site_settings.ManageSpaceActivity` | present: yes |
| activity | 422 | `org.chromium.chrome.browser.chrome_item_picker.ChromeItemPickerActivity` | present: yes |
| activity | 424 | `org.chromium.chrome.browser.app.bookmarks.BookmarkActivity` | present: yes |
| activity | 426 | `org.chromium.chrome.browser.app.bookmarks.BookmarkEditActivity` | present: yes |
| activity | 428 | `org.chromium.chrome.browser.app.bookmarks.BookmarkFolderPickerActivity` | present: yes |
| activity | 430 | `org.chromium.chrome.browser.app.download.home.DownloadActivity` | present: yes |
| activity-alias | 433 | `org.chromium.chrome.browser.download.DownloadActivity` | alias -> `org.chromium.chrome.browser.app.download.home.DownloadActivity` (target present: yes) |
| activity | 436 | `org.chromium.chrome.browser.history.HistoryActivity` | present: yes |
| activity | 438 | `org.chromium.chrome.browser.webapps.WebappLauncherActivity` | present: yes |
| activity-alias | 451 | `com.google.android.apps.chrome.webapps.WebappManager` | alias -> `org.chromium.chrome.browser.webapps.WebappLauncherActivity` (target present: yes) |
| activity-alias | 453 | `org.chromium.chrome.browser.webapps.SecureWebAppLauncher` | alias -> `org.chromium.chrome.browser.webapps.WebappLauncherActivity` (target present: yes) |
| activity | 461 | `org.chromium.chrome.browser.webapps.WebappActivity` | present: yes |
| activity-alias | 475 | `com.google.android.apps.chrome.webapps.WebappActivity` | alias -> `org.chromium.chrome.browser.webapps.WebappActivity` (target present: yes) |
| activity | 478 | `org.chromium.chrome.browser.webapps.SameTaskWebApkActivity` | present: yes |
| activity | 491 | `org.chromium.chrome.browser.webapps.ActivateWebApkActivity` | present: yes |
| activity | 498 | `org.chromium.chrome.browser.share.send_tab_to_self.SendTabToSelfShareTargetActivity` | present: yes |
| activity | 500 | `org.chromium.chrome.browser.BrowserRestartActivity` | present: yes |
| activity | 502 | `org.chromium.chrome.browser.init.LaunchFailedActivity` | present: yes |
| receiver | 505 | `org.chromium.chrome.browser.browserservices.InstalledWebappBroadcastReceiver` | present: yes |
| activity | 515 | `org.chromium.chrome.browser.browserservices.ClearDataDialogActivity` | present: yes |
| activity | 516 | `org.chromium.chrome.browser.browserservices.ManageTrustedWebActivityDataActivity` | present: yes |
| receiver | 531 | `org.chromium.chrome.browser.browserservices.ui.trustedwebactivity.DisclosureAcceptanceBroadcastReceiver` | present: yes |
| receiver | 532 | `org.chromium.chrome.browser.webapps.WebApkInstallBroadcastReceiver` | present: yes |
| service | 534 | `org.chromium.chrome.browser.photo_picker.DecoderService` | present: yes |
| service | 535 | `org.chromium.chrome.browser.actor.ActorForegroundService` | present: yes |
| service | 537 | `org.chromium.chrome.browser.download.DownloadForegroundService` | present: yes |
| service | 539 | `org.chromium.chrome.browser.download.DownloadBroadcastManager` | present: yes |
| receiver | 542 | `org.chromium.chrome.browser.quickactionsearchwidget.QuickActionSearchWidgetProvider$QuickActionSearchWidgetProviderSearch` | present: yes |
| receiver | 552 | `org.chromium.chrome.browser.quickactionsearchwidget.QuickActionSearchWidgetProvider$QuickActionSearchWidgetProviderDino` | present: yes |
| receiver | 562 | `com.google.android.apps.chrome.appwidget.bookmarks.BookmarkThumbnailWidgetProvider` | present: yes |
| service | 571 | `org.chromium.chrome.browser.bookmarkswidget.BookmarkWidgetService` | present: yes |
| activity | 573 | `org.chromium.chrome.browser.bookmarkswidget.BookmarkWidgetProxy` | present: yes |
| receiver | 575 | `org.chromium.chrome.browser.searchwidget.SearchWidgetProvider` | present: yes |
| activity | 586 | `org.chromium.chrome.browser.searchwidget.SearchActivity` | present: yes |
| service | 594 | `org.chromium.chrome.browser.services.gcm.ChromeGcmListenerService` | present: yes |
| service | 599 | `org.chromium.chrome.browser.services.gcm.GCMBackgroundService` | present: yes |
| service | 600 | `org.chromium.chrome.browser.services.gcm.InvalidationGcmUpstreamSender` | present: yes |
| service | 601 | `org.chromium.chrome.browser.notifications.NotificationService` | present: yes |
| receiver | 603 | `org.chromium.chrome.browser.notifications.NotificationService$Receiver` | present: yes |
| receiver | 604 | `org.chromium.chrome.browser.notifications.NotificationServiceImpl$Receiver` | present: yes |
| receiver | 618 | `org.chromium.chrome.browser.notifications.permissions.NotificationPermissionChangeReceiver` | present: yes |
| service | 625 | `org.chromium.chrome.browser.notifications.NotificationJobService` | present: yes |
| service | 626 | `org.chromium.chrome.browser.customtabs.CustomTabsConnectionService` | present: yes |
| service | 643 | `androidx.browser.customtabs.PostMessageService` | present: yes |
| service | 644 | `org.chromium.chrome.browser.crash.ChromeMinidumpUploadJobService` | present: yes |
| service | 645 | `org.chromium.chrome.browser.crash.MinidumpUploadService` | present: yes |
| service | 646 | `org.chromium.chrome.browser.incognito.IncognitoNotificationService` | present: yes |
| service | 647 | `org.chromium.components.payments.PaymentDetailsUpdateService` | present: yes |
| receiver | 653 | `org.chromium.chrome.browser.data_sharing.DataSharingNotificationManager$Receiver` | present: yes |
| receiver | 654 | `org.chromium.chrome.browser.announcement.AnnouncementNotificationManager$Receiver` | present: yes |
| service | 656 | `org.chromium.chrome.browser.notifications.NotificationIntentInterceptorService` | present: yes |
| receiver | 658 | `org.chromium.chrome.browser.notifications.NotificationIntentInterceptor$Receiver` | present: yes |
| activity | 660 | `org.chromium.chrome.browser.notifications.NotificationIntentInterceptor$TrampolineActivity` | present: yes |
| activity | 661 | `org.chromium.chrome.browser.price_tracking.PriceDropNotificationManagerImpl$TrampolineActivity` | present: yes |
| activity | 662 | `org.chromium.chrome.browser.price_tracking.PriceDropNotificationManagerImpl$DismissNotificationChromeActivity` | present: yes |
| activity | 663 | `org.chromium.chrome.browser.task_manager.ui.TaskManagerActivity` | present: yes |
| activity | 666 | `org.chromium.chrome.browser.devtools.DevToolsActivity` | present: yes |
| receiver | 674 | `org.chromium.chrome.browser.notifications.scheduler.DisplayAgent$Receiver` | present: yes |
| receiver | 675 | `org.chromium.chrome.browser.app.send_tab_to_self.SendTabToSelfNotificationReceiver` | present: yes |
| receiver | 676 | `org.chromium.chrome.browser.customtabs.CustomTabsShareBroadcastReceiver` | present: yes |
| receiver | 677 | `org.chromium.chrome.browser.sharing.sms_fetcher.SmsFetcherMessageHandler$NotificationReceiver` | present: yes |
| receiver | 678 | `org.chromium.chrome.browser.offlinepages.AutoFetchNotifier$CompleteNotificationReceiver` | present: yes |
| receiver | 679 | `org.chromium.chrome.browser.offlinepages.AutoFetchNotifier$InProgressCancelReceiver` | present: yes |
| service | 681 | `org.chromium.chrome.browser.media.MediaCaptureNotificationService` | present: yes |
| service | 682 | `org.chromium.chrome.browser.GracefulShutdownService` | present: yes |
| service | 683 | `org.chromium.chrome.browser.media.ui.ChromeMediaNotificationControllerServices$PlaybackListenerService` | present: yes |
| service | 688 | `org.chromium.chrome.browser.media.ui.ChromeMediaNotificationControllerServices$PresentationListenerService` | present: yes |
| service | 693 | `org.chromium.chrome.browser.media.ui.ChromeMediaNotificationControllerServices$CastListenerService` | present: yes |
| service | 698 | `org.chromium.chrome.browser.tracing.TracingNotificationService` | present: yes |
| service | 699 | `org.chromium.chrome.browser.app.bluetooth.BluetoothNotificationService` | present: yes |
| service | 700 | `org.chromium.chrome.browser.app.serial.SerialNotificationService` | present: yes |
| service | 701 | `org.chromium.chrome.browser.app.usb.UsbNotificationService` | present: yes |
| activity | 707 | `org.chromium.components.webxr.XrHostActivity` | present: yes |
| service | 717 | `org.chromium.chrome.browser.usage_stats.UsageStatsBrowserServiceProvider` | present: yes |
| activity | 723 | `org.chromium.chrome.browser.usage_stats.UsageStatsConsentActivity` | present: yes |
| receiver | 732 | `com.no.real.class.needed.receiver` | present: **NO** (placeholder name, never a class) |
| receiver | 737 | `com.google.android.apps.chrome.search_engines.SearchEngineChoiceNotificationReceiver` | present: yes |
| receiver | 742 | `com.google.android.apps.chrome.rlz.RevenueStatsConfigurationUpdateReceiver` | present: yes |
| receiver | 752 | `com.google.android.apps.chrome.webapps.WebApkInstallStatusReceiver` | present: yes |
| service | 760 | `org.chromium.components.payments.GooglePayDataCallbacksService` | present: yes |
| service | 765 | `com.google.android.apps.chrome.browser.media.ChromeAppContentProjectionService` | present: yes |
| service | 770 | `com.google.android.libraries.phenotype.registration.PhenotypeMetadataHolderService` | present: yes |
| activity | 796 | `androidx.core.pip.contentpip.ContentPipInternalActivity` | present: yes |
| activity | 800 | `com.google.ar.core.InstallActivity` | present: yes |

Summary of the cross-reference:

- Every class-valued component name exists with its exact name in the merged class list,
  with two exceptions in `base.apk`: `NativeOnlySandboxedProcessService0` and
  `NativeOnlySandboxedProcessService1` have **no class definition in any of the three dex
  files** (only manifest/string occurrences). Do not hook them.
- The only absent name in `split_chrome.apk` is the deliberately fake
  `com.no.real.class.needed.receiver`.
- 8 `activity-alias` names are alias names, not classes; every `targetActivity` class is
  present with its real name.
- Application-level references in `base.apk` (application element line 105):
  `android:name="org.chromium.chrome.browser.base.SplitChromeApplication"`,
  `android:appComponentFactory="org.chromium.chrome.browser.base.SplitCompatAppComponentFactory"`,
  `android:backupAgent="org.chromium.chrome.browser.backup.ChromeBackupAgent"`,
  `android:zygotePreloadName="org.chromium.content_public.app.ZygotePreload"` — all four
  present with real names.

Key stable component classes confirmed present: `ChromeLauncherActivity` (split line 20),
`ChromeTabbedActivity` (split line 346), `ChromeTabbedActivity2` (split line 391),
`ChromeTabbedActivity$Preload` (inner class of ChromeTabbedActivity), `CustomTabActivity`
(line 320), `FirstRunActivity` (line 410), `SplitChromeApplication` (base line 105),
`SplitCompatAppComponentFactory` (base line 105).

## 2. Native-name constraints

### 2.1 Dynamic symbols (`artifacts/elf/dynsyms.txt`)

The dynamic symbol table (1,059 entries) exports exactly **350** `Java_*` names:

- **349** are `Java_J_N_<Suffix>` abbreviations. They map to the static native methods of
  class `J.N` (`LJ/N;`, defined in base `classes.dex`): the dex method table contains 340
  native methods and **340 of the 349 suffixes match exactly**. The other 9 suffixes
  (`OJOOOOO`, `VFFIIJ`, `VIIIJJ`, `VIIIJJOOOOO`, `VIIJJ`, `VIIJJOO`, `VIJJJOO`, `VIJOZZ`,
  `ZFFJO`) no longer have a method in this dex (dead-stripped after the .so was built).
- **1** is a full name:
  `Java_com_google_cardboard_sdk_QrCodeCaptureActivity_nativeIncrementDeviceParamsChangedCount`
  -> class `com.google.cardboard.sdk.QrCodeCaptureActivity`, method
  `nativeIncrementDeviceParamsChangedCount` (present in `split_chrome` `classes.dex` with
  one native method).
- **0** names start with `Java_org_chromium_*`.

Conclusion for task 2: native exported symbols do **not** pin the name of any
`org.chromium` class or method. All Java->native entry points of Chromium are concentrated
in `J.N`; the original Chromium class cannot be recovered from a `Java_J_N_*` suffix
because the suffix encodes the parameter signature, not the owning class or method.

Native methods present in the dex files (`dexdump`, access flag `NATIVE`):

- base: `J.N` (340), `org.chromium.base.library_loader.LinkerJni` (7)
- `split_chrome`: `com.google.cardboard.sdk.QrCodeCaptureActivity` (1),
  `com.google.ar.core.ArCoreApkJniAdapter` (1)
- `split_on_demand`: only third-party classes (androidx.ink, elements, yoga, etc.)

`LinkerJni` is real-named because of the R8 rule below (`-keepclasseswithmembernames ...
{ native <methods>; }`); its native code lives in the auxiliary `libchromium_linker.so`,
not in `libchrome.so`.

### 2.2 Native->Java class-name pool in libchrome.so (the actual name lock)

`libchrome.so` contains the JNI Zero called-by-native registration string pool: a
contiguous, lexicographically sorted, NUL-separated pool of Java class names in dotted
form (the shape produced by `jni_zero/codegen/called_by_native_header.py`,
`kClassNameStringPool`). Extracted from the .so:

- pool size: 52,251 bytes, 869 class names
- 866 of 869 names exist in `all-dex-classes.txt`; the only absentees are
  `android.graphics.Rect`, `android.graphics.RectF` (framework) and
  `org.chromium.chrome.browser.tab.TabAndroidTestHelper` (test-only)
- `org.chromium.content.browser.BrowserStartupControllerImpl` is an entry at file offset
  8,099,195, and the full dotted string occurs exactly once in the .so

The R8 rule that keeps those names (Chromium's merged proguard flags, jni_zero section,
verified in `upstream/chromium/src/chrome/android/expectations/chrome_public_bundle.proguard_flags.expected`):

```
-keepclasseswithmembers,includedescriptorclasses,allowaccessmodification,allowoptimization class ** {
  @**org.jni_zero.CalledByNative <methods>;
}
-keepclasseswithmembers,includedescriptorclasses,allowaccessmodification,allowoptimization class ** {
  @**org.jni_zero.CalledByNativeUnchecked <methods>;
}
-keepclasseswithmembernames,includedescriptorclasses,allowaccessmodification class ** {
  native <methods>;
}
```

This means: every class with an `@CalledByNative` method keeps its class name and the
annotated method names; every class with a `native` method keeps its class name. This is
a build-level hard guarantee, not an observation of one build.

Strings verified directly in `libchrome.so` (each count = 1):

| string | meaning |
|---|---|
| `org.chromium.content.browser.BrowserStartupControllerImpl` | CalledByNative class name |
| `browserStartupComplete` | CalledByNative method |
| `minimalBrowserStartupComplete` | CalledByNative method |
| `shouldStartGpuProcessOnBrowserStartup` | CalledByNative method |
| `loadFullBrowser` | CalledByNative method of NativeStartupBridge |
| `registerThreadSafeNativeApplicationStateListener` | CalledByNative method of ApplicationStatus |
| `getStateForApplication` | CalledByNative method of ApplicationStatus |
| `hasVisibleActivities` | CalledByNative method of ApplicationStatus |

`ChromeBrowserInitializer` is not in the class-name pool and has no `@CalledByNative`
method; consequently its class and method names are not preserved.

## 3. dexdump method-table search for the eight requested methods

Commands: `dexdump -n <dex>` for each of the three cached dex files, streaming parser
tracking the current `Class descriptor` and method-table entries; cross-checked by raw
byte counts of each method name in each dex.

| method | base `classes.dex` | `split_chrome` | `split_on_demand` |
|---|---|---|---|
| `finishNativeInitialization` | absent (0) | 24 methods, all `()V` (details below) | absent (0) |
| `onStartupSuccess` | absent (0) | absent (0) | absent (0) |
| `onStartupFailure` | absent (0) | absent (0) | absent (0) |
| `browserStartupComplete` | 1: `Lorg/chromium/content/browser/BrowserStartupControllerImpl;` `(IJJ)V` static | absent (0) | absent (0) |
| `minimalBrowserStartupComplete` | 1: same class, `()V` static | absent (0) | absent (0) |
| `startBrowserProcessesSync` | absent (0) | absent (0) | absent (0) |
| `startBrowserProcessesAsync` | absent (0) | absent (0) | absent (0) |
| `handleSynchronousStartup` | absent (0) | absent (0) | absent (0) |

`finishNativeInitialization` containing class descriptors (all in `split_chrome`, all
no-arg `()V`):

- Real class name, stable (10):
  `Lorg/chromium/chrome/browser/ChromeTabbedActivity;`,
  `Lorg/chromium/chrome/browser/customtabs/CustomTabActivity;`,
  `Lorg/chromium/chrome/browser/devtools/DevToolsActivity;`,
  `Lorg/chromium/chrome/browser/firstrun/FirstRunActivity;`,
  `Lorg/chromium/chrome/browser/firstrun/LightweightFirstRunActivity;`,
  `Lorg/chromium/chrome/browser/media/PictureInPictureActivity;`,
  `Lorg/chromium/chrome/browser/searchwidget/SearchActivity;`,
  `Lorg/chromium/chrome/browser/share/send_tab_to_self/SendTabToSelfShareTargetActivity;`,
  `Lorg/chromium/chrome/browser/signin/SigninAndHistorySyncActivity;`,
  `Lorg/chromium/chrome/browser/sync/ui/SyncTrustedVaultProxyActivity;`
- Package name real but simple class name obfuscated (1, not a stable hook):
  `Lorg/chromium/chrome/browser/customtabs/a;`
- Fully obfuscated class names (13, not hookable by name):
  `Len3;`, `Lbc9;`, `Lc0g;`, `Le91;`, `Li9b;`, `Ldma;`, `Legi;`, `Lfho;`, `Lgi4;`,
  `Ljf8;`, `Lnr4;`, `Ltn0;`, `Ly98;`

The revoked/obfuscated method names (`startBrowserProcessesSync`,
`startBrowserProcessesAsync`) do exist as functionality inside the real
`BrowserStartupControllerImpl` class but under obfuscated names visible in the dex method
table: `i(ZZLln3;)V` and `j(Z)V`. `onStartupSuccess` / `onStartupFailure` survive only as
obfuscated callback methods in obfuscated classes. `handleSynchronousStartup` does not
exist as a string anywhere in the three dex files.

## 4. Ranked browser-startup-complete hook candidates

Reliability tiers:
**T1** = name forced by the JNI Zero `@CalledByNative` keep rule and verified in
`libchrome.so`; **T2** = manifest/framework-forced class name with the method name
present in the final dex; **T3** = empirically present only (no build-level guarantee).

1. **[T1] `org.chromium.content.browser.BrowserStartupControllerImpl#browserStartupComplete(int, long, long)`**
   (`static void`).
   Evidence: dex method descriptor
   `Lorg/chromium/content/browser/BrowserStartupControllerImpl;->browserStartupComplete(IJJ)V`
   in base `classes.dex`; class + method names occur in `libchrome.so`; class is a
   JNI Zero class-name-pool entry; upstream native caller
   `content/browser/android/browser_startup_controller.cc` invokes
   `Java_BrowserStartupControllerImpl_browserStartupComplete`. Fires when full browser
   process startup completes. Best completion signal, and the class is confirmed live
   because the real ChromeBrowserInitializer (obfuscated `bm4`) resolves its singleton via
   `BrowserStartupControllerImpl.e()`.

2. **[T1] `org.chromium.content.browser.BrowserStartupControllerImpl#minimalBrowserStartupComplete()`**
   (`static void`).
   Evidence: dex descriptor
   `Lorg/chromium/content/browser/BrowserStartupControllerImpl;->minimalBrowserStartupComplete()V`
   in base `classes.dex`; method string in `libchrome.so`; upstream caller
   `browser_startup_controller.cc` line 34. Fires when minimal browser startup completes
   (background/minimal-browser processes).

3. **[T2] `org.chromium.chrome.browser.ChromeTabbedActivity#finishNativeInitialization()`**
   (`void`, public final).
   Evidence: manifest `split_chrome` line 346 (real class name, kept); dex descriptor
   `Lorg/chromium/chrome/browser/ChromeTabbedActivity;->finishNativeInitialization()V` in
   `split_chrome` `classes.dex`. This is the activity-level post-native hook; it also
   covers `ChromeTabbedActivity2` and `ChromeTabbedActivity$Preload` because both extend
   `ChromeTabbedActivity` and do not override the method. Method-name guarantee is not
   JNI-based; the name is present in this build and in all 10 real-name manifest
   activities listed in section 3.

4. **[T2] `finishNativeInitialization()` on the other manifest activities**:
   `CustomTabActivity`, `FirstRunActivity`, `LightweightFirstRunActivity`,
   `DevToolsActivity`, `PictureInPictureActivity`, `SearchActivity`,
   `SendTabToSelfShareTargetActivity`, `SigninAndHistorySyncActivity`,
   `SyncTrustedVaultProxyActivity`.
   Evidence: same dex descriptor pattern, each class appears in the split manifest and in
   `all-dex-classes.txt`; use these for launch paths that do not go through
   `ChromeTabbedActivity` (custom tabs, first run, picture-in-picture, search widget).

5. **[T1] `org.chromium.chrome.browser.init.NativeStartupBridge#loadFullBrowser()`**
   (`static void`).
   Evidence: dex descriptor
   `Lorg/chromium/chrome/browser/init/NativeStartupBridge;->loadFullBrowser()V` in
   `split_chrome` `classes.dex`; class is in the JNI Zero class-name pool; method string
   `loadFullBrowser` occurs in `libchrome.so`; upstream
   `chrome/browser/android/startup_bridge.cc` invokes
   `Java_NativeStartupBridge_loadFullBrowser`. Not a completion callback; it is the
   native-triggered request to upgrade minimal browser to full browser, so it only fires
   in minimal-browser mode. Listed because its names are hard-guaranteed.

6. **[T1, auxiliary] `org.chromium.base.ApplicationStatus#registerThreadSafeNativeApplicationStateListener()`**
   (`static void`).
   Evidence: dex descriptor in base `classes.dex`
   (`Lorg/chromium/base/ApplicationStatus;->registerThreadSafeNativeApplicationStateListener()V`);
   class in JNI pool; method string in `libchrome.so`. Native-ready signal, not a startup
   completion event; `getStateForApplication()` and `hasVisibleActivities()` are likewise
   real and JNI-locked and can be used as lifecycle queries.

## 5. Ranked application-created hook candidates

1. **[T2] `org.chromium.chrome.browser.base.SplitChromeApplication#onCreate()`**
   (`public final void`).
   Evidence: manifest `base.apk` application element line 105 sets
   `android:name="org.chromium.chrome.browser.base.SplitChromeApplication"`; dex class
   descriptor `Lorg/chromium/chrome/browser/base/SplitChromeApplication;` is defined in
   base `classes.dex`; dex method table shows `onCreate ()V PUBLIC FINAL`. It is the
   framework `Application.onCreate` override, so its name cannot be renamed; fires once
   per app process at application creation.

2. **[T2] `org.chromium.chrome.browser.base.SplitChromeApplication#attachBaseContext(android.content.Context)`**
   (`public final void`).
   Evidence: same manifest application class and base-dex descriptor; dex method table
   shows `attachBaseContext (Landroid/content/Context;)V PUBLIC FINAL`. Earliest
   application-level context hook, runs before `onCreate`.

3. **[T2] `org.chromium.chrome.browser.base.SplitCompatAppComponentFactory#instantiateActivity/instantiateService/instantiateReceiver/instantiateProvider`**
   Evidence: manifest `base.apk` line 105 sets
   `android:appComponentFactory="org.chromium.chrome.browser.base.SplitCompatAppComponentFactory"`;
   class descriptor is in base `classes.dex`; the four methods appear with real names
   (`instantiateActivity`, `instantiateProvider`, `instantiateReceiver`,
   `instantiateService`) as framework overrides. These fire per component creation and
   are a fallback for processes whose entry point is a service/provider/receiver rather
   than an activity.

4. **[T1, auxiliary] `org.chromium.base.ApplicationStatus` native-called methods**
   (`getStateForApplication()`, `hasVisibleActivities()`,
   `registerThreadSafeNativeApplicationStateListener()`).
   Evidence: class and method names are JNI Zero-locked (present in `libchrome.so`), but
   these are native-ready / state-query hooks, not creation events. The actual
   `initialize(Application)` entry point is renamed in the dex; hooking it by source name
   is not possible.

5. **[fallback only] `android.app.Application#onCreate()`** filtered by
   `instanceof org.chromium.chrome.browser.base.SplitChromeApplication`.
   Generic framework hook; no Chrome name dependency, but not host-specific and cannot be
   used if LSPosed scope is restricted to host classes only.

## 6. Invalid list — do not use

1. **`org.chromium.chrome.browser.init.ChromeBrowserInitializer#handleSynchronousStartup()`
   — the currently used hook. INVALID.**
   Evidence:
   - No class descriptor `Lorg/chromium/chrome/browser/init/ChromeBrowserInitializer;`
     exists in any of the three dex files, and `org.chromium.chrome.browser.init.
     ChromeBrowserInitializer` is absent from `all-dex-classes.txt`.
   - The method-name string `handleSynchronousStartup` occurs **0 times** in all three
     dex files (byte search), so even the obfuscated class has no such method left
     (R8 inlined `handleSynchronousStartup()` into callers).
   - The real ChromeBrowserInitializer is the obfuscated class `bm4`
     (descriptor `Lbm4;`, `split_chrome` `classes.dex`). Identification proof from its
     bytecode: it embeds the strings
     `"ChromeBrowserInitializer.startChromeBrowserProcessesAsync"` and
     `"ChromeBrowserInitializer.startChromeBrowserProcessesSync"`, has the
     `static Lbm4; d` singleton, a `static BrowserStartupControllerImpl e` field, and
     calls `BrowserStartupControllerImpl.e()`, `BrowserStartupControllerImpl.i(ZZLln3;)V`
     and `BrowserStartupControllerImpl.j(Z)V` exactly like upstream
     `ChromeBrowserInitializer.handlePostNativeStartup`.
   - The final dex method table of `bm4` is only `<clinit>`, `a(ZLen3;)V`, `b(Len3;)V`,
     `c(Z)V`, `d(Runnable)V` — no stable public name survives.
   - Not in `libchrome.so`'s JNI class-name pool; no keep rule protects it.
   - Current source location: `loader/lsposed/src/main/java/org/cem/loader/lifecycle/
     BrowserProcessHook.java:47-48` (`findClass(...ChromeBrowserInitializer...)` and
     `findAndHookMethod(initializer, "handleSynchronousStartup", ...)`) can never resolve.

2. **Any method of `org.chromium.chrome.browser.init.ChromeBrowserInitializer`.**
   Class name is obfuscated to `bm4`; all interesting methods are renamed (`a`, `b`, `c`,
   `d`) and may change on every build.

3. **`org.chromium.content.browser.BrowserStartupControllerImpl#startBrowserProcessesSync(boolean)`
   / `#startBrowserProcessesAsync(...)`.**
   Class name is stable, but the method names are absent from every dex; the dex method
   table contains the functionality as obfuscated `j(Z)V` (sync) and `i(ZZLln3;)V`
   (async). Do not hook by these source names.

4. **`org.chromium.content.browser.BrowserStartupControllerImpl#onStartupSuccess/onStartupFailure`.**
   Method-name strings occur 0 times in all three dex files; callbacks live in obfuscated
   classes. (Only `browserStartupComplete`, `minimalBrowserStartupComplete`,
   `shouldStartGpuProcessOnBrowserStartup` survive with real names in this class.)

5. **`org.chromium.base.library_loader.LibraryLoader` (any method).**
   Class descriptor is absent from all three dex files and from `all-dex-classes.txt`;
   only the plain string `LibraryLoader` remains (log/trace text). Not a hook target in
   this build.

6. **`org.chromium.base.ApplicationStatus#registerApplicationStateListener(...)`,
   `#initialize(...)` and other non-native-called methods.**
   The class name is real (JNI pool), but only `getStateForApplication`,
   `hasVisibleActivities` and `registerThreadSafeNativeApplicationStateListener` keep real
   method names; `registerApplicationStateListener` occurs 0 times in the dex.

7. **Manifest aliases and placeholder components.**
   `PdfLauncherActivityAlias`, `com.google.android.apps.chrome.IntentDispatcher`,
   `AudioLauncherActivity`, `com.google.android.apps.chrome.Main`,
   `org.chromium.chrome.browser.download.DownloadActivity` (alias),
   `WebappManager`, `SecureWebAppLauncher`,
   `com.google.android.apps.chrome.webapps.WebappActivity`, and
   `com.no.real.class.needed.receiver` are not class definitions; hook their
   `targetActivity` classes instead.

8. **`org.chromium.content.app.NativeOnlySandboxedProcessService0/1`.**
   Referenced by the base manifest but defined in no dex file; do not hook.

9. **`org.chromium.chrome.browser.ChromeTabbedActivity2#finishNativeInitialization`.**
   `ChromeTabbedActivity2` declares only `<init>()V` and `M1(Intent,Bundle)I`; it inherits
   `finishNativeInitialization` from `ChromeTabbedActivity`. Hook
   `ChromeTabbedActivity#finishNativeInitialization` instead.

## 7. Correction to one established fact (with evidence)

The brief states "`org.chromium.content.browser.BrowserStartupControllerImpl` exists only
under the obfuscated name Lbm4". Direct dexdump evidence contradicts the identification:

- `dexdump -n artifacts/tmp-classes.dex` (base `classes.dex`) contains a class definition
  `Class descriptor : 'Lorg/chromium/content/browser/BrowserStartupControllerImpl;'`
  with static methods `browserStartupComplete(IJJ)V`,
  `minimalBrowserStartupComplete()V`, `shouldStartGpuProcessOnBrowserStartup()Z`, and the
  obfuscated `e()Lorg/chromium/content/browser/BrowserStartupControllerImpl;` accessor.
- That exact dotted name is in `libchrome.so`'s JNI Zero class-name pool, and JNI Zero's
  R8 rule preserves it.
- `Lbm4;` (class `bm4`) is **ChromeBrowserInitializer**, not
  BrowserStartupControllerImpl: its bytecode contains the ChromeBrowserInitializer trace
  strings, and its field/calls reference the real `BrowserStartupControllerImpl` class
  (`sget-object Lbm4;.e:Lorg/chromium/content/browser/BrowserStartupControllerImpl;`,
  `invoke-static ... BrowserStartupControllerImpl.e()`).

Practical consequence: the reliable hook is the real-named base-dex class
`org.chromium.content.browser.BrowserStartupControllerImpl`, whose
`browserStartupComplete` / `minimalBrowserStartupComplete` methods are protected by the
`@CalledByNative` keep rule. The obfuscated `bm4` is the class that is unusable for
name-based hooking.

## 8. Reproduction commands

```
python -I - <<'PY'   # dex integrity / extraction check
import hashlib, zipfile
for apk, ent in [('artifacts/chrome-apks/base.apk','classes.dex'),
                 ('artifacts/chrome-apks/split_chrome.apk','classes.dex'),
                 ('artifacts/chrome-apks/split_on_demand.apk','classes.dex')]:
    d = zipfile.ZipFile(apk).read(ent)
    print(apk, len(d), hashlib.sha256(d).hexdigest())
PY

$ANDROID_SDK_ROOT/build-tools/<ver>/dexdump -n artifacts/tmp-classes.dex
$ANDROID_SDK_ROOT/build-tools/<ver>/dexdump -n artifacts/dex-scratch/split_chrome.dex
$ANDROID_SDK_ROOT/build-tools/<ver>/dexdump -n artifacts/dex-scratch/one.dex

# method tables and class descriptors were parsed from these streams; raw byte checks:
python -I -c "d=open('artifacts/tmp-classes.dex','rb').read(); print(d.count(b'browserStartupComplete'), d.count(b'handleSynchronousStartup'))"
python -I -c "d=open('artifacts/dex-scratch/split_chrome.dex','rb').read(); print(d.count(b'handleSynchronousStartup'), d.count(b'finishNativeInitialization'))"

# JNI Zero class-name pool in libchrome.so (sorted NUL-separated dotted class names,
# 869 entries, 866 present in all-dex-classes.txt; BrowserStartupControllerImpl at offset 8,099,195)
python -I -c "d=open('artifacts/elf/libchrome.so','rb').read(); print(d.find(b'org.chromium.content.browser.BrowserStartupControllerImpl\x00'))"

aapt2 dump xmltree --file AndroidManifest.xml artifacts/chrome-apks/base.apk
aapt2 dump xmltree --file AndroidManifest.xml artifacts/chrome-apks/split_chrome.apk
```