package com.fongmi.download;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.media3.exoplayer.offline.Download;

/**
 * Trampoline used by follow-update notification intents. It resolves only the opaque reminder id
 * from the intent, re-reads durable state after process restarts, and opens either the exact
 * completed offline episode or the mobile host's online episode. It never routes to Downloads.
 */
public final class FollowReminderActivity extends Activity {

    static final String ACTION_OPEN_FOLLOW_REMINDER =
            "com.fongmi.download.action.OPEN_FOLLOW_REMINDER";
    static final String EXTRA_REMINDER_ID = "follow_reminder_id";

    static Intent notificationIntent(Context context, String reminderId) {
        Intent intent = new Intent(context, FollowReminderActivity.class)
                .setAction(ACTION_OPEN_FOLLOW_REMINDER)
                .addFlags(FollowReminderTaskBoundary.NOTIFICATION_FLAGS);
        String id = reminderId == null ? "" : reminderId.trim();
        if (!id.isEmpty()) intent.putExtra(EXTRA_REMINDER_ID, id);
        return intent;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String id = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_REMINDER_ID);
        RouteResult result = routeInternal(this, id);
        if (result != RouteResult.ASYNC_ONLINE) {
            closeTrampoline(this, result == RouteResult.OPENED);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) {
            closeTrampoline(this, false);
            return;
        }
        setIntent(intent);
        RouteResult result = routeInternal(this, intent.getStringExtra(EXTRA_REMINDER_ID));
        if (result != RouteResult.ASYNC_ONLINE) {
            closeTrampoline(this, result == RouteResult.OPENED);
        }
    }

    /**
     * Closes only the notification trampoline. A successful route leaves the destination in the
     * same foreground task; a failed route removes the otherwise empty trampoline task so no blank
     * entry remains in recents.
     */
    public static void closeTrampoline(@Nullable Activity activity, boolean destinationStarted) {
        if (!(activity instanceof FollowReminderActivity)) return;
        if (!destinationStarted && activity.isTaskRoot()) activity.finishAndRemoveTask();
        else activity.finish();
    }

    /**
     * Opens one reminder from an already-visible host activity (for example the home prompt).
     * Routing is identical to a notification tap.
     */
    public static boolean open(@Nullable Activity activity, @Nullable String reminderId) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return false;
        return routeInternal(activity, reminderId) != RouteResult.FAILED;
    }

    private enum RouteResult { OPENED, ASYNC_ONLINE, FAILED }

    private static RouteResult routeInternal(Activity activity, @Nullable String reminderId) {
        String id = reminderId == null ? "" : reminderId.trim();
        if (id.isEmpty() || activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return RouteResult.FAILED;
        }
        OfflineFollowReminder reminder;
        try {
            reminder = new OfflineFollowReminderStore(activity).find(id);
        } catch (RuntimeException ignored) {
            reminder = null;
        }
        if (reminder == null) return RouteResult.FAILED;
        String completedId = null;
        boolean completedRemoved = false;
        try {
            OfflineDownloads downloads = OfflineDownloads.get(activity);
            completedRemoved = downloads.isRemoved(id);
            Download record = downloads.download(id);
            if (!completedRemoved && record != null && record.state == Download.STATE_COMPLETED) {
                completedId = id;
            }
        } catch (RuntimeException ignored) {
            // Offline availability is optional; fall back to the online route below.
        }
        String subscription = "";
        try {
            subscription = OfflineWiring.subscription();
        } catch (RuntimeException ignored) {
            // Missing host subscription fails online routing closed.
        }
        String fingerprint = subscription.isEmpty() ? "" : OfflineFollowStore.fingerprint(subscription);
        boolean hostAvailable = OfflineWiring.resolver() != null;
        OfflineFollowReminderRules.Route destination = OfflineFollowReminderRules.route(
                reminder, completedId, completedRemoved, hostAvailable, fingerprint);
        switch (destination) {
            case OFFLINE -> {
                OfflinePlayerActivity.start(activity, id);
                return RouteResult.OPENED;
            }
            case ONLINE -> {
                SourceResolver host = OfflineWiring.resolver();
                if (host != null && host.openFollowEpisode(activity, reminder.target())) {
                    return RouteResult.ASYNC_ONLINE;
                }
                showUnavailable(activity);
                return RouteResult.FAILED;
            }
            default -> {
                showUnavailable(activity);
                return RouteResult.FAILED;
            }
        }
    }

    /** User feedback for a changed source or missing host, safe to call on the main thread. */
    public static void showUnavailable(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Toast.makeText(activity, R.string.follow_reminder_source_unavailable,
                Toast.LENGTH_SHORT).show();
    }
}
