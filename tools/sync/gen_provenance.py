#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Generate the machine-readable provenance manifest.

Every upstream-derived component is listed with:

  * the upstream repository, pinned commit and original path;
  * the git blob id and SHA-256 of the pristine pinned file, read from the
    upstream checkout's object database (never the patched working tree);
  * the checkout-local adaptation (a patch entry of a declared stack, or a
    local file that ports the upstream semantics);
  * a derivation rule that states how the runtime obtains the code.

The manifest is deterministic. ``--check`` regenerates it in memory and fails
if the committed file no longer matches, so CI catches hand edits.

    python tools/sync/gen_provenance.py
    python tools/sync/gen_provenance.py --check
"""

from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402
from tools.sync import apply_patches as ap  # noqa: E402

OUTPUT = cc.REPO_ROOT / "provenance" / "upstream-provenance.json"
SRC = cc.UPSTREAM_DIR / "chromium" / "src"
PRODUCTION_STACK = "chromorph-production"

# Derivations:
#   linked-upstream       the production GN closure compiles the upstream file
#   adapted-copy          a local file ports the upstream file, keeping upstream
#                         semantics and replacing only host seams
#   host-adapter          host-side implementation of a surface the official
#                         Chrome APK cannot be modified to provide; upstream
#                         files are the behavioural reference, not linked
#   vendored-build-output a build product captured from the pinned reference
#                         build, served verbatim by the runtime
COMPONENTS = [
    {
        "id": "runtime_apk_optimization",
        "derivation": "linked-upstream",
        "upstream": [
            "build/config/android/rules.gni",
            "build/config/android/internal_rules.gni",
            "build/config/android/config.gni",
            "extensions/BUILD.gn",
            "extensions/browser/BUILD.gn",
            "extensions/common/BUILD.gn",
            "extensions/common/api/BUILD.gn",
            "extensions/renderer/BUILD.gn",
            "tools/json_schema_compiler/json_schema_api.gni",
            "build/config/compiler/BUILD.gn",
        ],
        "local": [
            "engine/extension_apk/BUILD.gn",
            "engine/configs/cem_extension_runtime.args.gn",
        ],
        "notes": [
            "Use android_apk R8 optimization and manifest and JNI keep rules. "
            "Preserve names and the native bootstrap. Patch 0011 opts in to -Oz for "
            "the Android extension core and generated types in the standalone build. "
            "Keep common engine, media, TLS, allocator and isolation flags unchanged.",
        ],
    },
    {
        "id": "runtime_chromium_version",
        "derivation": "linked-upstream",
        "upstream": [
            "base/android/java/src/org/chromium/base/ApkInfo.java",
            "base/android/apk_info.cc",
            "base/version_info/version_info.cc",
            "chrome/common/extensions/manifest_handlers/minimum_chrome_version_checker.cc",
            "build/util/process_version.gni",
            "chrome/VERSION",
        ],
        "local": [
            "engine/extension_apk/BUILD.gn",
            "engine/extension_apk/java/ChromiumVersion.java.version",
            "engine/extension_apk/java/src/org/chromorph/extension_runtime/ExtensionRuntimeApplication.java",
        ],
        "notes": [
            "Generate the embedded version from chrome/VERSION with process_version. "
            "Supply it through ApkInfo.setBrowserPackageInfo before native startup. "
            "Keep the APK product version and the upstream minimum version check independent.",
        ],
    },
    {
        "id": "host_isolated_content_messaging",
        "derivation": "adapted-copy",
        "upstream": [
            "extensions/browser/api/messaging/message_service.cc",
            "extensions/browser/api/messaging/message_service.h",
            "extensions/browser/extension_api_frame_id_map.h",
            "extensions/common/user_script.h",
            "extensions/browser/api/messaging/messaging_delegate.h",
            "extensions/browser/api/messaging/message_port.h",
            "extensions/common/api/messaging/messaging_endpoint.h",
            "extensions/renderer/api/messaging/native_renderer_messaging_service.cc",
            "content/browser/devtools/protocol/target_handler.cc",
            "content/public/browser/child_process_host.h",
            "content/browser/child_process_host_impl.cc",
            "content/browser/devtools/devtools_url_loader_interceptor.cc",
            "extensions/browser/api/declarative_net_request/ruleset_matcher_base.cc",
            "extensions/browser/api/declarative_net_request/request_params.cc",
            "extensions/browser/api/declarative_net_request/request_action.h",
            "extensions/browser/api/declarative_net_request/ruleset_manager.cc",
            "extensions/browser/api/declarative_net_request/rules_monitor_service.cc",
            "extensions/browser/api/declarative_net_request/utils.cc",
            "extensions/browser/api/web_request/web_request_info.cc",
            "extensions/browser/api/web_request/web_request_permissions.cc",
            "content/browser/devtools/protocol/fetch_handler.cc",
            "content/browser/devtools/protocol/network_handler.cc",
            "third_party/blink/public/devtools_protocol/domains/Network.pdl",
            "third_party/blink/public/devtools_protocol/domains/Fetch.pdl",
            "extensions/browser/load_and_localize_file.cc",
            "extensions/browser/extension_user_script_loader.cc",
            "extensions/browser/extension_prefs.h",
            "components/prefs/pref_service.h",
            "extensions/browser/user_script_manager.cc",
            "extensions/browser/user_script_world_configuration_manager.cc",
            "extensions/browser/api/user_scripts/user_scripts_api.cc",
            "extensions/renderer/api/messaging/messaging_util.cc",
            "extensions/common/manifest_handlers/csp_info.cc",
            "services/network/public/cpp/content_security_policy/content_security_policy.cc",
            "third_party/blink/public/devtools_protocol/domains/Page.pdl",
            "third_party/blink/renderer/bindings/core/v8/isolated_world_csp.cc",
            "extensions/renderer/isolated_world_manager.cc",
            "extensions/browser/api/scripting/scripting_api.cc",
            "extensions/browser/api/scripting/scripting_api.h",
            "extensions/browser/scripting_utils.cc",
            "extensions/browser/script_executor.cc",
            "extensions/common/mojom/code_injection.mojom",
            "extensions/renderer/script_injection.cc",
            "third_party/blink/public/devtools_protocol/domains/CSS.pdl",
            "third_party/inspector_protocol/crdtp/status.cc",
            "third_party/blink/renderer/core/inspector/inspector_css_agent.cc",
            "third_party/blink/renderer/core/inspector/inspector_style_sheet.cc",
            "third_party/blink/renderer/core/css/style_engine.cc",
            "third_party/blink/renderer/core/css/style_sheet_collection.cc",
            "extensions/renderer/extension_injection_host.cc",
            "extensions/renderer/user_script_set.cc",
            "extensions/renderer/user_script_injector.cc",
            "extensions/renderer/script_injection_manager.cc",
            "extensions/common/manifest_handlers/content_scripts_handler.cc",
            "extensions/common/permissions/permissions_data.cc",
            "extensions/common/user_script.cc",
            "extensions/renderer/api/runtime_hooks_delegate.cc",
            "content/public/android/java/src/org/chromium/content/browser/framehost/RenderFrameHostImpl.java",
            "third_party/blink/renderer/core/inspector/inspector_page_agent.cc",
        ],
        "local": [
            "engine/extension_apk/chromorph_content_world.cc",
            "engine/extension_apk/chromorph_content_world.h",
            "engine/extension_apk/content_script_schedule.h",
            "engine/extension_apk/script_frame_tree.h",
            "engine/extension_apk/network_renderer.h",
            "loader/lsposed/src/main/java/org/cem/loader/cdp/CdpClient.java",
            "engine/extension_apk/chromorph_extensions_browser_client.cc",
            "engine/extension_apk/java/src/org/chromorph/extension_runtime/ExtensionRuntimeService.java",
            "engine/extension_apk/java/src/org/chromorph/extension_runtime/NativeExtensionEngineRuntime.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/ContentScriptHost.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/ContentScriptBundle.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/ContentScriptPlan.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/DocumentInjection.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/DocumentRequests.java",
            "loader/lsposed/src/main/java/org/cem/loader/dnr/DnrFetchExecutor.java",
            "loader/lsposed/src/main/java/org/cem/loader/dnr/DnrTargetSessions.java",
            "loader/lsposed/src/main/assets/engine/content-transport.js",
        ],
        "notes": [
            "Patch 0010 delegates native scripting requests to a verified host frame and returns "
            "ScriptExecutor frame results. Use native injection keys and isolated per-document "
            "sheet ownership. Inspector sheets have distinct cascade order from InjectSheet. "
            "Patch 0009 validates active primary and child FrameData on the authenticated path. "
            "Match all_frames with UserScript::MatchesDocument, route explicit recipients with "
            "the same logical IDs as webNavigation and revoke replaced document ports. "
            "Patch 0008 preserves native user-script endpoints under the same remote-frame ACL. "
            "Select the default USER_SCRIPT world from Chromium registrations only with an active "
            "permission, per-extension toggle and allowed page. Validate the isolated CSP through "
            "Chromium, preserving extension self sources. Require typed host CSP support and "
            "the configured messaging bit before attaching user-script transport. "
            "Preserve the existing persistent ID on partial updates through production patch 0006. "
            "Retain the existing loopback executor. Separately join secure top-level GET Fetch and XHR "
            "observations by verified renderer, document, frame, loader, session and network ID. "
            "Accept either event order and release unverified pauses unchanged. Reserve embedder "
            "child IDs through ChildProcessHost for the lifetime of the authenticated renderer mapping. "
            "Use WebRequestPermissions and RulesetManager before cancelling a paused HTTPS fetch. "
            "Require a live target session and peer, cancel both BLOCK and COLLAPSE requests. "
            "For negotiated tab ports, use the original MessagePort::DispatchOnConnect "
            "sender and require its extension ID, origin and URL to agree with the receiver. "
            "Patch 0007 schedules pending preference writes at the upstream dynamic-script "
            "store update boundary, including removal of the final persistent registration. "
            "Read native manifest and registered content scripts from the enabled extension. "
            "Require explicit allowed access for each source. Deliver isolated and unprivileged "
            "main-world files on distinct, authenticated plans using observed Blink milestones. "
            "Post-commit and post-load delivery cannot guarantee native start and idle timing. "
            "Load signed files through Chromium. Transfer large ordered file lists in bounded "
            "parts and validate the entire list before execution. Bind each host isolated context to a fresh "
            "frame challenge and an authenticated Chrome session. Transport same-extension "
            "JSON messages through native MessagePort and MessageService, retaining sender "
            "checks on ordinary renderer requests. Keep handling paused loopback requests "
            "independent of target discovery and attachment.",
        ],
    },
    {
        "id": "debug_extension_target_inspection",
        "derivation": "adapted-copy",
        "upstream": [
            "content/shell/browser/shell_devtools_manager_delegate.cc",
            "content/public/browser/android/devtools_auth.h",
            "content/public/browser/devtools_manager_delegate.h",
        ],
        "local": [
            "engine/extension_apk/extension_browser_client.cc",
            "engine/extension_apk/extension_browser_client.h",
            "engine/extension_apk/extension_runtime_jni.cc",
            "engine/extension_apk/BUILD.gn",
        ],
        "notes": [
            "Debuggable APK only. Authenticated Android abstract socket for adb inspection "
            "of real extension targets. No content shell link or production listener.",
        ],
    },
    {
        "id": "android_extension_package_prompts",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/browser/ui/android/extensions/java/res/layout/extensions_menu_footer.xml",
            "chrome/browser/ui/android/extensions/java/res/layout/extension_install_dialog.xml",
            "chrome/browser/ui/android/extensions/java/res/layout/extension_install_dialog_permission_item.xml",
            "chrome/browser/ui/android/extensions/java/src/org/chromium/chrome/browser/ui/extensions/ExtensionInstallDialogBridge.java",
            "extensions/browser/extension_install_prompt_client.h",
            "extensions/browser/crx_installer.cc",
            "extensions/browser/install_prompt_permissions.cc",
            "chrome/browser/extensions/chrome_extension_registrar_delegate.cc",
            "chrome/browser/extensions/api/management/chrome_management_api_delegate.cc",
            "extensions/browser/api/management/management_api.cc",
        ],
        "local": [
            "loader/lsposed/src/main/java/org/cem/loader/ui/IpcExtensionsDataSource.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuCoordinator.java",
            "loader/lsposed/src/main/res/layout/extensions_menu_footer.xml",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionPackageInstaller.java",
            "loader/lsposed/src/main/java/org/cem/loader/ipc/Wire.java",
            "engine/extension_apk/java/src/org/chromorph/extension_runtime/CrxUpload.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/CrxUploadPacer.java",
            "loader/lsposed/src/main/java/org/cem/loader/capability/CapabilityIds.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsTabGraft.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsTabPage.java",
            "loader/lsposed/src/main/res/values/strings.xml",
            "loader/lsposed/src/main/res/values-zh-rCN/strings.xml",
            "loader/lsposed/src/main/res/layout/extension_install_dialog.xml",
            "loader/lsposed/src/main/res/layout/extension_install_dialog_permission_item.xml",
            "engine/extension_apk/extension_runtime_jni.cc",
            "engine/extension_apk/java/src/org/chromorph/extension_runtime/NativeExtensionEngineRuntime.java",
            "engine/extension_apk/java/src/org/chromorph/extension_runtime/ExtensionRuntimeService.java",
            "engine/extension_apk/chromorph_uninstall_confirmation.cc",
            "engine/extension_apk/chromorph_uninstall_confirmation.h",
            "engine/extension_apk/chromorph_management_api_delegate.cc",
            "engine/host/src/org/cem/enginehost/EngineIpcService.java",
            "engine/extension_apk/chromorph_extension_loader.cc",
        ],
        "notes": [
            "Adapt the upstream footer row and Android permission container and item views "
            "to the Chrome-owned Android modal window. Show all warning details. Local "
            "archives have no store metadata, rating, link or enterprise justification.",
            "Use the native CrxInstaller prompt client and PermissionMessageProvider. "
            "Route a one-shot decision to the originating signed Chrome session and "
            "check registry instance identity before updates, removal or re-enable.",
        ],
    },
    {
        "id": "android_extension_font_list",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/browser/extensions/api/font_settings/font_settings_api.h",
            "chrome/browser/extensions/api/font_settings/font_settings_api.cc",
        ],
        "local": [
            "engine/extension_apk/chromorph_extensions_browser_client.cc",
        ],
        "notes": [
            "Extract only the Android branch of FontSettingsGetFontListFunction and its "
            "GetAndroidFontFamilyList helper. Inline the upstream dictionary keys. Register "
            "through the extension dispatcher without linking browser settings or Profile.",
        ],
    },
    {
        "id": "host_tabs_query",
        "derivation": "adapted-copy",
        "upstream": [
            "extensions/buildflags/buildflags.gni",
            "content/public/browser/navigation_throttle.h",
            "content/public/browser/web_contents.h",
            "extensions/browser/view_type_utils.cc",
            "chrome/android/java/src/org/chromium/chrome/browser/tabmodel/ChromeTabCreator.java",
            "chrome/browser/extensions/api/tabs/tabs_api.cc",
            "chrome/browser/extensions/api/tabs/tabs_api.h",
            "chrome/browser/extensions/api/tabs/windows_api.cc",
            "chrome/browser/extensions/api/tabs/windows_api.h",
            "chrome/browser/extensions/api/module/module.cc",
            "chrome/browser/extensions/api/module/module.h",
            "chrome/browser/extensions/api/runtime/chrome_runtime_api_delegate.cc",
            "extensions/browser/api/runtime/runtime_api.cc",
            "extensions/browser/api/runtime/runtime_api_delegate.h",
            "components/language/core/browser/BUILD.gn",
            "components/language/core/browser/language_prefs.cc",
            "components/language/core/browser/language_prefs.h",
            "components/strings/BUILD.gn",
            "components/components_locale_settings.grd",
            "tools/grit/grit/format/data_pack.py",
            "extensions/browser/api/i18n/i18n_api.cc",
            "extensions/common/manifest_handlers/options_page_info.cc",
            "chrome/browser/extensions/api/tabs/windows_util.cc",
            "chrome/browser/extensions/window_controller.cc",
            "extensions/browser/extension_util.cc",
            "chrome/browser/extensions/api/web_navigation/web_navigation_api.cc",
            "content/browser/devtools/protocol/target_handler.cc",
            "third_party/blink/renderer/core/inspector/inspector_page_agent.cc",
            "content/browser/devtools/render_frame_devtools_agent_host.cc",
            "content/browser/renderer_host/render_frame_host_android.cc",
            "third_party/blink/public/devtools_protocol/domains/Target.pdl",
            "third_party/blink/renderer/core/inspector/inspector_injected_script_manager.cc",
            "chrome/renderer/chrome_content_renderer_client.cc",
            "content/renderer/render_frame_impl.cc",
            "content/browser/android/web_contents_observer_proxy.cc",
            "content/browser/renderer_host/navigation_controller_impl.cc",
            "content/public/android/java/src/org/chromium/content_public/browser/LoadCommittedDetails.java",
            "content/browser/renderer_host/render_frame_host_impl.cc",
            "content/public/android/java/src/org/chromium/content/browser/webcontents/WebContentsObserverProxy.java",
            "content/browser/android/navigation_handle_proxy.cc",
            "content/browser/android/page_proxy.cc",
            "content/public/android/java/src/org/chromium/content_public/browser/NavigationHandle.java",
            "content/public/android/java/src/org/chromium/content/browser/framehost/PageImpl.java",
            "third_party/blink/renderer/core/html/html_html_element.cc",
            "third_party/blink/renderer/core/loader/frame_loader.cc",
            "extensions/renderer/extension_frame_helper.cc",
            "extensions/browser/extension_api_frame_id_map.cc",
            "content/public/android/java/src/org/chromium/content/browser/webcontents/WebContentsImpl.java",
            "content/public/android/java/src/org/chromium/content/browser/framehost/RenderFrameHostImpl.java",
            "chrome/browser/extensions/extension_tab_util.cc",
            "chrome/android/java/src/org/chromium/chrome/browser/tabmodel/TabModelJniBridge.java",
            "chrome/android/java/src/org/chromium/chrome/browser/tabmodel/TabCollectionTabModelImpl.java",
            "chrome/android/java/src/org/chromium/chrome/browser/tab/TabImpl.java",
        ],
        "local": [
            "engine/extension_apk/chromorph_tabs_query.cc",
            "engine/extension_apk/chromorph_tabs_query.h",
            "engine/extension_apk/chromorph_extensions_browser_client.cc",
            "engine/extension_apk/chromorph_developer_private.cc",
            "loader/lsposed/src/main/java/org/cem/loader/host/ExtensionsUrl.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsTabPage.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/IpcExtensionsDataSource.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsDataSource.java",
            "loader/lsposed/src/main/java/org/cem/loader/capability/CapabilityIds.java",
            "loader/lsposed/src/main/java/org/cem/loader/ipc/IpcPeer.java",
            "engine/extension_apk/java/src/org/chromorph/extension_runtime/ExtensionRuntimeService.java",
            "engine/extension_apk/extension_runtime_jni.cc",
            "engine/extension_apk/extension_browser_client.cc",
            "engine/extension_apk/extension_browser_client.h",
            "engine/extension_apk/java/src/org/chromorph/extension_runtime/ExtensionPopupController.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/HostTabQuery.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/ExtensionTabPlacement.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/HostFrameQuery.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/ChildHistory.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/PageHistory.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/HostFrameTree.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/HostFrameSessions.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/ContentScriptHost.java",
            "loader/lsposed/src/main/java/org/cem/loader/cdp/CdpClient.java",
            "loader/lsposed/src/main/java/org/cem/loader/engine/EngineBridge.java",
            "loader/lsposed/src/main/java/org/cem/loader/host/HostTabBridge.java",
        ],
        "notes": [
            "On primary Page activation require the same observed PageImpl, WebContents and "
            "RenderFrameHost. Retire the current generation on renderer loss. Rejoin retained "
            "isolated contexts using one-use native tickets and a new authenticated lease. "
            "Register upstream LanguagePrefs on the independent extension profile before "
            "PrefService creation. Repack the upstream component locale settings for the default "
            "and localized runtime resources consumed by i18n.getAcceptLanguages. "
            "Project webNavigation.getFrame from the same verified tree as getAllFrames, "
            "requiring an explicit tab and matching every supplied frame and document ID. "
            "Join only direct iframe targets below a verified page, checking each remote "
            "edge, RFH challenge, document loader and renderer before replying. "
            "Associate the primary document element signal with the committing observer. "
            "This browser notification is asynchronous with respect to the renderer parser. "
            "Use LoadCommittedDetails, the current controller entry and the unchanged "
            "primary RFH to follow a child's joint history commit.",
            "Limit explicit insertion to ChromeTabCreator's immediate successor of "
            "the verified active parent. Check placement before and after creation.",
            "Resolve runtime and management options URLs from OptionsPageInfo, sharing "
            "the authenticated Android host document ticket with tabs.create. "
            "Adapt the module access queries with enabled-instance checks. Use native "
            "AllowFileAccess and IsIncognitoEnabled. Filter get/getAll results only after verifying "
            "the single host window and scrubbing its tab data. "
            "Use generated tabs.get, tabs.create, tabs.query and windows parameters, URLPatternSet "
            "and PermissionsData. Match the ENABLE_EXTENSIONS guard in MatchesTab for the "
            "three TabLifecycleUnitExternal predicates. Allow only the caller's own foreground document in a new "
            "regular tab. Bind a one-use ticket to the authenticated host and TabCreator "
            "result. Restrict navigation and resolve tabs.getCurrent with the bound "
            "WebContents, enabled extension instance and a fresh host tab snapshot. "
            "Replace browser-window enumeration with a fresh authenticated Android "
            "TabModel read. Only one unambiguous regular window is supported. "
            "Require a verified single-process RenderFrameHost tree for webNavigation, "
            "resolve child edges via the authenticated primary document's Page.getFrameTree and use "
            "an opaque document token scoped to the host commit, never a native pointer.",
        ],
    },
    {
        "id": "user_scripts_availability",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/common/scoped_chrome_extensions_client.cc",
            "extensions/common/extensions_client.cc",
            "extensions/common/user_scripts_availability.cc",
            "extensions/common/user_scripts_availability.h",
            "extensions/common/api/_api_features.json",
        ],
        "local": [
            "engine/extension_apk/extension_main_delegate.cc",
            "engine/extension_apk/chromorph_content_renderer_client.cc",
        ],
        "notes": [
            "Install the upstream userScripts delegated availability map before global "
            "ExtensionsClient registration in browser and renderer. Keep the native per-context "
            "extension toggle and default denial. No webstore or product feature provider.",
        ],
    },
    {
        "id": "extension_embedder_user_agent",
        "derivation": "adapted-copy",
        "upstream": [
            "content/public/browser/content_browser_client.cc",
            "chrome/browser/chrome_content_browser_client.cc",
            "components/embedder_support/user_agent_utils.cc",
            "components/embedder_support/user_agent_utils.h",
            "components/embedder_support/BUILD.gn",
        ],
        "local": [
            "engine/extension_apk/extension_browser_client.cc",
            "engine/extension_apk/extension_browser_client.h",
            "engine/extension_apk/BUILD.gn",
        ],
        "notes": [
            "Use the linked Chromium embedder's own UA and metadata methods. "
            "No user agent switch, brand injection or host version import.",
        ],
    },
    {
        "id": "renderer_tabs_messaging",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/renderer/extensions/api/chrome_extensions_renderer_api_provider.cc",
            "chrome/renderer/extensions/api/extension_hooks_delegate.cc",
            "chrome/renderer/extensions/api/extension_hooks_delegate.h",
            "extensions/renderer/extension_frame_helper.cc",
            "chrome/renderer/extensions/api/tabs_hooks_delegate.cc",
            "chrome/renderer/extensions/api/tabs_hooks_delegate.h",
            "extensions/browser/api/messaging/message_service.cc",
        ],
        "local": [
            "engine/extension_apk/chromorph_content_renderer_client.cc",
        ],
        "notes": [
            "Register upstream ExtensionHooksDelegate and TabsHooksDelegate alongside core. "
            "ExtensionFrameHelper filters live V8 views by context, extension and view options. "
            "MessageService owns port validation and disconnects for unavailable receivers.",
        ],
    },
    {
        "id": "extension_settings_sync",
        "derivation": "adapted-copy",
        "upstream": [
            f"chrome/browser/extensions/api/storage/{unit}.{suffix}"
            for unit in ("setting_sync_data", "settings_sync_processor",
                         "settings_sync_util", "sync_storage_backend",
                         "syncable_settings_storage", "sync_value_store_cache")
            for suffix in ("cc", "h")
        ] + ["chrome/browser/extensions/api/chrome_extensions_api_client.cc"],
        "local": [
            "engine/extension_apk/chromorph_sync_value_store_cache.cc",
            "engine/extension_apk/chromorph_extensions_browser_client.cc",
        ],
        "notes": [
            "Compile the five upstream extension settings implementation units directly. "
            "Keep StorageFrontend, SyncStorageBackend, persistence and quota enforcement.",
            "The adapted SyncValueStoreCache omits the browser profile sync startup "
            "request. This independent profile has no account or cloud sync service.",
        ],
    },
    {
        "id": "extension_action_api",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/browser/extensions/api/extension_action/extension_action_api.cc",
            "chrome/browser/extensions/api/extension_action/extension_action_api.h",
            "extensions/browser/extension_action.cc",
            "extensions/browser/extension_action.h",
            "extensions/browser/extension_action_manager.cc",
            "extensions/browser/extension_action_manager.h",
        ],
        "local": [
            "engine/extension_apk/extension_action_api.cc",
            "engine/extension_apk/extension_action_api.h",
        ],
        "notes": [
            "API semantics (argument validation, badge size, colour parsing, "
            "tab-specific state) are the upstream implementations.",
            "Host seams replaced: browser-tab resolution, in-process UI "
            "notification, and openPopup/getUserSettings registration.",
        ],
    },
    {
        "id": "developer_private",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/browser/extensions/api/developer_private/developer_private_api.cc",
            "chrome/browser/extensions/api/developer_private/developer_private_api.h",
            "chrome/browser/extensions/api/developer_private/developer_private_functions.cc",
            "chrome/browser/extensions/api/developer_private/developer_private_functions.h",
            "chrome/browser/extensions/api/developer_private/profile_info_generator.cc",
            "chrome/browser/extensions/api/developer_private/profile_info_generator.h",
        ],
        "local": [
            "engine/extension_apk/chromorph_developer_private.cc",
            "engine/extension_apk/chromorph_developer_private.h",
            "engine/extension_apk/chromorph_developer_prefs.h",
            "engine/extension_apk/chromorph_profile_info.cc",
            "engine/extension_apk/chromorph_profile_info.h",
        ],
        "notes": [
            "Functions used by the upstream chrome://extensions page are "
            "registered against the runtime's real ExtensionRegistry, "
            "ExtensionPrefs and ExtensionRegistrar.",
            "Browser-window, dialog and Profile-bound seams fail closed or are "
            "provided by the host.",
        ],
    },
    {
        "id": "extension_info_generator",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/browser/extensions/api/developer_private/extension_info_generator.cc",
            "chrome/browser/extensions/api/developer_private/extension_info_generator.h",
        ],
        "local": [
            "engine/extension_apk/chromorph_extension_info_generator.cc",
            "engine/extension_apk/chromorph_extension_info_generator.h",
        ],
        "notes": [
            "Generates developer_private::ExtensionInfo from the real "
            "Extension, PermissionSet, ImageLoader and ManagementPolicy.",
            "Views, commands and safety-check state have no browser UI in this "
            "process and are returned as the upstream empty values.",
        ],
    },
    {
        "id": "extensions_ui",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/browser/ui/webui/extensions/extensions_ui.cc",
            "chrome/browser/ui/webui/extensions/extensions_ui.h",
            "chrome/browser/ui/webui/extensions/extensions_ui_prefs.cc",
            "chrome/browser/ui/webui/extensions/extensions_ui_prefs.h",
            "chrome/browser/ui/webui/theme_source.cc",
            "chrome/browser/ui/webui/theme_source.h",
            "chrome/browser/ui/webui/current_channel_logo.cc",
            "chrome/browser/ui/webui/current_channel_logo.h",
        ],
        "local": [
            "engine/extension_apk/chromorph_extensions_ui.cc",
            "engine/extension_apk/chromorph_extensions_ui.h",
            "engine/extension_apk/chromorph_theme_source.cc",
            "engine/extension_apk/chromorph_theme_source.h",
        ],
        "notes": [
            "Registers a real WebUIConfig for chrome://extensions and recreates "
            "the upstream data source. The page itself is the vendored upstream "
            "build product (see extensions_webui_resources).",
            "chrome://theme/colors.css and the channel logo are served from "
            "captured reference responses instead of linking browser products.",
        ],
    },
    {
        "id": "developer_private_event_router",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/browser/extensions/api/developer_private/developer_private_event_router.cc",
            "chrome/browser/extensions/api/developer_private/developer_private_event_router.h",
            "chrome/browser/ui/toolbar/toolbar_actions_model.cc",
            "extensions/browser/extension_prefs.cc",
            "extensions/browser/pref_names.h",
            "chrome/browser/resources/extensions/detail_view.html.ts",
        ],
        "local": [
            "engine/extension_apk/chromorph_developer_private_event_router.cc",
            "engine/extension_apk/chromorph_developer_private_event_router.h",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ToolbarRefresh.java",
        ],
        "notes": [
            "Observes the runtime's ExtensionRegistry, ExtensionPrefs, "
            "PermissionsManager and WarningService and emits upstream "
            "onItemStateChanged / onProfileStateChanged events. Observe the actual pinned "
            "preference and re-read toolbar actions on the active authenticated session.",
        ],
    },
    {
        "id": "extension_action_popup",
        "derivation": "adapted-port",
        "upstream": [
            "extensions/browser/process_map.cc",
            "extensions/browser/extension_host.cc",
            "extensions/browser/view_type_utils.cc",
            "extensions/common/mojom/view_type.mojom",
            "chrome/browser/ui/android/extensions/extension_action_popup_contents.cc",
            "chrome/browser/ui/android/extensions/extension_action_popup_contents.h",
            "chrome/browser/ui/android/extensions/java/src/org/chromium/chrome/browser/ui/extensions/ExtensionActionPopupContents.java",
            "chrome/browser/ui/android/toolbar/java/src/org/chromium/chrome/browser/toolbar/extensions/ExtensionActionPopup.java",
            "chrome/browser/ui/views/extensions/extension_popup.cc",
            "chrome/browser/ui/views/extensions/extension_popup.h",
        ],
        "local": [
            "engine/extension_apk/chromorph_popup.cc",
            "engine/extension_apk/chromorph_popup.h",
            "engine/extension_apk/extension_runtime_jni.cc",
            "engine/extension_apk/java/src/org/chromorph/extension_runtime/ExtensionPopupController.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionPopupWindow.java",
        ],
        "notes": [
            "Validate the primary frame against ExtensionRegistry, ProcessMap, its committed "
            "origin and a live isolated process before recording a loaded action popup. "
            "The runtime hosts a real WebContents for the action popup and "
            "composites its cc::slim tree into a Surface passed to the host; "
            "the upstream popup contents/controller are the working reference. "
            "Set ExtensionHost's popup view type only for the verified action path.",
        ],
    },
    {
        "id": "extensions_menu_toolbar",
        "derivation": "host-adapter",
        "upstream": [
            "chrome/browser/ui/android/extensions/java/src/org/chromium/chrome/browser/ui/extensions/ExtensionsToolbarBridge.java",
            "chrome/browser/ui/android/extensions/java/src/org/chromium/chrome/browser/ui/extensions/ExtensionsMenuBridge.java",
            "chrome/browser/ui/android/toolbar/java/src/org/chromium/chrome/browser/toolbar/extensions/ExtensionsMenuCoordinator.java",
            "chrome/browser/ui/android/toolbar/java/src/org/chromium/chrome/browser/toolbar/extensions/ExtensionActionListMediator.java",
            "chrome/browser/ui/android/toolbar/java/src/org/chromium/chrome/browser/toolbar/extensions/ExtensionActionListCoordinator.java",
            "chrome/browser/ui/views/extensions/extensions_menu_coordinator.cc",
            "chrome/browser/ui/views/extensions/extensions_menu_main_page_view.cc",
            "chrome/browser/ui/views/extensions/extensions_menu_view.cc",
            "chrome/browser/ui/views/extensions/extensions_toolbar_coordinator.cc",
            "chrome/browser/ui/views/extensions/extensions_toolbar_desktop.cc",
        ],
        "local": [
            "loader/lsposed/src/main/java/org/cem/loader/ui/Callback.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ChromeExtensionsEntry.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionActionButtons.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionToolbarInjector.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuBridge.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuContextMenu.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuCoordinator.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuItemProperties.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuItemViewBinder.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuListAdapter.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuMediator.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuProperties.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuTypes.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuViewBinder.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/HostToolbarAnchor.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/MaterialSwitch.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/RadioButtonWithDescription.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/RadioButtonWithDescriptionLayout.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/SitePermissionsPageProperties.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/SitePermissionsPageViewBinder.java",
        ],
        "notes": [
            "The official Chrome APK is the only full browser and is never "
            "rebuilt, so the host injects the action buttons and menu into "
            "Chrome's live view tree. Upstream Android extension UI is the "
            "behavioural reference; no upstream file is linked.",
        ],
    },
    {
        "id": "extensions_webui_resources",
        "derivation": "vendored-build-output",
        "upstream": [
            "chrome/browser/resources/extensions/BUILD.gn",
            "chrome/browser/resources/extensions/extensions.html",
            "chrome/browser/resources/extensions/extensions.ts",
            "chrome/browser/resources/extensions/app.html.ts",
            "chrome/browser/resources/extensions/app.ts",
            "chrome/browser/resources/extensions/app.css",
            "chrome/browser/ui/webui/extensions/extensions_ui.cc",
            "chrome/browser/ui/webui/theme_source.cc",
            "chrome/browser/ui/webui/current_channel_logo.cc",
        ],
        "local": [
            "engine/extension_apk/resources/extensions_ui/extensions.html",
            "engine/extension_apk/resources/extensions_ui/extensions.js",
            "engine/extension_apk/resources/extensions_ui/colors_light.css",
            "engine/extension_apk/resources/extensions_ui/colors_dark.css",
            "engine/extension_apk/resources/extensions_ui/current_channel_logo.png",
            "engine/extension_apk/resources/extensions_ui/extensions_ui_resources.grd",
            "engine/extension_apk/resources/extensions_ui/resource_ids.spec",
            "engine/extension_apk/resources/extensions_ui/PROVENANCE.md",
        ],
        "notes": [
            "extensions.html/js are the real rollup build products extracted "
            "from the pinned Thorium M159 extensions_resources pak.",
            "colors_*.css and current_channel_logo.png are the reference "
            "build's chrome://theme responses; Chromium is not modified.",
            "extensions_ui_resources.grd and resource_ids.spec are the "
            "Chromorph middle-layer packaging, not upstream copies.",
        ],
    },
]

# Patches that add files which do not exist at the pinned upstream commit.
ADDED_BY_PATCH = {
    "chrome/browser/resources/extensions/app.css",
    "chrome/browser/resources/extensions/app.html.ts",
    "chrome/browser/resources/extensions/app.ts",
}


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def git_bytes(args: list[str], cwd: Path) -> bytes:
    proc = subprocess.run(["git", *args], cwd=cwd, capture_output=True,
                          check=False)
    if proc.returncode != 0:
        raise cc.CemError(proc.stderr.decode("utf-8", "replace")[-2000:])
    return proc.stdout


def upstream_blob(commit: str, path: str) -> dict:
    """Return the pinned blob id and content hash, or a patch-added marker."""
    resolved = subprocess.run(
        ["git", "rev-parse", "--verify", "--quiet", f"{commit}:{path}"],
        cwd=SRC, capture_output=True, text=True, check=False)
    if resolved.returncode != 0:
        if path in ADDED_BY_PATCH:
            return {
                "path": path,
                "origin": "added-by-patch",
                "blob": None,
                "sha256": None,
            }
        raise cc.CemError(f"pinned upstream has no file: {path}")
    blob = resolved.stdout.strip()
    data = git_bytes(["cat-file", "blob", blob], SRC)
    return {
        "path": path,
        "origin": "upstream",
        "blob": blob,
        "sha256": sha256_bytes(data),
        "bytes": len(data),
    }


def stack_patch_files() -> dict[str, list[dict]]:
    """Map each patched upstream path to the production-stack patch entries."""
    stack = ap.load_stack(PRODUCTION_STACK)
    mapping: dict[str, list[dict]] = {}
    for entry in stack["patches"]:
        patch_path = Path(entry["patch"])
        if not patch_path.is_absolute():
            patch_path = Path(entry.get("_base", cc.REPO_ROOT)) / patch_path
        text = patch_path.read_text(encoding="utf-8", errors="replace")
        record = {
            "patch": cc.rel(patch_path),
            "sha256": cc.sha256_file(patch_path),
        }
        # The core patches also use traditional unified diffs. Require paired
        # file headers and count a file once when both formats are present.
        paths = set()
        previous = ""
        for line in text.splitlines():
            if line.startswith("diff --git "):
                fields = line.split()
                if len(fields) >= 4 and fields[3].startswith("b/"):
                    paths.add(fields[3][2:])
            elif (line.startswith("+++ b/") and
                  previous.startswith(("--- a/", "--- /dev/null"))):
                paths.add(line[6:].split("\t", 1)[0])
            previous = line
        for path in sorted(paths):
            mapping.setdefault(path, []).append(record)
    return mapping


def local_file(path: str) -> dict:
    target = cc.REPO_ROOT / path
    if not target.is_file():
        raise cc.CemError(f"missing local provenance file: {path}")
    return {
        "path": path,
        "sha256": cc.sha256_file(target),
        "bytes": target.stat().st_size,
    }


def build_manifest() -> dict:
    lock = cc.load_lock()
    chromium = lock["upstreams"]["chromium"]
    thorium = lock["upstreams"]["thorium"]
    commit = chromium["commit"]
    head = cc.git_head(SRC)
    if head != commit:
        raise cc.CemError(
            f"upstream checkout at {head} does not match the lock commit {commit}")
    patch_files = stack_patch_files()

    components = []
    for spec in COMPONENTS:
        upstream = []
        for path in spec["upstream"]:
            entry = upstream_blob(commit, path)
            entry["patches"] = patch_files.get(path, [])
            upstream.append(entry)
        local = [local_file(path) for path in spec["local"]]
        components.append({
            "id": spec["id"],
            "derivation": spec["derivation"],
            "upstream": upstream,
            "local": local,
            "notes": spec["notes"],
        })

    stack = ap.load_stack(PRODUCTION_STACK)
    stack_entries = []
    for entry in stack["patches"]:
        patch_path = Path(entry["patch"])
        if not patch_path.is_absolute():
            patch_path = Path(entry.get("_base", cc.REPO_ROOT)) / patch_path
        stack_entries.append({
            "patch": cc.rel(patch_path),
            "sha256": cc.sha256_file(patch_path),
            "required_for": entry.get("required_for", "production"),
        })

    return {
        "schema_version": 1,
        "generated_by": "tools/sync/gen_provenance.py",
        "policy": {
            "production_stack": PRODUCTION_STACK,
            "forbidden": [
                "hand-copied upstream source without a provenance entry",
                "a build script editing a tracked upstream file",
                "a browser product target in the production GN closure",
            ],
        },
        "pinned": {
            "chromium": {
                "repo": chromium["url"],
                "tag": chromium.get("tag"),
                "commit": commit,
            },
            "thorium": {
                "repo": thorium["url"],
                "commit": thorium["commit"],
                "role": thorium.get("role"),
            },
        },
        "production_stack": stack_entries,
        "components": components,
    }


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true",
                        help="fail if the committed manifest is stale")
    parser.add_argument("--output", type=Path, default=OUTPUT)
    args = parser.parse_args(argv)

    manifest = build_manifest()
    text = json.dumps(manifest, indent=2, sort_keys=True) + "\n"
    if args.check:
        if not args.output.is_file():
            cc.error(f"missing {cc.rel(args.output)}; run gen_provenance.py")
            return 1
        current = args.output.read_text(encoding="utf-8")
        if current != text:
            cc.error(f"{cc.rel(args.output)} is stale; run gen_provenance.py")
            return 1
        cc.ok(f"{cc.rel(args.output)} matches the pinned upstream")
        return 0

    args.output.parent.mkdir(parents=True, exist_ok=True)
    cc.write_text(args.output, text)
    files = sum(len(c["upstream"]) for c in manifest["components"])
    cc.ok(f"wrote {cc.rel(args.output)} ({files} upstream files, "
          f"{len(manifest['components'])} components)")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except cc.CemError as exc:
        cc.error(str(exc))
        raise SystemExit(1)
