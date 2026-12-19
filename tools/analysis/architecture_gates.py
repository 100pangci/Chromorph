#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Permanent architecture gates.

These are the invariants AGENTS.md states. They run in CI so a later change
cannot quietly reintroduce a second browser, an upstream edit from a build
script, a browser product target in the production closure, a debuggable
production APK, an overlay management page, time-window navigation guessing,
an unverified host-discovery candidate, URL-as-identity routing, a downgraded
permission check, or a stale provenance manifest.

    python tools/analysis/architecture_gates.py
    python tools/analysis/architecture_gates.py --strict  # missing input = fail
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402
from tools.sync import apply_patches as ap  # noqa: E402

SRC = cc.UPSTREAM_DIR / "chromium" / "src"
OUT = cc.BUILDS_DIR / "engine/extension-apk-arm64"
FORBIDDEN_CLOSURE_PREFIXES = (
    "//chrome/android",
    "//chrome/browser",
    "//chrome/test",
    "//content/shell",
    "//headless",
    "//chrome:chrome_public_apk",
)
PATCH_APPLY_MARKERS = (
    "_run_git_apply",
    "_run_gnu_patch",
    '"git", "apply"',
    '"git",\n        "apply"',
    "apply_one(",
)
LOADER_JAVA = cc.REPO_ROOT / "loader/lsposed/src/main/java/org/cem/loader"
ENGINE_APK = cc.REPO_ROOT / "engine/extension_apk"

# Navigation guessing through elapsed-time windows, and URL-as-identity
# shortcuts that Phase 8.1 replaced with navigation-entry identity.
TIMING_WINDOW_MARKERS = (
    "RELOAD_DEFER_MS",
    "deferredReload",
    "DEFER_RELOAD",
    "pendingMirrorUrl",
    "NAVIGATION_WINDOW_MS",
    "MIRROR_WINDOW_MS",
)
URL_IDENTITY_MARKERS = (
    "findEntryByUrl",
    "matchByUrl",
    "lastNavigatedUrl",
    "recentUrlEntry",
)
FIRST_CANDIDATE = re.compile(
    r"(?:candidates|matches|invoked|found|slots)\s*\.\s*"
    r"(?:get\(\s*0\s*\)|iterator\(\)\s*\.\s*next\(\)|"
    r"values\(\)\s*\.\s*iterator\(\)\s*\.\s*next\(\))"
)
AMBIGUITY_MARKERS = ("size() == 1", "size() != 1", "ambiguous", "Ambiguous")
PERMISSION_DOWNGRADE_MARKERS = (
    "syntheticGrant",
    "grantAllPermissions",
    "skipPermissionCheck",
    "fakePermission",
)

# IME/selection/accessibility must stay on the real Chromium pipeline. A
# hidden editor, WebView replica or screenshot-based AX tree would silently
# replace the extension runtime's own content objects.
SIMULATED_INTERACTION_MARKERS = (
    "android.webkit.WebView",
    "new WebView(",
    "new EditText(",
    "extends EditText",
    "hiddenEditText",
)
JS_TEXT_INJECTION_MARKERS = (
    "evaluateJavascript",
    "javascript:",
    "insertTextAtCursor",
)


class Gates:
    def __init__(self, strict: bool) -> None:
        self.strict = strict
        self.failures: list[str] = []
        self.skips: list[str] = []
        self.results: list[dict] = []

    def check(self, name: str, problems: list[str], detail: str = "") -> None:
        self.results.append({
            "gate": name,
            "ok": not problems,
            "detail": detail if not problems else "; ".join(problems[:8]),
        })
        if problems:
            self.failures.append(name)
            cc.error(f"{name}: " + "; ".join(problems[:8]))
        else:
            cc.ok(f"{name}" + (f": {detail}" if detail else ""))

    def skip(self, name: str, reason: str) -> None:
        self.results.append({"gate": name, "ok": False, "skipped": True,
                             "detail": reason})
        if self.strict:
            self.failures.append(name)
            cc.error(f"{name}: missing input (--strict): {reason}")
        else:
            self.skips.append(name)
            cc.warn(f"{name}: SKIP — {reason}")


def build_scripts_do_not_apply_patches(g: Gates) -> None:
    problems = []
    for path in sorted((cc.REPO_ROOT / "tools/build").glob("*.py")):
        text = path.read_text(encoding="utf-8", errors="replace")
        for marker in PATCH_APPLY_MARKERS:
            if marker in text:
                problems.append(f"{cc.rel(path)} contains {marker!r}")
    g.check("no build script applies patches", problems)


def declared_stack_targets() -> set[str]:
    targets: set[str] = set()
    for manifest in sorted(cc.PATCHES_DIR.rglob("*.stack.json")):
        name = manifest.name.removesuffix(".stack.json")
        try:
            stack = ap.load_stack(name)
        except cc.CemError:
            continue
        for entry in stack["patches"]:
            patch = Path(entry["patch"])
            if not patch.is_absolute():
                patch = Path(entry.get("_base", cc.REPO_ROOT)) / patch
            if patch.is_file():
                targets.update(ap.patch_target_files(patch))
    return targets


