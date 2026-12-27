package com.fongmi.download;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;

/**
 * Posts background follow-update notifications. Delivery is per series newest episode, with a
 * stable per-episode notification id and PendingIntent. Posting clears only the system flag for
 * the represented entries; the in-app home flag stays untouched. Missing notification permission
 * leaves the entries pending instead of failing the check.
 */
public final class FollowReminderNotifier {

    static final String CHANNEL_ID = "offline_follow_updates";

    private FollowReminderNotifier() {
    }

    public static int notifyPending(@Nullable Context context) {
        if (context == null) return 0;
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        if (!canPost(app)) return 0;
        List<OfflineFollowReminder> pending;
        try {
            pending = new OfflineFollowReminderStore(app).pendingSystem();
        } catch (RuntimeException ignored) {
            return 0;
        }
        if (pending.isEmpty()) return 0;
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        if (manager == null) return 0;
        try {
            ensureChannel(app, manager);
        } catch (RuntimeException ignored) {
            // Channel creation is best effort; notify() below still reports permission failures.
        }
        int posted = 0;
        List<String> delivered = new ArrayList<>();
        for (OfflineFollowReminderRules.SeriesGroup group
                : OfflineFollowReminderRules.groupBySeries(pending)) {
            OfflineFollowReminder latest = group.latest();
            if (latest == null || !latest.hasId()) continue;
            String title = group.title().isEmpty()
                    ? app.getString(R.string.offline_follow_unknown_title) : group.title();
            String episode = latest.episodeName().isEmpty()
                    ? app.getString(R.string.offline_follow_unknown_title) : latest.episodeName();
            CharSequence contentText = group.count() > 1
                    ? app.getString(R.string.follow_reminder_notification_multi, episode, group.count())
                    : app.getString(R.string.follow_reminder_notification_single, episode);
            Intent intent = FollowReminderActivity.notificationIntent(app, latest.id());
            int requestCode = OfflineFollowReminderRules.pendingIntentRequestCode(latest.id());
            PendingIntent contentIntent = PendingIntent.getActivity(app, requestCode, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(app, CHANNEL_ID)
                    : new Notification.Builder(app);
            Notification notification = builder
                    .setSmallIcon(R.drawable.offline_ic_notification)
                    .setContentTitle(app.getString(R.string.follow_reminder_notification_title, title))
                    .setContentText(contentText)
                    .setAutoCancel(true)
                    .setContentIntent(contentIntent)
                    .build();
            try {
                manager.notify(OfflineFollowReminderRules.notificationId(latest.id()),
                        notification);
                posted++;
                for (OfflineFollowReminder item : group.episodes()) delivered.add(item.id());
            } catch (SecurityException | IllegalArgumentException ignored) {
                // Permission denied or a vendor policy refusal: keep the entries pending.
            }
        }
        if (!delivered.isEmpty()) {
            try {
                new OfflineFollowReminderStore(app).markSystemDelivered(delivered);
            } catch (RuntimeException ignored) {
                // The check result itself must still succeed.
            }
        }
        return posted;
    }

    private static boolean canPost(Context app) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true;
        return ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static void ensureChannel(Context app, NotificationManager manager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                app.getString(R.string.follow_reminder_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription(app.getString(R.string.follow_reminder_channel_description));
        manager.createNotificationChannel(channel);
    }
}
