package com.fongmi.download;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.exoplayer.offline.DownloadManager;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Manage bottom sheet: status, one automatic check on open, inline outcome and cancel/close.
 * Closing the sheet only detaches this sheet's shared-check subscription; follow state, periodic
 * checking and already queued downloads are untouched.
 */
public final class FollowManageDialog {

    private FollowManageDialog() {
    }

    public static void show(Activity activity, @Nullable String followId, @Nullable Runnable onChanged) {
        if (activity == null || followId == null || followId.trim().isEmpty()) return;
        if (activity.isFinishing() || activity.isDestroyed()) return;
        new Session(activity, followId.trim(), onChanged).start();
    }

    private static final class Session {

        private final Activity activity;
        private final Context themed;
        private final String followId;
        @Nullable
        private final Runnable onChanged;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final ExecutorService reader = Executors.newSingleThreadExecutor();

        private OfflineFollowStore store;
        @Nullable
        private OfflineSeriesStore series;
        @Nullable
        private OfflineDownloads downloads;
        private BottomSheetDialog dialog;

        private TextView subtitle;
        private TextView badge;
        private TextView statusTitle;
        private TextView statusMeta;
        private View checkState;
        private ProgressBar progress;
        private TextView checkMessage;
        private TextView cancel;
        private TextView close;

        private boolean autoCheckStarted;
        private boolean closed;
        private boolean outcomeReceived;
        @Nullable
        private OfflineFollowChecker.Handle checkHandle;

        private final OfflineFollowStore.Listener followListener = this::refresh;
        private final DownloadManager.Listener downloadListener = new DownloadManager.Listener() {
            @Override
            public void onDownloadChanged(DownloadManager manager, Download download, @Nullable Exception error) {
                refreshStatusAsync();
            }

            @Override
            public void onDownloadRemoved(DownloadManager manager, Download download) {
                refreshStatusAsync();
            }
        };

        Session(Activity activity, String followId, @Nullable Runnable onChanged) {
            this.activity = activity;
            this.themed = new ContextThemeWrapper(activity, R.style.Theme_FongMi_Downloads);
            this.followId = followId;
            this.onChanged = onChanged;
        }

        void start() {
            try {
                store = new OfflineFollowStore(activity.getApplicationContext());
                if (store.find(followId) == null) return;
            } catch (RuntimeException error) {
                return;
            }
            try {
                series = new OfflineSeriesStore(activity.getApplicationContext());
            } catch (RuntimeException ignored) {
                series = null;
            }
            try {
                downloads = OfflineDownloads.get(activity.getApplicationContext());
            } catch (RuntimeException ignored) {
                downloads = null;
            }
            dialog = new BottomSheetDialog(themed);
            View root = LayoutInflater.from(themed).inflate(R.layout.dialog_follow_manage, null);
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
            bind(root);
            bindInsets(root);
            dialog.setOnDismissListener(d -> cleanup());
            dialog.show();
            store.addListener(followListener);
            if (downloads != null) downloads.manager().addListener(downloadListener);
            refresh();
            beginAutoCheck();
        }

        private void bind(View root) {
            subtitle = root.findViewById(R.id.follow_manage_subtitle);
            badge = root.findViewById(R.id.follow_manage_badge);
            statusTitle = root.findViewById(R.id.follow_manage_status_title);
            statusMeta = root.findViewById(R.id.follow_manage_status_meta);
            checkState = root.findViewById(R.id.follow_manage_check_state);
            progress = root.findViewById(R.id.follow_manage_progress);
            checkMessage = root.findViewById(R.id.follow_manage_check_message);
            cancel = root.findViewById(R.id.follow_manage_cancel);
            close = root.findViewById(R.id.follow_manage_close);

            cancel.setOnClickListener(view -> confirmCancel());
            close.setOnClickListener(view -> closeNow());
        }

