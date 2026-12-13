// Copyright 2026 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
//
// Ported from Chromium M159
// chrome/browser/ui/android/extensions/java/src/org/chromium/chrome/browser/ui/extensions/ExtensionsMenuTypes.java.
// jni_zero's @CalledByNative/@JniType/@JNINamespace annotations and the
// build-time nullness annotations are dropped; every field and constructor
// keeps the upstream shape. The loader's IPC bridge fills these objects with
// the engine runtime's real extension/permission state.

package org.cem.loader.ui;

import android.graphics.Bitmap;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Type definitions for the Extensions Menu. This class mirrors the C++ structures defined in
 * ExtensionsMenuViewModel to allow passing menu state across the JNI boundary to the Android UI.
 */
public class ExtensionsMenuTypes {
    /** Mirrors {@code ExtensionsMenuViewModel::ControlState}. */
    public static class ControlState {
        @Retention(RetentionPolicy.SOURCE)
        public @interface Status {
            int HIDDEN = 0;
            int DISABLED = 1;
            int ENABLED = 2;
        }

        public final int status;
        public final String text;
        public final String accessibleName;
        public final String tooltipText;
        public final boolean isOn;
        public final Bitmap icon;

        public ControlState(int status, String text, String accessibleName, String tooltipText,
                            boolean isOn, Bitmap icon) {
            this.status = status;
            this.text = text;
            this.accessibleName = accessibleName;
            this.tooltipText = tooltipText;
            this.isOn = isOn;
            this.icon = icon;
        }
    }

    /** Mirrors {@code ExtensionsMenuViewModel::MenuEntryState}. */
    public static class MenuEntryState {
        public final String id;
        public final ControlState actionButton;
        public final ControlState contextMenuButton;
        public final ControlState siteAccessToggle;
        public final ControlState sitePermissionsButton;
        public final boolean isEnterprise;
        public final String origin;

        public MenuEntryState(String id, ControlState actionButton,
                              ControlState contextMenuButton,
                              ControlState siteAccessToggle,
                              ControlState sitePermissionsButton,
                              boolean isEnterprise, String origin) {
            this.id = id;
            this.actionButton = actionButton;
            this.contextMenuButton = contextMenuButton;
            this.siteAccessToggle = siteAccessToggle;
            this.sitePermissionsButton = sitePermissionsButton;
            this.isEnterprise = isEnterprise;
            this.origin = origin;
        }
    }

    /** Mirrors {@code ExtensionsMenuViewModel::SiteSettingsState}. */
    public static class SiteSettingsState {
        public final String label;
        public final boolean hasTooltip;
        public final ControlState toggle;

        public SiteSettingsState(String label, boolean hasTooltip, ControlState toggle) {
            this.label = label;
            this.hasTooltip = hasTooltip;
            this.toggle = toggle;
        }
    }

    /** Mirrors {@code ExtensionsMenuViewModel::OptionalSection}. */
    @Retention(RetentionPolicy.SOURCE)
    public @interface OptionalSectionType {
        int HOST_ACCESS_REQUESTS = 0;
        int NONE = 1;
        int RELOAD_PAGE = 2;
    }

    /** Mirrors {@code ExtensionsMenuViewModel::HostAccessRequest}. */
    public static class HostAccessRequest {
        public final String extensionId;
        public final String extensionName;
        public final Bitmap extensionIcon;

        public HostAccessRequest(String extensionId, String extensionName, Bitmap extensionIcon) {
            this.extensionId = extensionId;
            this.extensionName = extensionName;
            this.extensionIcon = extensionIcon;
        }
    }

    /** Mirrors {@code extensions::PermissionsManager::UserSiteAccess}. */
    @Retention(RetentionPolicy.SOURCE)
    public @interface UserSiteAccess {
        int ON_CLICK = 0;
        int ON_SITE = 1;
        int ON_ALL_SITES = 2;
    }

    /** Mirrors {@code ExtensionsMenuViewModel::ExtensionSitePermissionsState}. */
    public static class ExtensionSitePermissionsState {
        public final String extensionName;
        public final Bitmap extensionIcon;
        public final ControlState onClickOption;
        public final ControlState onSiteOption;
        public final ControlState onAllSitesOption;
        public final ControlState showRequestsToggle;
        public final String origin;

        public ExtensionSitePermissionsState(String extensionName, Bitmap extensionIcon,
                                             ControlState onClickOption,
                                             ControlState onSiteOption,
                                             ControlState onAllSitesOption,
                                             ControlState showRequestsToggle,
                                             String origin) {
            this.extensionName = extensionName;
            this.extensionIcon = extensionIcon;
            this.onClickOption = onClickOption;
            this.onSiteOption = onSiteOption;
            this.onAllSitesOption = onAllSitesOption;
            this.showRequestsToggle = showRequestsToggle;
            this.origin = origin;
        }
    }
}
