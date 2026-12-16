// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

/**
 * The one URL vocabulary boundary between the host and the extension runtime.
 *
 * <p>Official Chrome has no compiled extension WebUI, so a {@code chrome://}
 * extension navigation would be handled by the content layer's unknown-host
 * path and commit {@code net::ERR_INVALID_URL}. Chrome's own Java pages
 * (new tab, bookmarks, downloads, history, settings) are not chrome:// WebUIs
 * either: they navigate the host tab to the registered
 * {@code chrome-native://} scheme, whose navigation commits a real empty
 * document and lets the tab's {@code NativePage} own the content.
 *
 * <p>Chromorph follows that same native route: the host's navigation stack and
 * the tab's navigation entries only ever see
 * {@code chrome-native://extensions...}, while the upstream ExtensionsUI inside
 * the extension runtime only ever sees {@code chrome://extensions...}. This
 * class performs that translation at the two boundaries; no third URL form is
 * invented and no host URL is ever exposed to the runtime as a page URL.
 */
public final class ExtensionsUrl {

    /** The management URL as the upstream ExtensionsUI addresses it. */
    public static final String CHROME_PREFIX = "chrome://extensions";

    /** The management URL as the host's NativePage navigation addresses it. */
    public static final String NATIVE_PREFIX = "chrome-native://extensions";
    public static final String DOCUMENT_PREFIX = NATIVE_PREFIX + "/document/";

    private ExtensionsUrl() {}

    /** True for either scheme's management URL, including deep links. */
    public static boolean isExtensionsUrl(@Nullable String url) {
        return isChromeExtensionsUrl(url) || isNativeExtensionsUrl(url);
    }

    private static boolean isChromeExtensionsUrl(@Nullable String url) {
        return matches(url, CHROME_PREFIX);
    }

    private static boolean isNativeExtensionsUrl(@Nullable String url) {
        return matches(url, NATIVE_PREFIX);
    }

    /**
     * Returns the URL in the form the host's navigation stack must see.
     * Non-management URLs are returned unchanged.
     */
    @NonNull
    public static String toHostUrl(@Nullable String url) {
        if (url == null || url.isEmpty()) {
            return NATIVE_PREFIX + "/";
        }
        if (isNativeExtensionsUrl(url)) {
            return url;
        }
        if (isChromeExtensionsUrl(url)) {
            return NATIVE_PREFIX + url.substring(CHROME_PREFIX.length());
        }
        return url;
    }

    /**
     * Returns the URL in the form the upstream ExtensionsUI must see. Any
     * non-management input maps to the default management page, matching the
     * runtime's own URL validation.
     */
    @NonNull
    public static String toRuntimeUrl(@Nullable String url) {
        if (url == null || url.isEmpty()) {
            return CHROME_PREFIX + "/";
        }
        if (isChromeExtensionsUrl(url)) {
            return url;
        }
        if (isNativeExtensionsUrl(url)) {
            return CHROME_PREFIX + url.substring(NATIVE_PREFIX.length());
        }
        return CHROME_PREFIX + "/";
    }

    /**
     * Prefix match with a URL boundary: {@code chrome://extensions-foo} is not
     * the management page, but the bare URL, paths, queries and fragments are.
     */
    private static boolean matches(@Nullable String url, @NonNull String prefix) {
        if (url == null || !url.startsWith(prefix)) {
            return false;
        }
        if (url.length() == prefix.length()) {
            return true;
        }
        char next = url.charAt(prefix.length());
        return next == '/' || next == '?' || next == '#';
    }
}
