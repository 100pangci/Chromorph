// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

/**
 * Stable capability ids.
 *
 * <p>These strings are the contract between extension code, providers and the
 * IPC capability negotiation. They must never contain a host class name, a
 * method name, a switch index or a build-specific offset. A provider may
 * change every one of those without changing this file; when it cannot
 * reproduce the contract, the capability is INVALIDATED, not silently
 * remapped to another method.
 */
public final class CapabilityIds {

    private CapabilityIds() {}

    // --- host identity / process -------------------------------------------
    public static final String HOST_IDENTITY = "host.identity";
    public static final String HOST_BROWSER_PROCESS = "host.browser_process";

    // --- Java / JNI object state -------------------------------------------
    public static final String WEB_CONTENTS_IS_INCOGNITO = "webcontents.is_incognito";
    public static final String WEB_CONTENTS_IS_DESTROYED = "webcontents.is_destroyed";
    public static final String TAB_MODEL_LIST = "tabs.model_list";
    public static final String TAB_MODEL_ACTIVE = "tabs.model_active";
    public static final String TAB_INFO_URL = "tabs.info_url";
    public static final String TAB_INFO_TITLE = "tabs.info_title";
    public static final String TAB_CREATED_EVENT = "tabs.event_created";
    public static final String TAB_ACTIVATED_EVENT = "tabs.event_activated";
    public static final String TAB_UPDATED_EVENT = "tabs.event_updated";
    public static final String TAB_REMOVED_EVENT = "tabs.event_removed";
    public static final String PROFILE_REGULAR = "profile.regular";
    public static final String PROFILE_INCOGNITO = "profile.incognito";
    public static final String BROWSER_FOREGROUND = "browser.foreground";

    // --- CDP domains ---------------------------------------------------------
    public static final String CDP_BROWSER = "cdp.browser";
    public static final String CDP_TARGET = "cdp.target";
    public static final String CDP_PAGE = "cdp.page";
    public static final String CDP_RUNTIME = "cdp.runtime";
    public static final String CDP_NETWORK = "cdp.network";
    public static final String CDP_FETCH = "cdp.fetch";
    public static final String CDP_DOM = "cdp.dom";

    // --- engine (independent runtime) ----------------------------------------
    public static final String ENGINE_HEALTH = "engine.health";
    public static final String ENGINE_CAPABILITIES = "engine.capabilities";
    public static final String ENGINE_RUNTIME_STATE = "engine.runtime_state";
    public static final String ENGINE_EXTENSION_LIST = "engine.extension.list";
    public static final String ENGINE_EXTENSION_GET = "engine.extension.get";
    public static final String ENGINE_EXTENSION_INSTALL = "engine.extension.install";
    public static final String ENGINE_EXTENSION_UNINSTALL = "engine.extension.uninstall";
    public static final String ENGINE_EXTENSION_ENABLE = "engine.extension.enable";
    public static final String ENGINE_EXTENSION_DISABLE = "engine.extension.disable";
    public static final String ENGINE_EXTENSION_RELOAD = "engine.extension.reload";
    public static final String ENGINE_EXTENSION_STORAGE = "engine.extension.storage";
    public static final String ENGINE_EXTENSION_ACTION = "engine.extension.action";
    public static final String ENGINE_EXTENSION_POPUP = "engine.extension.popup";
    // The upstream extensions menu view model, computed by the runtime over the
    // real PermissionsManager/ScriptingPermissionsModifier and returned as the
    // same ControlState/MenuEntryState structures the desktop model exposes.
    public static final String ENGINE_EXTENSIONS_MENU = "engine.extensions.menu";
    // The upstream chrome://extensions page hosted by the runtime. It shares
    // the popup WebContents host; the surface/input transactions stay
    // engine.extension.popup because they address a live popup id.
    public static final String ENGINE_EXTENSIONS_PAGE = "engine.extensions.page";
    // Resolves a hosting dialog decision back to the engine: the upstream
    // uninstall paths require a user confirmation owned by the browser UI.
    public static final String ENGINE_EXTENSIONS_CONFIRM = "engine.extensions.confirm";
    public static final String EVENT_EXTENSION_PROMPT = "engine.extensions.prompt";
    /** Invalidation only. The toolbar always reads its model from the live session. */
    public static final String EVENT_TOOLBAR_CHANGED = "engine.extensions.toolbarChanged";
    // Event published by the engine to the attached host when the management
    // page asks to uninstall and official Chrome must show the dialog.
    public static final String EVENT_EXTENSION_UNINSTALL_CONFIRM =
            "engine.extensions.uninstallConfirm";
    // Event published whenever the management page's WebContents commits a
    // main-frame navigation, including the page router's own
    // history.pushState/replaceState same-document entries. The host tab
    // mirrors each URL into a real navigation entry (Chrome's NativePage URL
    // scheme), so the tab's Back/Forward stack, restore and tab switcher see
    // the same route the upstream ExtensionsUI is showing.
    public static final String EVENT_EXTENSIONS_PAGE_NAVIGATION =
            "engine.extensions.page.navigation";
    // Interaction state of a runtime page (management page or action popup):
    // IME focus/surrounding text/selection/composition events produced by the
    // real ImeAdapter, and accessibility invalidations produced when the
    // renderer AX tree changes. The host mirrors this state into its own View
    // InputConnection and AccessibilityNodeProvider; it never re-implements
    // editing or AX semantics.
    public static final String EVENT_EXTENSIONS_PAGE_INTERACTION =
            "engine.extensions.page.interaction";
    public static final String ENGINE_EVENT_DISPATCH = "engine.event.dispatch";
    public static final String ENGINE_EVENT_BROADCAST = "engine.event.broadcast";
    public static final String ENGINE_RUNTIME_MESSAGE = "engine.runtime.message";
    public static final String ENGINE_DNR_EVALUATE = "engine.dnr.evaluate";

    // --- official Chrome page capability bridge -----------------------------
    public static final String HOST_TAB_EVENTS = "host.tabs.events";
    public static final String HOST_TAB_SNAPSHOT = "host.tabs.snapshot";
    public static final String HOST_EXTENSION_TAB_CREATE = "host.tabs.createExtension";
    public static final String HOST_PAGE_SCRIPT = "host.page.script";
    public static final String HOST_PAGE_BRIDGE = "host.page.bridge";

    // --- extension runtime on the host side ----------------------------------
    public static final String EXTENSION_MENU = "extensions.menu";
    public static final String EXTENSION_POPUP = "extensions.popup";
    public static final String EXTENSION_WEBUI = "extensions.webui";
}