def upstream_modifications_are_declared(g: Gates) -> None:
    if not (SRC / ".git").exists():
        g.skip("upstream modifications are declared", "no Chromium checkout")
        return
    proc = subprocess.run(["git", "-C", str(SRC), "status", "--porcelain"],
                          capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        g.check("upstream modifications are declared",
                [f"git status failed: {proc.stderr.strip()[:300]}"])
        return
    modified: set[str] = set()
    for line in proc.stdout.splitlines():
        if len(line) < 4:
            continue
        status, path = line[:2], line[3:]
        if path.startswith('"') and path.endswith('"'):
            path = path[1:-1]
        if status == "??":
            continue
        if "D" in status or "M" in status or "R" in status:
            modified.add(path)
    declared = declared_stack_targets()
    undeclared = sorted(modified - declared)
    g.check("upstream modifications are declared", undeclared,
            f"{len(modified)} modified tracked files, all covered by stack "
            f"manifests")


def production_stack_is_minimal(g: Gates) -> None:
    stack = ap.load_stack("chromorph-production")
    problems = []
    declared = {entry["patch"] for entry in stack["patches"]}
    for name in ("0006-preserve-script-persistence-on-update.patch",
                 "0007-commit-persistent-script-patterns.patch",
                 "0008-authenticated-user-script-ports.patch",
                 "0009-authenticated-child-frame-ports.patch",
                 "0010-external-scripting-executor.patch",
                 "0011-size-optimize-extension-objects.patch"):
        if "patches/chromorph/core/" + name not in declared:
            problems.append(f"missing production script patch {name}")
    for entry in stack["patches"]:
        patch = entry["patch"]
        if "/legacy/" in patch:
            problems.append(f"legacy patch in production: {patch}")
        if entry.get("required_for", "production") != "production":
            problems.append(f"{patch}: required_for={entry.get('required_for')}")
        if not entry.get("source"):
            problems.append(f"{patch}: no source")
    g.check("production stack excludes legacy and test entries", problems,
            f"{len(stack['patches'])} patches")


def production_safety_defaults(g: Gates) -> None:
    problems = []
    build = (ENGINE_APK / "BUILD.gn").read_text(encoding="utf-8")
    apk = build.split('android_apk("chromorph_extension_runtime_apk") {')[-1].split("\n}")[0]
    for setting in ("proguard_enabled = true", "proguard_enable_obfuscation = false"):
        if setting not in (line.strip() for line in apk.splitlines()):
            problems.append("missing production APK setting " + setting)
    args = (cc.REPO_ROOT / "engine/configs/cem_extension_runtime.args.gn").read_text(
        encoding="utf-8")
    if not re.search(r"^debuggable_apks\s*=\s*false$", args, re.MULTILINE):
        problems.append("cem_extension_runtime.args.gn does not pin "
                        "debuggable_apks=false")
    size_patch = (cc.REPO_ROOT / "patches/chromorph/core/0011-size-optimize-extension-objects.patch").read_text(encoding="utf-8")
    if ('cflags_cc = [ "-Oz" ]' not in build or
            not re.search(r"^chromorph_extension_size\s*=\s*true$", args, re.MULTILINE) or
            "chromorph_extension_size = false" not in size_patch or
            'cflags_cc = [ "-Oz" ]' not in size_patch or
            size_patch.count('"//extensions:chromorph_extension_size"') != 4):
        problems.append("standalone extension size optimization missing")
    manifest = (cc.REPO_ROOT
                / "engine/extension_apk/java/AndroidManifest.xml.jinja2").read_text(
                    encoding="utf-8")
    # The attribute is allowed only inside the jinja guard the build script
    # fills for acceptance builds. Strip guarded blocks, then any remaining
    # literal is an unconditional production debuggable flag.
    unconditional = re.sub(
        r'\{%\s*if debuggable == "true"\s*%\}.*?\{%\s*endif\s*%\}',
        "", manifest, flags=re.DOTALL)
    if 'android:debuggable="true"' in unconditional:
        problems.append("AndroidManifest template hardcodes debuggable=true")
    builder = (cc.REPO_ROOT / "tools/build/build_extension_apk.py").read_text(
        encoding="utf-8")
    if "test_build = args.acceptance or args.debuggable" not in builder:
        problems.append("extension APK is not production by default")
    loader = (cc.REPO_ROOT / "tools/build/build_module.py").read_text(
        encoding="utf-8")
    if "AcceptanceHarness.java" not in loader or "assets/acceptance" not in loader:
        problems.append("loader does not strip acceptance entries in release")
    if "verify_apk(" not in loader:
        problems.append("loader has no release APK static gate")
    runtime = ENGINE_APK / "java/src/org/chromorph/extension_runtime"
    for path, check in (
        (runtime / "NativeExtensionEngineRuntime.java", "token, !session.isEmpty(),"),
        (runtime / "CrxUpload.java", "Wire.fitsCrxStaging(length, root.getUsableSpace(), menu)"),
        (LOADER_JAVA / "ui/ExtensionPackageInstaller.java", "Wire.fitsCrxStaging("),
        (LOADER_JAVA / "ipc/Wire.java", "available >= 3L * CRX_MENU_LIMIT"),
    ):
        if check not in path.read_text(encoding="utf-8"):
            problems.append(f"missing bounded CRX staging check in {path.name}")
    g.check("production safety defaults", problems)


def toolbar_uses_profile_pins(g: Gates) -> None:
    problems = []
    for path, required in (
        (ENGINE_APK / "chromorph_developer_private_event_router.cc",
         ("extensions::pref_names::kPinnedExtensions", "EventType::kPinnedActionsChanged",
          "ExtensionRuntimeServiceJni::onToolbarChanged", "CommitPendingWrite()")),
        (ENGINE_APK / "java/src/org/chromorph/extension_runtime/ExtensionRuntimeService.java",
         ('owner.authenticatedPeer("com.android.chrome")', 'peer.publishEvent(CapabilityIds.EVENT_TOOLBAR_CHANGED,')),
        (LOADER_JAVA / "ui/IpcExtensionsDataSource.java",
         ("peer.subscribe(CapabilityIds.EVENT_TOOLBAR_CHANGED", "peer == HostAttachment.peer()",
          "generation == peer.generation()", "!entry.pinned", "a.pinnedIndex, b.pinnedIndex")),
        (LOADER_JAVA / "ui/ExtensionActionButtons.java",
         ("pending.finish()", "if (!currentRead)", "inlineCapacity(actions.size())")),
    ):
        source = path.read_text(encoding="utf-8")
        for token in required:
            if token not in source:
                problems.append(f"{path.name} missing {token}")
    g.check("toolbar invalidation follows the pinned profile list", problems)


def production_closure_has_no_browser(g: Gates) -> None:
    gn = SRC / "buildtools/linux64/gn"
    if not gn.is_file() or not (OUT / "build.ninja").is_file():
        g.skip("production GN closure has no browser product target",
               "no generated extension-runtime build")
        return
    cmd = [
        str(gn), "desc", f"--root={SRC}",
        "--root-target=//engine/extension_apk:chromorph_extension_runtime_apk",
        str(OUT),
        "//engine/extension_apk:chromorph_extension_runtime_apk",
        "deps", "--all",
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        g.check("production GN closure has no browser product target",
                [f"gn desc failed: {proc.stderr.strip()[:300]}"])
        return
    labels = [line.strip() for line in proc.stdout.splitlines()
              if line.strip().startswith("//")]
    forbidden = sorted(label for label in labels
                       if label.startswith(FORBIDDEN_CLOSURE_PREFIXES))
    g.check("production GN closure has no browser product target", forbidden,
            f"{len(labels)} targets, 0 browser product targets")


def _loader_java_files():
    return sorted(LOADER_JAVA.rglob("*.java"))


def management_page_stays_native(g: Gates) -> None:
    """The management page is a host NativePage, never an overlay/Activity."""
    problems = []
    for path in _loader_java_files():
        text = path.read_text(encoding="utf-8", errors="replace")
        if "TYPE_APPLICATION_OVERLAY" in text or \
                "ACTION_MANAGE_OVERLAY_PERMISSION" in text:
            problems.append(f"{cc.rel(path)} requests a system overlay window")
        if "ExtensionsPageOverlay" in text:
            problems.append(f"{cc.rel(path)} introduces an overlay management page")
    graft = LOADER_JAVA / "ui/ExtensionsTabGraft.java"
    if not graft.is_file() or "NativePage" not in graft.read_text(
            encoding="utf-8", errors="replace"):
        problems.append("ExtensionsTabGraft no longer routes chrome://extensions "
                        "through the host NativePage seam")
    g.check("management page stays a host NativePage", problems)


def no_timing_window_navigation(g: Gates) -> None:
    """Navigation routing never falls back to elapsed-time guesses."""
    problems = []
    for path in _loader_java_files():
        text = path.read_text(encoding="utf-8", errors="replace")
        for marker in TIMING_WINDOW_MARKERS:
            if marker in text:
                problems.append(f"{cc.rel(path)} contains {marker!r}")
    g.check("no fixed time-window navigation guessing", problems)


def discovery_never_uses_unverified_candidate(g: Gates) -> None:
    """Selecting a first candidate requires a proven-unique/ambiguity rule."""
    problems = []
    for path in _loader_java_files():
        if path.name.endswith("Probe.java") or path.name.startswith("HostDex"):
            # Diagnostic probes do not install host hooks or resolve APIs.
            continue
        text = path.read_text(encoding="utf-8", errors="replace")
        if FIRST_CANDIDATE.search(text) and not any(
                marker in text for marker in AMBIGUITY_MARKERS):
            problems.append(f"{cc.rel(path)} picks a first candidate without an "
                            "ambiguity check")
    factory = (LOADER_JAVA / "host/HostIdentityFactory.java").read_text(encoding="utf-8")
    for required in ("signing.getApkContentsSigners()", "signers.length != 1",
                     "!manifest.matches(fingerprint.packageName", "observed.put(file.getName(), digest)",
                     "new HostInterfaceResolver(context).hostBuildId()"):
        if required not in factory:
            problems.append("host update identity missing " + required)
    if "getSigningCertificateHistory()" in factory:
        problems.append("a historical signer cannot identify the installed APK")
    attachment = (LOADER_JAVA / "engine/HostAttachment.java").read_text(encoding="utf-8")
    for required in ("identity.complete() ? manifest : null", "app, verified, capabilityId",
                     'new JniZeroProvider("jni-zero", verified',
                     "sBridge.peer() != failedPeer", "HostFingerprint.from(app, fingerprint.packageName)",
                     "HostIdentityFactory.from(app, fresh, sManifest)", "!identity.matches(observed)",
                     "session.owns(peer.sessionId(), peer.generation(), identity)"):
        if required not in attachment:
            problems.append("missing attachment or reconnect check: " + required)
    resolver = (LOADER_JAVA / "host/HostInterfaceResolver.java").read_text(encoding="utf-8")
    for method in ("readDexes", "muxSwitch", "buildId"):
        if f"HostArtifactScan.{method}(" not in resolver:
            problems.append("host discovery bypasses complete installed-set scan: " + method)
    probe = (LOADER_JAVA / "nativebridge/HostNativeProbe.java").read_text(encoding="utf-8")
    if ("return HostAttachment.manifest();" not in probe or "sIncognitoSwitch" in probe
            or "HostProbeValues.nativePointer(" not in probe or "new HostInterfaceResolver(" in probe):
        problems.append("native probes must share the attachment's verified manifest and accessor")
    values = (LOADER_JAVA / "nativebridge/HostProbeValues.java").read_text(encoding="utf-8")
    if 'getDeclaredMethod("getNativePointer")' not in values or 'getDeclaredFields(' in values:
        problems.append("WebContents native handle requires the typed host accessor")
    g.check("host discovery never uses an unverified candidate", problems)


def identity_is_not_url(g: Gates) -> None:
    """Navigation/document identity travels as entry ids and generations."""
    problems = []
    for marker in URL_IDENTITY_MARKERS:
        for path in _loader_java_files():
            if marker in path.read_text(encoding="utf-8", errors="replace"):
                problems.append(f"{cc.rel(path)} contains URL-identity shortcut "
                                f"{marker!r}")
    required = {
        "ui/ExtensionsTabPage.java": ("runtimeEntryId",),
        "ui/IpcExtensionsDataSource.java": ('"entry_id"',),
        "host/HostPageBridge.java": ("sameDocumentAs",),
    }
    for rel, markers in required.items():
        path = LOADER_JAVA / rel
        text = path.read_text(encoding="utf-8", errors="replace") if path.is_file() else ""
        for marker in markers:
            if marker not in text:
                problems.append(f"{rel} lost the identity marker {marker!r}")
    g.check("navigation and document identity are not URLs", problems)


def permissions_stay_fail_closed(g: Gates) -> None:
    """No fabricated grant and no permission check that silently degrades."""
    problems = []
    for marker in PERMISSION_DOWNGRADE_MARKERS:
        for path in _loader_java_files():
            if marker in path.read_text(encoding="utf-8", errors="replace"):
                problems.append(f"{cc.rel(path)} contains {marker!r}")
    runtime = ENGINE_APK / "extension_runtime_jni.cc"
    runtime_text = runtime.read_text(encoding="utf-8", errors="replace") \
        if runtime.is_file() else ""
    if "active_permissions()" not in runtime_text:
        problems.append("runtime no longer reports PermissionsData active permissions")
    register = runtime_text.find("language::LanguagePrefs::RegisterProfilePrefs(registry.get())")
    if not 0 <= register < runtime_text.find("pref_service_factory.Create(registry)"):
        problems.append("i18n requires upstream LanguagePrefs before creating PrefService")
    gn = (ENGINE_APK / "BUILD.gn").read_text(encoding="utf-8")
    for locale in ("en-US", "${locale}"):
        if f"components/strings/components_locale_settings_{locale}.pak" not in gn:
            problems.append(f"missing component locale settings for {locale}")
    menu = LOADER_JAVA / "ui/ExtensionsMenuBridge.java"
    menu_text = menu.read_text(encoding="utf-8", errors="replace") \
        if menu.is_file() else ""
    if "allow-request is unavailable" not in menu_text:
        problems.append("menu allow-request no longer fails closed")
    g.check("permission decisions stay fail-closed", problems)


def network_target_scope(g: Gates) -> None:
    host = (LOADER_JAVA / "host/ContentScriptHost.java").read_text(encoding="utf-8")
    ledger = (LOADER_JAVA / "host/DocumentRequests.java").read_text(encoding="utf-8")
    lease = (ENGINE_APK / "chromorph_content_world.cc").read_text(encoding="utf-8")
    executor = (LOADER_JAVA / "dnr/DnrFetchExecutor.java").read_text(encoding="utf-8")
    binding = (LOADER_JAVA / "dnr/DnrTargetSessions.java").read_text(encoding="utf-8")
    native = (ENGINE_APK / "extension_runtime_jni.cc").read_text(encoding="utf-8")
    problems = []
    for source, required in (
        (executor, ('URL_PATTERN = "http://127.0.0.1:*/*"', 'get("defaultBrowserContextId")',
                    'pattern.put("urlPattern", URL_PATTERN)', 'peer != sPeer',
                    'TARGET_SESSIONS.find(sessionId) != lease', 'TARGET_SESSIONS.bind(')),
        (binding, ('!regular.equals(info.get("browserContextId"))', 'targets.remove(lease.target, lease)',
                   '!"page".equals(info.get("type"))', 'sessions.containsKey(session)')),
        (host, ('regular.equals(info.get("browserContextId"))', 'networkKey != null && secureRegularTarget',
                '"Secure".equals(frame.get("secureContextType"))',
                'active == requests && verified && live() && document == commit',
                '"resourceType", "Fetch"', '"handleAuthRequests", false',
                'document.documentId.equalsIgnoreCase', '"Network.requestWillBeSent"',
                'match.await(remaining)', '"type", match.resourceType()', 'cancel && match.valid()',
                'new ArrayBlockingQueue<>(16)',
                'client.resumeRequest(session, id)')),
        (ledger, ('!frame.equals(event.get("frameId"))', '!loader.equals(event.get("loaderId"))',
                  '!"Fetch".equals(event.get("type")) && !"XHR".equals(event.get("type"))',
                  'match.type = (String) event.get("type")', 'event.containsKey("redirectResponse")',
                  'entry(paused.get("networkId"))', 'paused.containsKey("redirectedRequestId")',
                  'match.paused = resource(paused.get("request"))', 'expected.equals(paused)',
                  'match.observed.getCount() == 0', 'match.paused != null', 'pending.size() < 128',
                  '!origin.equals(field.getValue())')),
        ((ENGINE_APK / "network_renderer.h").read_text(encoding="utf-8"),
         ('active.owner == owner', 'active.peer == peer', 'active.process == process')),
        (lease, ('it->second.peer != peer', 'it->second.frame.document_id !=',
                 'type != "Fetch" && type != "XHR"', 'params.web_request_type = extensions::WebRequestResourceType::XHR',
                 'now - document.seen >= kLease', 'sequence <= document.last_sequence',
                 'request.FindInt("processId") != document.process',
                 'NetworkRenderer(documents, context, peer, process,',
                 'content::ChildProcessHost::GenerateChildProcessUniqueId', 'auto child = document.child',
                 'document.origin.Serialize() != String(request, "origin")',
                 'content::RenderProcessHost::FromID(child)', 'WebRequestPermissions::HideRequest(',
                 'service->ruleset_manager()->EvaluateBeforeRequest(',
                 'actions.size() == 1 && actions.front().IsBlockOrCollapse()',
                 'enabled_extensions().GetByID(actions.front().extension_id)',
                 'winner && dnr::HasAnyDNRPermission(*winner)')),
        (native.partition("dnr.evaluate request needs id and url")[2].partition(
            "CompositeMatcher* matcher")[0], ("registry->enabled_extensions().GetByID(*id)",)),
    ):
        for check in required:
            if check not in source:
                problems.append("missing DNR scope check " + check)
    if any(x in host for x in ('"Network.setExtraHTTPHeaders"', '"Security.setIgnoreCertificateErrors"',
                               '"Fetch.fulfillRequest"', '"Fetch.continueWithAuth"')):
        problems.append("unexpected secure document request override")
    g.check("DNR requires a verified regular target, request identity and native policy", problems)


def host_access_queries(g: Gates) -> None:
    native = (ENGINE_APK / "chromorph_tabs_query.cc").read_text(encoding="utf-8")
    problems = []
    for filename, required in (
        ("HostTabQuery.java", ("grant.placement.acceptsParent(", "grant.placement.acceptsResult(",
                               'Boolean.TRUE.equals(params.get("frameProcesses"))',
                               "at.invoke(selected, position) != created",
                               "position != (int) index.invoke(selected)")),
        ("HostFrameQuery.java", ("api.frameMain.invoke(frame) != top",
                                 "api.lookup.invoke(contents, api.globalId.invoke(frame)) != frame",
                                 "markFrame(entry.getKey(), tree.key, value)",
                                 "root != now.root", "now.members.get(frame.getKey())")),
        ("HostFrameSessions.java", ('"waitForDebuggerOnStart", false', '"autoAttach", false',
                                    '!"iframe".equals(info.get("type"))',
                                    '!regular.equals(info.get("browserContextId"))',
                                    '!owner.target.equals(info.get("parentId"))',
                                    'field(info, "parentFrameId")', 'pending.remove(',
                                    '!pending.isEmpty()', '!part.tree.equals(tree(part))',
                                    '"allowUnsafeEvalBlockedByCSP", false')),
        ("HostFrameTree.java", ("!parentTarget.equals(owners.get(parentFrame))",
                                "processes.size() != count", "processes.put(id, process) != null",
                                "local != processes.get(id).equals(processes.get(parent))")),
        ("ExtensionTabPlacement.java", ("position < 1 || opener < 0", "opener == active",
                                        "position == (long) current + 1",
                                        "inserted == position && parentAfter == position - 1")),
    ):
        source = (LOADER_JAVA / "host" / filename).read_text(encoding="utf-8")
        for check in required:
            if check not in source:
                problems.append(f"{filename} missing host validation {check}")
    manager = (ENGINE_APK / "chromorph_developer_private.cc").read_text(encoding="utf-8")
    for required in ("render_frame_host() != contents->GetPrimaryMainFrame()",
                     'GetLastCommittedURL().host() != "extensions"',
                     "enabled_extensions().GetByID(params->extension_id)"):
        if required not in manager:
            problems.append("missing options caller check " + required)
    for required in ("OptionsPageInfo::GetOptionsPage(extension)",
                     "frame_filter_ && item.frame_id != *frame_filter_",
                     "document_filter_ && item.document_id != *document_filter_",
                     'row->FindInt("id") != frame_tab_',
                     "registry->enabled_extensions().GetByID(extension()->id()) != extension()",
                     "parents.contains(id) || !parents.contains(parent)",
                     '!child_process || *child_process <= 0', 'sub.process_id = *child_process',
                     "!seen.insert(doc.ToString()).second",
                     'position >= 0 && row->FindInt("index") != position',
                     'window >= 0 && row->FindInt("windowId") != window',
                     "!IsExtensionPage(*owner, url)", "context->IsOffTheRecord()",
                     "util::AllowFileAccess(extension_id(), browser_context())",
                     "util::IsIncognitoEnabled(extension_id(), browser_context())",
                     "registry->enabled_extensions().GetByID(extension_id()) == extension()",
                     "QueryWindow<windows::GetAll::Params>()",
                     "QueryWindow<windows::Get::Params>()",
                     'window_id_ != *reply->FindInt("windowId")',
                     'row->FindBool("incognito").value_or(true)',
                     "permissions->HasHostPermission(url)"):
        if required not in native:
            problems.append("missing native access check " + required)
    g.check("window and extension access queries require upstream policy", problems)


def extension_views(g: Gates) -> None:
    """View enumeration must stay synchronous inside Chromium's renderer."""
    problems = []
    renderer = (ENGINE_APK / "chromorph_content_renderer_client.cc").read_text(encoding="utf-8")
    build = (ENGINE_APK / "BUILD.gn").read_text(encoding="utf-8")
    for api, delegate in (("extension", "Extension"), ("tabs", "Tabs")):
        if f'"//chrome/renderer/extensions/api/{api}_hooks_delegate.cc"' not in build:
            problems.append(f"missing upstream {api} renderer source")
        binding = (rf'RegisterHooksDelegate\(\s*"{api}",\s*'
                   rf'std::make_unique<extensions::{delegate}HooksDelegate>\('
                   r'\s*system->messaging_service\(\)\)\)')
        if len(re.findall(binding, renderer)) != 1:
            problems.append(f"missing or ambiguous renderer hook for {api}")
    jni = (ENGINE_APK / "extension_runtime_jni.cc").read_text(encoding="utf-8")
    action = jni.partition("JNI_ExtensionRuntimeService_NativePopupCreatePage(")[0]
    if not (0 <= action.rfind("popup_url.host() != extension->id()")
            < action.rfind("extensions::SetViewType(popup->web_contents()")
            < action.rfind("extensions::mojom::ViewType::kExtensionPopup")
            < action.rfind("state->popups.emplace(")) or jni.count("kExtensionPopup") != 1:
        problems.append("popup type must be bound only to a validated action")
    if "extensions::mojom::ViewType::kTabContents" not in (
            ENGINE_APK / "chromorph_tabs_query.cc").read_text(encoding="utf-8"):
        problems.append("missing extension tab type")
    popup = (ENGINE_APK / "chromorph_popup.cc").read_text(encoding="utf-8")
    for required in ("render_frame_host != web_contents_->GetPrimaryMainFrame()",
                     "!processes->Contains(extension_id_, process->GetID())",
                     "process->GetBrowserContext() != context_",
                     "render_frame_host->GetLastCommittedOrigin() != extension->origin()",
                     "!extension->origin().IsSameOriginWith(validated_url)"):
        if required not in popup:
            problems.append("missing popup principal check " + required)
    g.check("extension views use native renderer hooks and typed WebContents", problems)


def extension_user_agent(g: Gates) -> None:
    client = (ENGINE_APK / "extension_browser_client.cc").read_text(encoding="utf-8")
    problems = []
    for method in ("GetUserAgent", "GetUserAgentMetadata"):
        passthrough = (rf"ExtensionBrowserClient::{method}\(\)\s*\{{\s*"
                       rf"return embedder_support::{method}\(\);\s*\}}")
        if not re.search(passthrough, client):
            problems.append("expected native Chromium " + method)
    for source in ENGINE_APK.glob("*.cc"):
        if re.search(r'AppendSwitch\w*\(\s*(?:"user-agent"|[\w:]*kUserAgent\b)',
                     source.read_text(encoding="utf-8")):
            problems.append(f"unexpected user agent override in {source.name}")
    g.check("extension renderer identity comes from the linked Chromium embedder", problems)


def script_worlds_stay_scoped(g: Gates) -> None:
    """A deferred or main-world file cannot authorize a transport."""
    native = (ENGINE_APK / "chromorph_content_world.cc").read_text(encoding="utf-8")
    host = (LOADER_JAVA / "host/ContentScriptHost.java").read_text(encoding="utf-8")
    problems = []
    for name in ("extension_main_delegate.cc", "chromorph_content_renderer_client.cc"):
        source = (ENGINE_APK / name).read_text(encoding="utf-8")
        policy = source.find("extensions::user_scripts_availability::CreateAvailabilityCheckMap()")
        if not 0 <= policy < source.find("extensions::ExtensionsClient::Set("):
            problems.append(name + " must initialize native user script policy before feature lookup")
    # A user registration cannot follow either ordinary source path.
    if native.count("Source::kDynamicUserScript") != 2:
        problems.append("unexpected native user-script source path")
    for forbidden in ("CanRunContentScriptOnPage(", "CanAccessPage("):
        if forbidden in native:
            problems.append(f"{forbidden} also permits withheld access")
    for required in ("GetContentScriptAccess(url, -1, nullptr) == Access::kAllowed",
                     "GetPageAccess(url, -1, nullptr) == Access::kAllowed",
                     "endpoint.type != extensions::MessagingEndpoint::Type::kExtension",
                     "endpoint.extension_id != target || target != world_->extension->id()",
                     "*origin != world_->extension->origin()",
                     "!origin->IsSameOriginWith(source_url)",
                     "persistent && !match->tab_ports",
                     "ScriptFrameTree::Matches(world->source.frame.frame_id,",
                     "world->source.frame.document_id.ToString(), frame,",
                     "document.empty() ? std::string() : target.ToString()",
                     "script->MatchesDocument(url, child)",
                     "world.source.frame.frame_id > 0) !=",
                     "it->second.key != String(request, \"scope\")",
                     "CurrentChild(context, peer, source.frame)",
                     "node.origin != url::Origin::Create(child_url).Serialize()",
                     "scope.tree.Retains(frame.frame_id, old.nodes().at(frame.frame_id))",
                     "world->source.frame.tab_id == tab && world->Live(context)",
                     "world.schedule.Claim(", "world->CanMessage() && world->bound",
                     "if (!world.CanMessage() ||", "return target == ExecutionWorld::kIsolated ||",
                     "target == ExecutionWorld::kUserScript && user_policy &&",
                     "user_policy->messaging", "user ? Source::kDynamicUserScript",
                     "script->execution_world() != target", "script->world_id()",
                     "(!user || CurrentUserPolicy(context, extension))",
                     "CurrentUserPolicy(context, *extension) == user_policy",
                     "APIPermissionID::kUserScripts", "!manager->AreUserScriptsAllowed(extension)",
                     "GetUserScriptWorldInfo(extension.id(), std::nullopt)",
                     "network::ParseContentSecurityPolicies(", "translated && list->allow_self",
                     "MessagingEndpoint::ForUserScript(ext)", "(user && !user_worlds)",
                     "extensions::SetExternalScriptingExecutor(&ExecuteInHost)",
                     "world->extension.get() != &extension", "!world->confirmed",
                     "item.ticket == *ticket && item.peer == peer", "item.tab == tab_id",
                     "item.document == doc && item.origin.IsSameOriginWith(url)",
                     "item.files == selected", "saved.erase(found)", "SavedWorlds().clear()",
                     "APIPermissionID::kScripting", "!CanInject(extension, world->url)",
                     "if (!CanInject(*world.extension, world.url))",
                     'String(request, "id") != task.nonce', "!task.sent",
                     "task.deadline <= base::TimeTicks::Now()", "world.injections.pop_front()",
                     "css.css_origin != extensions::mojom::CSSOrigin::kAuthor",
                     "js.user_gesture != blink::mojom::UserActivationOption::kDoNotActivate"):
        if required not in native:
            problems.append("missing native script boundary " + required)
    for required in ('"uniqueContextId", uid', '"allowUnsafeEvalBlockedByCSP", false',
                     '"grantUniveralAccess", false', 'first == 0 && !world.plan.main',
                     'world.context.equals(mainContext)', '"Page.lifecycleEvent"',
                     'if (!policySupported) throw', 'params.put("contentSecurityPolicy", world.plan.csp)',
                     'first == 0 && !world.plan.main && world.plan.messaging',
                     'if (!world.plan.messaging || !world.bound)',
                     'if (!world.plan.messaging || world.plan.main || world.context == null',
                     'if ("isolated".equals(task.kind)) bind(world)',
                     'if (!world.plan.programmatic || world.pending != null)',
                     '!mainLoader.equals(frame.get("loaderId"))',
                     '!mainContext.equals(defaultContext(securityOrigin))',
                     'checkDocument(world.requestDocument)', '"awaitPromise", last',
                     'if (!createdSheets.contains(sheet))', '"force", true',
                     '"inspector".equals(header.get("origin"))', '!added.contains(id)',
                     'mainFrame.equals(header.get("frameId"))',
                     'saved.generation != generation', 'saved.context.equals(c.get("uniqueId"))',
                     'commit.state.saved.remove(world.id)', 'world.plan.restored != (target == null && commit.restored)',
                     'params.force - BINDINGS: bool value expected'):
        if required not in host:
            problems.append("missing host script boundary " + required)
    bridge = (LOADER_JAVA / "host/HostTabBridge.java").read_text(encoding="utf-8")
    for required in ('"primaryMainDocumentElementAvailable", 0', 'commitOf(tab) != document',
                     '"primaryMainFrameRenderProcessGone", 1', 'document.terminated = true',
                     'state.history.activate(info.sawStart && info.activation',
                     'state.history.remember(args[13], info.webContents, primary, commit)',
                     'OBSERVED_DOCUMENTS.get(param.thisObject)', 'document.element.observe()',
                     '"navigationEntryCommitted", 1', 'ENTRY_DETAILS.remove(param.args[0])',
                     'OBSERVED_DOCUMENTS.get(observer) != current', 'state.lastCommit != current',
                     'current.primary, HostFrameQuery.primaryFrame(contents)',
                     'retained ? sameDocument.element : new ContentScriptPlan.Element()'):
        if required not in bridge:
            problems.append("missing document element identity check " + required)
    history = (LOADER_JAVA / "host/ChildHistory.java").read_text(encoding="utf-8")
    pages = (LOADER_JAVA / "host/PageHistory.java").read_text(encoding="utf-8")
    for required in ("entry.page.get() == page", "entry.contents.get() == contents",
                     "entry.frame.get() == frame", "if (!activation || page == null"):
        if required not in pages:
            problems.append("missing Page identity check " + required)
    for required in ('!main && !replaced && previous >= 0 && previous == recorded',
                     'live != null && primary.get() == live', 'current < count && current != previous'):
        if required not in history:
            problems.append("missing child navigation identity check " + required)
    for required in ('document.documentElement!==null', 'element = commit.element',
                     'element = new ContentScriptPlan.Element()', 'owner.children.get(target.row.get("id")) == this',
                     'target.present(dict(call("Page.getFrameTree"', 'mainContext = defaultContext(origin)',
                     'HostTabBridge.currentFrames(tabObject.get(), top, frames)',
                     'lifecycle.ready(element)', 'element.remove(wake)'):
        if required not in host:
            problems.append("missing start readiness check " + required)
    binding = (cc.REPO_ROOT / "loader/lsposed/src/main/assets/engine/content-transport.js").read_text(
        encoding="utf-8")
    if "(self !== top) !== child" not in binding:
        problems.append("transport must confirm the authenticated frame role")
    for path in (LOADER_JAVA / "host").glob("*.java"):
        source = path.read_text(encoding="utf-8")
        for forbidden in ("Page.addScriptToEvaluateOnNewDocument", "Page.setBypassCSP",
                          "Debugger.pause", "Debugger.setInstrumentationBreakpoint"):
            if forbidden in source:
                problems.append("unscoped host operation " + forbidden + " in " + path.name)
    g.check("content scripts require explicit access and document proof", problems)


def remote_page_interaction_stays_native(g: Gates) -> None:
    """IME, editing and accessibility use Chromium's real content objects."""
    problems = []
    for path in _loader_java_files():
        text = path.read_text(encoding="utf-8", errors="replace")
        for marker in SIMULATED_INTERACTION_MARKERS:
            if marker in text:
                problems.append(f"{cc.rel(path)} simulates page interaction "
                                f"with {marker!r}")
    for path in sorted(LOADER_JAVA.glob("ui/RemotePage*.java")):
        text = path.read_text(encoding="utf-8", errors="replace")
        for marker in JS_TEXT_INJECTION_MARKERS:
            if marker in text:
                problems.append(f"{cc.rel(path)} injects text through JS "
                                f"({marker!r})")

    runtime = ENGINE_APK / "java/src/org/chromorph/extension_runtime"
    peer = runtime / "RemotePagePeer.java"
    if not peer.is_file():
        problems.append("runtime has no RemotePagePeer interaction bridge")
    else:
        text = peer.read_text(encoding="utf-8", errors="replace")
        for marker in ("ImeAdapterImpl", "WebContentsImpl",
                       "WebContentsAccessibilityImpl",
                       "SelectionPopupControllerImpl"):
            if marker not in text:
                problems.append(f"RemotePagePeer no longer uses real {marker}")
        for marker in ("getChildIdsForTesting(", "getParentIdForTesting("):
            if marker in text:
                problems.append(f"release AX tree calls a test-only JNI method {marker}")
        if "SelectionPopupControllerImpl.fromWebContents(webContents)" not in text:
            problems.append("native selection handles lack an initial controller")
    build = (ENGINE_APK / "BUILD.gn").read_text(encoding="utf-8")
    if "ax_strings_en-US.pak" not in build:
        problems.append("runtime lacks AX role strings")

    flows = {
        "ui/RemotePageTextureView.java": ("onCreateInputConnection",
                                          "RemotePageBridge"),
        "ui/RemotePageSurfaceView.java": ("onCreateInputConnection",
                                          "RemotePageBridge"),
        "ui/RemotePageBridge.java": ("InputConnection",
                                     "AccessibilityNodeProvider",
                                     "ActionMode"),
        "ui/ExtensionsTabPage.java": ("new RemotePageBridge(",
                                      "new RemotePageTextureView("),
        "ui/ExtensionPopupWindow.java": ("new RemotePageBridge(",
                                         "new RemotePageSurfaceView("),
    }
    for rel, markers in flows.items():
        path = LOADER_JAVA / rel
        text = path.read_text(encoding="utf-8", errors="replace") \
            if path.is_file() else ""
        for marker in markers:
            if marker not in text:
                problems.append(f"{rel} lost the native interaction marker "
                                f"{marker!r}")
    g.check("remote page interaction stays on the native pipeline", problems)


def provenance_is_current(g: Gates) -> None:
    if not (SRC / ".git").exists():
        g.skip("provenance manifest is current", "no Chromium checkout")
        return
    from tools.sync import gen_provenance
    try:
        manifest = gen_provenance.build_manifest()
    except cc.CemError as exc:
        g.check("provenance manifest is current", [str(exc)])
        return
    text = json.dumps(manifest, indent=2, sort_keys=True) + "\n"
    committed = (gen_provenance.OUTPUT.read_text(encoding="utf-8")
                 if gen_provenance.OUTPUT.is_file() else "")
    problems = []
    if text != committed:
        problems.append("provenance/upstream-provenance.json is stale")
    ids = [c["id"] for c in manifest["components"]]
    if len(ids) != len(set(ids)):
        problems.append("duplicate component ids")
    for component in manifest["components"]:
        if not component["upstream"] or not component["local"]:
            problems.append(f"{component['id']}: empty upstream or local list")
        for up in component["upstream"]:
            if up["origin"] == "upstream" and not up["sha256"]:
                problems.append(f"{component['id']}: {up['path']} has no hash")
    g.check("provenance manifest is current", problems,
            f"{len(ids)} components")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--strict", action="store_true",
                        help="fail when an optional input is absent")
    parser.add_argument("--json", type=Path,
                        help="write the gate results as evidence")
    args = parser.parse_args(argv)
    gates = Gates(args.strict)
    checks = (
        build_scripts_do_not_apply_patches,
        upstream_modifications_are_declared,
        production_stack_is_minimal,
        production_safety_defaults,
        production_closure_has_no_browser,
        management_page_stays_native,
        toolbar_uses_profile_pins,
        no_timing_window_navigation,
        discovery_never_uses_unverified_candidate,
        identity_is_not_url,
        permissions_stay_fail_closed,
        network_target_scope,
        host_access_queries,
        extension_views,
        extension_user_agent,
        script_worlds_stay_scoped,
        remote_page_interaction_stays_native,
        provenance_is_current,
    )
    for check in checks:
        try:
            check(gates)
        except Exception as exc:  # a gate crashing is a failure, not a skip
            gates.check(check.__name__, [repr(exc)])
    if args.json:
        report = {
            "schema_version": 1,
            "generated_by": "tools/analysis/architecture_gates.py",
            "strict": args.strict,
            "results": gates.results,
            "ok": not gates.failures,
        }
        args.json.parent.mkdir(parents=True, exist_ok=True)
        cc.write_text(args.json, json.dumps(report, indent=2, sort_keys=True) + "\n")
    if gates.failures:
        cc.error(f"{len(gates.failures)} architecture gate(s) failed")
        return 1
    suffix = f", {len(gates.skips)} skipped" if gates.skips else ""
    cc.ok(f"all architecture gates passed{suffix}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
