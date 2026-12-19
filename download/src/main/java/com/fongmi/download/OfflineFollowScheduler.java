package com.fongmi.download;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;

/**
 * Keeps the periodic follow-check job in sync with the global switch and the followed series.
 *
 * <p>Uses the platform {@link JobScheduler} with a persisted periodic job (15-minute tick, the
 * platform minimum), so checks survive app restarts and reboots without adding a dependency. Each
 * tick only checks follows that are due for their own 6/12/24-hour frequency.</p>
 */
public final class OfflineFollowScheduler {

    public static final int JOB_ID = 5903;
    private static final long PERIOD_MS = 15L * 60L * 1000L;

    private OfflineFollowScheduler() {
    }

    public static void sync(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        JobScheduler scheduler = app.getSystemService(JobScheduler.class);
        if (scheduler == null) return;
        if (!shouldSchedule(app)) {
            scheduler.cancel(JOB_ID);
            return;
        }
        try {
            if (scheduler.getPendingJob(JOB_ID) != null) return;
            JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(app, OfflineFollowJobService.class))
                    .setPeriodic(PERIOD_MS)
                    .setPersisted(true)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .build();
            scheduler.schedule(job);
        } catch (RuntimeException ignored) {
            // Scheduling is best effort; foreground screens also run due checks.
        }
    }

    private static boolean shouldSchedule(Context app) {
        try {
            if (!OfflineDownloadSettings.get(app).followAutoCheck()) return false;
            for (OfflineFollowStore.Follow follow : new OfflineFollowStore(app).list()) {
                if (follow.autoCheck()) return true;
            }
        } catch (RuntimeException ignored) {
            // Treat as nothing to schedule.
        }
        return false;
    }
}
