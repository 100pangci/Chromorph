// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.app.Activity;
import android.content.res.Resources;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

/**
 * Locates the host toolbar's button strip.
 *
 * <p>Why resource-entry names rather than a class or field: the official host
 * is R8-obfuscated, so {@code ToolbarPhone}, {@code ToolbarManager} and their
 * fields change names between releases, while the layout resource id
 * {@code toolbar_buttons} is referenced by the host's own code and therefore
 * survives resource shrinking. The lookup walks the live view tree and reads
 * the entry name for each id, so it names no host class and no host method —
 * the same constraint the lifecycle hooks follow.
 *
 * <p>The upstream M159 toolbar hosts the extension container inside
 * {@code toolbar_buttons} (see {@code toolbar_phone.xml} and
 * {@code extensions_toolbar_container.xml}); appending to that strip is the
 * port of the upstream placement. When the strip cannot be found the caller
 * reports a gap instead of falling back to an unrelated container.
 */
public final class HostToolbarAnchor {

    /** The matched strip plus the evidence used for it. */
    public static final class Anchor {
        public final ViewGroup container;
        public final String evidence;

        Anchor(ViewGroup container, String evidence) {
            this.container = container;
            this.evidence = evidence;
        }
    }

    private HostToolbarAnchor() {}

    /**
     * Finds the host's "+" new-tab button inside a toolbar button strip.
     *
     * <p>The requirement is that the extensions entry sits directly to the
     * right of that button, so the position must be discovered from the
     * host's own view structure rather than from a child index. Chrome's
     * phone toolbar exposes the button as {@code optional_toolbar_button}
     * inside {@code optional_toolbar_button_container} (the id is referenced
     * by Chrome's own menu logic and therefore survives resource shrinking);
     * other form factors use {@code new_tab_button} or
     * {@code toolbar_new_tab_button}. The lookup accepts any of those entry
     * names, then returns the direct child of the strip so insertion happens
     * in the strip's own coordinate space.
     *
     * @return the direct child of {@code strip} that hosts the new-tab
     *         button, or null when the strip has no such button
     */
    @Nullable
    public static View findNewTabButton(@NonNull ViewGroup strip) {
        String[] names = {
                "optional_toolbar_button_container",
                "optional_toolbar_button",
                "new_tab_button",
                "toolbar_new_tab_button",
        };
        for (String name : names) {
            View found = findByEntryName(strip, name);
            if (found != null) {
                return directChild(strip, found);
            }
        }
        return null;
    }

    /**
     * The host toolbar's bottom edge in screen coordinates, or 0 when no
     * toolbar can be identified. The management page is placed directly below
     * this line, inside the activity's own view hierarchy, so the address bar
     * stays Chrome's and the page is not a separate window that loses focus.
     */
    public static int toolbarBottomOnScreen(@NonNull Activity activity) {
        View toolbar = toolbarView(activity);
        if (toolbar == null) {
            return 0;
        }
        int[] location = new int[2];
        toolbar.getLocationOnScreen(location);
        int bottom = location[1] + toolbar.getHeight();
        return bottom > 0 ? bottom : 0;
    }

    /**
     * The host's top browser-controls container (the view holding the address
     * bar and Chrome's own toolbar buttons), or null when it cannot be found.
     *
     * <p>Chrome's native pages live in the compositor view holder, which spans
     * the window from below the status bar; the top browser controls are
     * drawn over it. Upstream native pages therefore offset their own view by
     * the controls' height (RecentTabsPage observes {@code
     * BrowserControlsStateProvider}). The measured view is the equivalent
     * structural anchor for the same offset.
     */
    @Nullable
    public static View toolbarView(@NonNull Activity activity) {
        View decor = activity.getWindow() == null
                ? null : activity.getWindow().peekDecorView();
        if (decor == null) {
            return null;
        }
        String[] names = {"control_container", "toolbar_container", "toolbar"};
        for (String name : names) {
            View toolbar = findByEntryName(decor, name);
            if (toolbar != null) {
                return toolbar;
            }
        }
        return null;
    }

    @Nullable
    private static View findByEntryName(@NonNull View view, @NonNull String name) {
        String entry = entryName(view);
        if (name.equals(entry)) {
            return view;
        }
        if (!(view instanceof ViewGroup)) {
            return null;
        }
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) {
            View found = findByEntryName(group.getChildAt(i), name);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** Returns the child of {@code root} whose subtree contains {@code view}. */
    @NonNull
    private static View directChild(@NonNull ViewGroup root, @NonNull View view) {
        View current = view;
        while (current.getParent() instanceof View
                && current.getParent() != root) {
            current = (View) current.getParent();
        }
        return current;
    }

    /**
     * Finds the toolbar button strip under the activity's decor view.
     *
     * @return the anchor, or null when the host layout does not expose the
     *         strip (the caller records this as a gap)
     */
    @Nullable
    public static Anchor find(@NonNull Activity activity) {
        View decor = activity.getWindow() == null
                ? null : activity.getWindow().peekDecorView();
        if (decor == null) {
            return null;
        }
        Anchor exact = search(decor, true);
        if (exact != null) {
            return exact;
        }
        return search(decor, false);
    }

    @Nullable
    private static Anchor search(@NonNull View view, boolean exact) {
        String name = entryName(view);
        if (name != null && matches(name, exact)) {
            if (view instanceof ViewGroup) {
                return new Anchor((ViewGroup) view,
                        "id=" + name + " children=" + ((ViewGroup) view).getChildCount());
            }
            // The id exists but is not a container; keep walking for a real strip.
        }
        if (!(view instanceof ViewGroup)) {
            return null;
        }
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) {
            Anchor found = search(group.getChildAt(i), exact);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static boolean matches(@NonNull String entryName, boolean exact) {
        if (exact) {
            return "toolbar_buttons".equals(entryName);
        }
        return entryName.contains("toolbar") && entryName.contains("button");
    }

    @Nullable
    private static String entryName(@NonNull View view) {
        int id = view.getId();
        if (id == View.NO_ID) {
            return null;
        }
        try {
            Resources resources = view.getResources();
            return resources.getResourceEntryName(id);
        } catch (Resources.NotFoundException e) {
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Short ancestry string for diagnostics; never throws. */
    @NonNull
    public static String describe(@NonNull View view) {
        StringBuilder sb = new StringBuilder();
        View current = view;
        int depth = 0;
        while (current != null && depth < 6) {
            String name = entryName(current);
            if (sb.length() > 0) {
                sb.append(" <- ");
            }
            sb.append(current.getClass().getSimpleName());
            if (name != null) {
                sb.append('#').append(name);
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
            depth++;
        }
        return sb.toString();
    }
}