        private void bindInsets(View root) {
            int baseBottom = root.getPaddingBottom();
            ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
                int bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
                view.setPadding(view.getPaddingLeft(), view.getPaddingTop(), view.getPaddingRight(),
                        baseBottom + bottom);
                return insets;
            });
            ViewCompat.requestApplyInsets(root);
        }

        private void refresh() {
            if (closed) return;
            OfflineFollowStore.Follow follow = store == null ? null : store.find(followId);
            if (follow == null) {
                if (dialog != null && dialog.isShowing()) dialog.dismiss();
                return;
            }
            subtitle.setText(OfflineFollowUi.subtitle(activity, follow.title(), follow.latestName(),
                    follow.lineLabel()));
            badge.setText(R.string.offline_follow_following);
            refreshStatusAsync();
        }

        private void beginAutoCheck() {
            if (autoCheckStarted || closed) return;
            autoCheckStarted = true;
            renderChecking();
            OfflineFollowChecker.Handle handle = OfflineFollowChecker.checkHandle(
                    activity.getApplicationContext(), followId, this::onCheckOutcome);
            if (handle == null) {
                if (!outcomeReceived && !closed) renderResult(R.string.offline_follow_manage_result_failed, true);
                return;
            }
            checkHandle = outcomeReceived ? null : handle;
            if (outcomeReceived) handle.cancel();
        }

        private void renderChecking() {
            if (checkState == null || closed) return;
            checkState.setVisibility(View.VISIBLE);
            progress.setVisibility(View.VISIBLE);
            checkMessage.setTextColor(ContextCompat.getColor(activity, R.color.offline_secondary));
            checkMessage.setText(R.string.offline_follow_manage_checking_new);
        }

        private void renderResult(int messageRes, boolean failure) {
            if (checkState == null || closed) return;
            checkState.setVisibility(View.VISIBLE);
            progress.setVisibility(View.GONE);
            checkMessage.setTextColor(ContextCompat.getColor(activity,
                    failure ? R.color.offline_red : R.color.offline_black));
            checkMessage.setText(messageRes);
        }

        private void onCheckOutcome(OfflineFollowChecker.Outcome outcome) {
            outcomeReceived = true;
            checkHandle = null;
            if (closed || dialog == null || !dialog.isShowing()) return;
            if (outcome.result() == OfflineFollowChecker.Result.NOT_FOLLOWING) {
                dialog.dismiss();
                return;
            }
            switch (outcome.result()) {
                case ADDED -> {
                    checkState.setVisibility(View.VISIBLE);
                    progress.setVisibility(View.GONE);
                    checkMessage.setTextColor(ContextCompat.getColor(activity, R.color.offline_black));
                    checkMessage.setText(activity.getString(R.string.offline_follow_manage_result_added,
                            Math.max(0, outcome.added())));
                }
                case UP_TO_DATE -> renderResult(R.string.offline_follow_manage_result_up_to_date, false);
                case FAILED -> renderResult(R.string.offline_follow_manage_result_failed, true);
                case ALREADY_CHECKING -> renderChecking();
                default -> {
                }
            }
            refresh();
            notifyChanged();
        }

        private void refreshStatusAsync() {
            if (closed) return;
            OfflineFollowStore.Follow snapshot = store == null ? null : store.find(followId);
            if (snapshot == null) {
                if (dialog != null && dialog.isShowing()) dialog.dismiss();
                return;
            }
            if (downloads == null) {
                updateStatus(snapshot, Map.of());
                return;
            }
            reader.execute(() -> {
                Map<String, Download> records = new HashMap<>();
                try {
                    androidx.media3.exoplayer.offline.DownloadIndex index =
                            downloads.manager().getDownloadIndex();
                    for (OfflineFollowStore.AddedEpisode added : snapshot.lastAdded()) {
                        try {
                            Download record = index.getDownload(added.id());
                            if (record != null) records.put(added.id(), record);
                        } catch (Exception ignored) {
                            // Missing record is treated as pending/failed via the series store.
                        }
                    }
                } catch (RuntimeException ignored) {
                    // Best effort.
                }
                main.post(() -> {
                    if (closed || dialog == null || !dialog.isShowing()) return;
                    OfflineFollowStore.Follow current = store.find(followId);
                    if (current != null) updateStatus(current, records);
                });
            });
        }

        private void updateStatus(OfflineFollowStore.Follow follow, Map<String, Download> records) {
            long now = System.currentTimeMillis();
            OfflineFollowRules.Status status = OfflineFollowUi.status(activity, follow, records, series);
            statusTitle.setText(OfflineFollowUi.statusTitle(activity, follow, status));
            statusTitle.setTextColor(ContextCompat.getColor(activity,
                    OfflineFollowUi.isFailure(status) ? R.color.offline_red : R.color.offline_black));
            statusMeta.setText(OfflineFollowUi.manageMeta(activity, follow, now));
        }

        private void closeNow() {
            cancelOwnCheck();
            closed = true;
            if (dialog != null && dialog.isShowing()) dialog.dismiss();
        }

        private void cancelOwnCheck() {
            OfflineFollowChecker.Handle handle = checkHandle;
            checkHandle = null;
            if (handle != null) handle.cancel();
        }

        private void confirmCancel() {
            OfflineFollowStore.Follow follow = store.find(followId);
            if (follow == null) return;
            String title = OfflineFollowUi.displayTitle(activity, follow.title());
            AlertDialog alert = new MaterialAlertDialogBuilder(themed)
                    .setTitle(R.string.offline_follow_cancel_title)
                    .setMessage(activity.getString(R.string.offline_follow_cancel_body, title))
                    .setNegativeButton(R.string.offline_follow_cancel_keep, null)
                    .setPositiveButton(R.string.offline_follow_cancel_follow, (d, which) -> {
                        if (store.remove(followId)) {
                            OfflineFollowScheduler.sync(activity.getApplicationContext());
                            Toast.makeText(activity,
                                    activity.getString(R.string.offline_follow_cancel_toast, title),
                                    Toast.LENGTH_SHORT).show();
                            notifyChanged();
                        }
                        if (dialog.isShowing()) dialog.dismiss();
                    })
                    .show();
            if (alert.getButton(AlertDialog.BUTTON_POSITIVE) != null) {
                alert.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(
                        ContextCompat.getColor(activity, R.color.offline_red));
            }
        }

        private void notifyChanged() {
            if (onChanged != null) onChanged.run();
        }

        private void cleanup() {
            closed = true;
            cancelOwnCheck();
            if (store != null) store.removeListener(followListener);
            if (downloads != null) {
                try {
                    downloads.manager().removeListener(downloadListener);
                } catch (RuntimeException ignored) {
                    // Manager already released.
                }
            }
            main.removeCallbacksAndMessages(null);
            reader.shutdownNow();
        }
    }
}
