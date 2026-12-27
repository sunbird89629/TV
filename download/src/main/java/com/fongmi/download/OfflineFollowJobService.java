package com.fongmi.download;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Background entry point for the periodic follow-update check. */
public final class OfflineFollowJobService extends JobService {

    @Override
    public boolean onStartJob(JobParameters params) {
        FollowReminderNotifier.notifyPending(this);
        OfflineFollowChecker.runDue(this, true, outcomes -> jobFinished(params, false));
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
