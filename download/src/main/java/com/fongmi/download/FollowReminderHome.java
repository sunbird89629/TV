package com.fongmi.download;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.button.MaterialButton;

import java.util.ArrayList;
import java.util.List;

/**
 * In-app home prompt for followed-series updates. Pending updates are grouped into one prompt:
 * one updated series opens its newest episode directly, several series first open a series
 * chooser. Showing the prompt consumes only the in-app home flag for the shown episodes.
 */
public final class FollowReminderHome {

    private FollowReminderHome() {
    }

    public static boolean showIfPending(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return false;
        List<OfflineFollowReminder> pending;
        OfflineFollowReminderStore store;
        try {
            store = new OfflineFollowReminderStore(activity);
            pending = store.pendingHome();
        } catch (RuntimeException ignored) {
            return false;
        }
        if (pending.isEmpty()) return false;
        List<OfflineFollowReminderRules.SeriesGroup> groups =
                OfflineFollowReminderRules.groupBySeries(pending);
        if (groups.isEmpty()) return false;
        List<String> ids = new ArrayList<>(pending.size());
        for (OfflineFollowReminder item : pending) ids.add(item.id());
        try {
            store.markHomeDelivered(ids);
        } catch (RuntimeException ignored) {
            // Still show this prompt once; a later open retries persistence.
        }
        ContextThemeWrapper themed = new ContextThemeWrapper(activity, R.style.Theme_FongMi_Downloads);
        BottomSheetDialog dialog = new BottomSheetDialog(themed);
        View root = LayoutInflater.from(themed).inflate(R.layout.dialog_follow_reminder, null);
        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet != null) {
            sheet.setBackgroundResource(R.drawable.offline_bg_sheet);
            wrapSheetHeight(sheet);
        }
        TextView title = root.findViewById(R.id.follow_reminder_title);
        TextView message = root.findViewById(R.id.follow_reminder_message);
        MaterialButton action = root.findViewById(R.id.follow_reminder_action);
        if (groups.size() == 1) {
            OfflineFollowReminderRules.SeriesGroup group = groups.get(0);
            OfflineFollowReminder latest = group.latest();
            if (latest == null) return false;
            String name = offlineTitle(activity, group);
            title.setText(activity.getString(R.string.follow_reminder_home_single_title, name));
            String episode = latest.episodeName().isEmpty()
                    ? activity.getString(R.string.offline_follow_unknown_title) : latest.episodeName();
            message.setText(group.count() > 1
                    ? activity.getString(R.string.follow_reminder_home_single_message_multi,
                    name, group.count(), episode)
                    : activity.getString(R.string.follow_reminder_home_single_message, name, episode));
            action.setText(R.string.follow_reminder_home_watch);
            View.OnClickListener open = view -> {
                dialog.dismiss();
                FollowReminderActivity.open(activity, latest.id());
            };
            root.setOnClickListener(open);
            action.setOnClickListener(open);
        } else {
            String first = offlineTitle(activity, groups.get(0));
            title.setText(R.string.follow_reminder_home_multi_title);
            message.setText(activity.getString(R.string.follow_reminder_home_multi_message,
                    first, groups.size()));
            action.setText(R.string.follow_reminder_home_choose);
            View.OnClickListener choose = view -> {
                dialog.dismiss();
                showChooser(activity, themed, groups);
            };
            root.setOnClickListener(choose);
            action.setOnClickListener(choose);
        }
        dialog.show();
        return true;
    }

    private static void showChooser(Activity activity, ContextThemeWrapper themed,
                                    List<OfflineFollowReminderRules.SeriesGroup> groups) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        List<String> labels = new ArrayList<>(groups.size());
        List<OfflineFollowReminder> targets = new ArrayList<>(groups.size());
        for (OfflineFollowReminderRules.SeriesGroup group : groups) {
            OfflineFollowReminder latest = group.latest();
            if (latest == null) continue;
            String name = offlineTitle(activity, group);
            String episode = latest.episodeName().isEmpty()
                    ? activity.getString(R.string.offline_follow_unknown_title) : latest.episodeName();
            labels.add(group.count() > 1
                    ? activity.getString(R.string.follow_reminder_series_multi, name, episode, group.count())
                    : activity.getString(R.string.follow_reminder_series_single, name, episode));
            targets.add(latest);
        }
        if (labels.isEmpty()) return;
        AlertDialog chooser = new MaterialAlertDialogBuilder(themed)
                .setTitle(R.string.follow_reminder_home_multi_title)
                .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                    if (which < 0 || which >= targets.size()) return;
                    FollowReminderActivity.open(activity, targets.get(which).id());
                })
                .setNegativeButton(R.string.follow_reminder_close, null)
                .show();
        chooser.setCanceledOnTouchOutside(true);
    }

    private static String offlineTitle(Activity activity, OfflineFollowReminderRules.SeriesGroup group) {
        if (group.title() != null && !group.title().trim().isEmpty()) return group.title().trim();
        return activity.getString(R.string.offline_follow_unknown_title);
    }

    private static void wrapSheetHeight(FrameLayout sheet) {
        android.view.ViewGroup.LayoutParams params = sheet.getLayoutParams();
        if (params != null) {
            params.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
            sheet.setLayoutParams(params);
        }
    }
}
