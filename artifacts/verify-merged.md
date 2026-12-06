# Host capability matrix — base.apk + split_chrome.apk + split_on_demand.apk

**Conclusion:** host does NOT contain the compiled extension system; engine must supply it and grafting requires replacing stub factories

## Java classes

| class | kind | present | category | apks |
|---|---|---|---|---|
| `org.chromium.chrome.browser.ui.extensions.ExtensionUi` | stub-surface | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.ui.extensions.ExtensionUiBackend` | stub-surface | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.ui.extensions.ExtensionUiBackendImpl` | impl | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.ui.extensions.ExtensionAction` | impl | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.ui.extensions.ExtensionActionsBridge` | impl | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.ui.extensions.ExtensionActionPopupContents` | impl | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.ui.extensions.ExtensionsMenuBridge` | impl | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.ui.extensions.ExtensionsToolbarBridge` | impl | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.ui.extensions.ExtensionInstallDialogBridge` | impl | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.ui.extensions.ExtensionDeveloperPrivateBridge` | impl | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.ui.extensions.browser_window_helper.ExtensionBrowserWindowHelperBridgeFactory` | factory | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.ui.extensions.side_panel.ExtensionSidePanelManagerBridgeFactory` | factory | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.ui.extensions.windowing.ExtensionWindowControllerBridgeFactory` | factory | False | 4-absent-must-come-from-cem |  |
| `org.chromium.chrome.browser.profiles.Profile` | core | True | 1-directly-reusable | split_chrome.apk |
| `org.chromium.chrome.browser.browser_controls.BrowserControlsVisibilityManager` | core | False | 4-absent-must-come-from-cem |  |

## Native symbols

### libchrome.so
0/7 present — 5-not-attachable-as-separate-lib

Missing:
- `_Znwm`
- `_ZdlPv`
- `_ZN4base11CommandLine17ForCurrentProcessEv`
- `_ZN4base11PathService3GetEiPNS_8FilePathE`
- `_ZNK4base11FeatureList9IsEnabledERKNS_7FeatureE`
- `_ZN10extensions17ExtensionRegistry3GetEPN7content14BrowserContextE`
- `_ZN10extensions15ExtensionSystem3GetEPN7content14BrowserContextE`
