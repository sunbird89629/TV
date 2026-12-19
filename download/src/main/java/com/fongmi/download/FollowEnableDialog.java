package com.fongmi.download;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.bottomsheet.BottomSheetDialog;

/** White bottom sheet for enabling a follow and picking its check frequency. */
public final class FollowEnableDialog {

    private FollowEnableDialog() {
    }

    public static void show(Activity activity, @Nullable OfflineFollowCandidate candidate,
                            @Nullable Runnable onChanged) {
        if (activity == null || candidate == null || candidate.episodes().isEmpty()) return;
        if (activity.isFinishing() || activity.isDestroyed()) return;
        Context themed = new ContextThemeWrapper(activity, R.style.Theme_FongMi_Downloads);
        BottomSheetDialog dialog = new BottomSheetDialog(themed);
        View root = LayoutInflater.from(themed).inflate(R.layout.dialog_follow_enable, null);
        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet != null) {
            sheet.setBackgroundResource(R.drawable.offline_bg_sheet);
            ViewGroup.LayoutParams params = sheet.getLayoutParams();
            if (params != null) {
                params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                sheet.setLayoutParams(params);
            }
        }

        TextView subtitle = root.findViewById(R.id.follow_enable_subtitle);
        TextView desc = root.findViewById(R.id.follow_enable_desc);
        TextView freq6 = root.findViewById(R.id.follow_enable_freq_6);
        TextView freq12 = root.findViewById(R.id.follow_enable_freq_12);
        TextView freq24 = root.findViewById(R.id.follow_enable_freq_24);
        View cancel = root.findViewById(R.id.follow_enable_cancel);
        View confirm = root.findViewById(R.id.follow_enable_confirm);

        String latest = OfflineFollowUi.latestName(candidate);
        subtitle.setText(OfflineFollowUi.subtitle(activity, candidate.title(), latest,
                candidate.lineLabel()));
        int next = OfflineFollowRules.nextEpisodeNumber(latest);
        if (next >= 0) {
            desc.setText(activity.getString(R.string.offline_follow_auto_download_desc, latest,
                    activity.getString(R.string.offline_follow_next_episode, next)));
        } else {
            desc.setText(activity.getString(R.string.offline_follow_auto_download_desc_generic, latest));
        }

        final int[] selected = {OfflineFollowRules.DEFAULT_FREQUENCY_HOURS};
        TextView[] tabs = {freq6, freq12, freq24};
        int[] values = {6, 12, 24};
        Runnable render = () -> {
            for (int i = 0; i < tabs.length; i++) {
                boolean on = values[i] == selected[0];
                tabs[i].setBackgroundResource(on ? R.drawable.offline_bg_pill_dark : 0);
                tabs[i].setTextColor(ContextCompat.getColor(activity,
                        on ? R.color.offline_white : R.color.offline_black));
            }
        };
        for (int i = 0; i < tabs.length; i++) {
            final int hours = values[i];
            tabs[i].setOnClickListener(view -> {
                selected[0] = hours;
                render.run();
            });
        }
        render.run();

        int baseBottom = root.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            int bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
            view.setPadding(view.getPaddingLeft(), view.getPaddingTop(), view.getPaddingRight(),
                    baseBottom + bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(root);

        cancel.setOnClickListener(view -> dialog.dismiss());
        confirm.setOnClickListener(view -> {
            OfflineFollowStore.Follow follow;
            try {
                follow = new OfflineFollowStore(activity.getApplicationContext())
                        .follow(candidate, selected[0]);
            } catch (RuntimeException error) {
                follow = null;
            }
            if (follow == null) {
                Toast.makeText(activity, R.string.offline_follow_enable_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            OfflineFollowScheduler.sync(activity.getApplicationContext());
            Toast.makeText(activity, R.string.offline_follow_enabled_toast, Toast.LENGTH_SHORT).show();
            if (onChanged != null) onChanged.run();
            dialog.dismiss();
        });
        dialog.show();
    }
}
