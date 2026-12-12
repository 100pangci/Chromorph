// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import org.cem.loader.annotations.NonNull;

import org.cem.loader.R;

import java.util.Collections;
import java.util.List;

/**
 * The grafted extensions menu.
 *
 * <p>Structure follows Chrome M159's {@code extensions_menu.xml}
 * (header/divider/list/zero-state); rows follow {@code extensions_menu_item.xml}.
 * The upstream {@code ExtensionsMenuCoordinator}/mediator pair is not portable
 * to the official host because its Java classes and JNI bridges are absent
 * (see artifacts/HOST_MATRIX_CHROME_158.md), so the loader keeps the view
 * layer and replaces only the mediator's data supply with
 * {@link ExtensionsDataSource}.
 */
public final class ExtensionsMenuPopup {

    private static final String TAG = "CEM";
    private static final int MENU_WIDTH_DP = 320;

    private final Activity activity;
    private final android.content.Context ui;
    private final ExtensionsDataSource source;
    private final View anchor;
    private final PopupWindow popup;
    private final ListView list;
    private final TextView count;
    private final TextView zeroState;
    private final RowAdapter adapter = new RowAdapter();

    private ExtensionsMenuPopup(@NonNull Activity activity, @NonNull android.content.Context ui,
                                @NonNull View anchor, @NonNull ExtensionsDataSource source) {
        this.activity = activity;
        this.ui = ui;
        this.source = source;
        this.anchor = anchor;
        LayoutInflater inflater = LayoutInflater.from(ui);
        View content = inflater.inflate(R.layout.cem_extensions_menu, null);
        list = content.findViewById(R.id.extensions_menu_items);
        count = content.findViewById(R.id.extensions_menu_header_count);
        zeroState = content.findViewById(R.id.extensions_menu_zero_state);
        list.setAdapter(adapter);
        zeroState.setText(ui.getString(R.string.cem_extensions_menu_loading));
        zeroState.setVisibility(View.VISIBLE);
        content.findViewById(R.id.extensions_menu_manage)
                .setOnClickListener(v -> openManagementPage());

        int width = Math.round(MENU_WIDTH_DP
                * activity.getResources().getDisplayMetrics().density);
        popup = new PopupWindow(content, width, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(8f * activity.getResources().getDisplayMetrics().density);
    }

    /** Opens the menu under {@code anchor} and starts a fresh data request. */
    public static void show(@NonNull Activity activity, @NonNull android.content.Context ui,
                            @NonNull View anchor, @NonNull ExtensionsDataSource source) {
        ExtensionsMenuPopup menu = new ExtensionsMenuPopup(activity, ui, anchor, source);
        menu.refresh();
        int[] location = new int[2];
        anchor.getLocationOnScreen(location);
        // Right-align the menu with the anchor and drop it below the toolbar.
        int width = Math.round(MENU_WIDTH_DP
                * activity.getResources().getDisplayMetrics().density);
        int dx = anchor.getWidth() - width;
        menu.popup.showAsDropDown(anchor, dx, 0);
        Log.i(TAG, "CEM extensions menu opened under " + HostToolbarAnchor.describe(anchor));
    }

    /**
     * Opens the real chrome://extensions page hosted by the extension
     * runtime. The menu closes first: the page replaces the screen, and its
     * own back key closes it.
     */
    private void openManagementPage() {
        popup.dismiss();
        ChromeExtensionsEntry.open(activity, ui, source, "chrome://extensions/");
    }

    private void refresh() {
        source.list(new ExtensionsDataSource.Callback() {
            @Override
            public void onResult(@NonNull List<ExtensionsDataSource.Entry> entries,
                                 String error) {
                apply(entries, error);
            }
        });
    }

    private void apply(@NonNull List<ExtensionsDataSource.Entry> entries, String error) {
        if (popup.isShowing() && activity.isFinishing()) {
            return;
        }
        adapter.setRows(entries);
        if (error != null) {
            zeroState.setText(error);
            zeroState.setVisibility(View.VISIBLE);
            count.setVisibility(View.GONE);
            list.setVisibility(View.GONE);
            Log.w(TAG, "CEM extensions menu unavailable: " + error);
            return;
        }
        count.setText(ui.getString(
                R.string.cem_extensions_menu_count, entries.size()));
        count.setVisibility(View.VISIBLE);
        boolean empty = entries.isEmpty();
        zeroState.setVisibility(empty ? View.VISIBLE : View.GONE);
        list.setVisibility(empty ? View.GONE : View.VISIBLE);
        if (empty) {
            zeroState.setText(ui.getString(R.string.cem_extensions_menu_empty));
        }
        int enabledCount = 0;
        for (ExtensionsDataSource.Entry entry : entries) {
            if (entry.enabled) {
                enabledCount++;
            }
        }
        Log.i(TAG, "CEM extensions menu rows=" + entries.size()
                + " enabled=" + enabledCount
                + (empty ? "" : " first=" + entries.get(0).id));
    }

    /**
     * Ported row menu: upstream's {@code ExtensionsMenuMediator} exposes
     * manage/remove through a row context menu. The official host has no
     * ListMenu infrastructure, so the same entries run through a framework
     * PopupMenu; both entries end in upstream code - "Manage extension"
     * deep-links the real chrome://extensions details view, remove runs the
     * runtime's real UNINSTALL_REASON_USER_INITIATED path.
     */
    private void showRowMenu(@NonNull View anchor, @NonNull ExtensionsDataSource.Entry entry) {
        PopupMenu menu = new PopupMenu(activity, anchor);
        menu.getMenu().add(0, 1, 0,
                ui.getString(R.string.cem_extensions_menu_manage_extension));
        menu.getMenu().add(0, 2, 1, ui.getString(R.string.cem_extensions_menu_uninstall));
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    // Upstream extension_context_menu_model.cc MANAGE_EXTENSIONS:
                    // navigate to chrome://extensions/?id=<id>. The page's own
                    // router opens its native details view.
                    Log.i(TAG, "CEM extensions menu manage id=" + entry.id);
                    popup.dismiss();
                    ChromeExtensionsEntry.open(activity, ui, source,
                            "chrome://extensions/?id="
                                    + android.net.Uri.encode(entry.id));
                    return true;
                case 2:
                    confirmUninstall(entry);
                    return true;
                default:
                    return false;
            }
        });
        menu.show();
    }

    private void confirmUninstall(@NonNull ExtensionsDataSource.Entry entry) {
        new AlertDialog.Builder(activity)
                .setTitle(entry.name)
                .setMessage(ui.getString(
                        R.string.cem_extensions_menu_uninstall_confirm, entry.name))
                // Dialog buttons are inflated by the *host* activity context,
                // so module resource IDs would throw
                // Resources$NotFoundException here. Resolve every module string
                // through the module context first.
                .setNegativeButton(ui.getString(
                        R.string.cem_extensions_menu_cancel), null)
                .setPositiveButton(ui.getString(
                                R.string.cem_extensions_menu_uninstall),
                        (dialog, which) -> source.uninstall(entry.id, (ok, error) -> {
                            Log.i(TAG, "CEM extensions menu uninstall id=" + entry.id
                                    + " ok=" + ok
                                    + (error == null ? "" : " error=" + error));
                            if (!ok) {
                                showFailure(ui.getString(
                                        R.string.cem_extensions_menu_uninstall), error);
                            }
                            refresh();
                        }))
                .show();
    }

    private void showFailure(@NonNull String action, String error) {
        if (error == null || error.isEmpty()) {
            return;
        }
        Toast.makeText(ui, ui.getString(
                R.string.cem_extensions_menu_action_failed, action, error),
                Toast.LENGTH_SHORT).show();
    }

    private final class RowAdapter extends BaseAdapter {
        private List<ExtensionsDataSource.Entry> rows = Collections.emptyList();

        void setRows(List<ExtensionsDataSource.Entry> value) {
            rows = value;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Object getItem(int position) {
            return rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View view = convertView;
            if (view == null) {
                view = LayoutInflater.from(ui)
                        .inflate(R.layout.cem_extensions_menu_item, parent, false);
            }
            ExtensionsDataSource.Entry entry = rows.get(position);
            TextView title = view.findViewById(R.id.extensions_menu_item_title);
            TextView status = view.findViewById(R.id.extensions_menu_item_status);
            title.setText(entry.name);
            // Upstream ExtensionsMenuMediator binds the item's primary region
            // to ExtensionActionListCoordinator.executeUserAction(entry.id).
            // Toolbar actions that did not fit the strip stay reachable here:
            // a popup action opens the same runtime WebContents, an observer
            // action dispatches the same action.onClicked path.
            if (entry.hasAction) {
                view.setClickable(true);
                view.setFocusable(true);
                view.setOnClickListener(v -> {
                    Log.i(TAG, "CEM extensions menu action id=" + entry.id
                            + " popup=" + entry.hasPopup);
                    popup.dismiss();
                    if (entry.hasPopup) {
                        ExtensionActionButtons.openActionPopup(activity, anchor, entry.id);
                    } else {
                        source.clickAction(entry.id, (ok, error) -> Log.i(TAG,
                                "CEM extensions menu action click id=" + entry.id
                                        + " ok=" + ok
                                        + (error == null ? "" : " error=" + error)));
                    }
                });
            } else {
                view.setOnClickListener(null);
                view.setClickable(false);
                view.setFocusable(false);
            }
            String state = ui.getString(entry.enabled
                    ? R.string.cem_extensions_menu_enabled
                    : R.string.cem_extensions_menu_disabled);
            status.setText(entry.version.isEmpty() ? state
                    : entry.version + " · " + state);

            ImageButton more = view.findViewById(
                    R.id.extensions_menu_item_context_menu);
            more.setBackground(ExtensionToolbarInjector.selectableItemBackground(
                    activity, ui));
            Drawable moreIcon = ui.getResources().getDrawable(
                    R.drawable.ic_more_vert, ui.getTheme());
            ExtensionToolbarInjector.applyHostIconTint(activity, moreIcon);
            more.setImageDrawable(moreIcon);
            more.setContentDescription(ui.getString(
                    R.string.cem_extensions_menu_more_description));
            more.setTooltipText(ui.getString(
                    R.string.cem_extensions_menu_more_description));
            more.setOnClickListener(v -> showRowMenu(v, entry));

            android.widget.Switch toggle =
                    view.findViewById(R.id.extensions_menu_item_toggle);
            // Rebind on every getView: rows are recycled and a listener that
            // captured the previous row would toggle the wrong extension.
            toggle.setOnCheckedChangeListener(null);
            toggle.setChecked(entry.enabled);
            toggle.setEnabled(true);
            toggle.setOnCheckedChangeListener((buttonView, isChecked) -> {
                toggle.setEnabled(false);
                source.setEnabled(entry.id, isChecked, (ok, error) -> {
                    Log.i(TAG, "CEM extensions menu toggled id=" + entry.id
                            + " enabled=" + isChecked + " ok=" + ok
                            + (error == null ? "" : " error=" + error));
                    // Always refresh: a failed toggle must snap the switch back
                    // to the engine's real state instead of keeping a lie.
                    refresh();
                });
            });
            return view;
        }
    }
}
