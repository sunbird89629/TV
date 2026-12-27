package com.fongmi.download;

import android.content.Intent;

/**
 * Task-boundary flags for the follow-reminder notification trampoline.
 *
 * <p>{@link FollowReminderActivity} has an isolated task affinity and an opaque theme, so the
 * notification creates or replaces its own normal foreground task instead of trying to launch
 * into an existing pinned PiP task. Destinations are launched from the visible trampoline without
 * NEW_TASK so they stay in that foreground task; adding NEW_TASK would match the app's default
 * affinity and could resolve back into the old pinned task.</p>
 */
public final class FollowReminderTaskBoundary {

    public static final int NOTIFICATION_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK
            | Intent.FLAG_ACTIVITY_CLEAR_TOP
            | Intent.FLAG_ACTIVITY_SINGLE_TOP
            | Intent.FLAG_ACTIVITY_CLEAR_TASK;

    public static final int DESTINATION_FLAGS = 0;

    private FollowReminderTaskBoundary() {
    }
}
