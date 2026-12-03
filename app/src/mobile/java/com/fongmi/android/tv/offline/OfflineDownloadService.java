package com.fongmi.android.tv.offline;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Intent;

import androidx.annotation.Nullable;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.exoplayer.offline.DownloadManager;
import androidx.media3.exoplayer.offline.DownloadNotificationHelper;
import androidx.media3.exoplayer.offline.DownloadService;
import androidx.media3.exoplayer.scheduler.PlatformScheduler;
import androidx.media3.exoplayer.scheduler.Scheduler;

import com.fongmi.android.tv.R;

import java.util.List;

/**
 * Foreground owner of the media3 download manager.
 *
 * <p>The service uses a low-importance notification channel and lets media3 stop itself when the
 * manager is idle. The platform scheduler only participates on API levels where media3 uses it;
 * on newer versions the service remains in the foreground until the active downloads finish.</p>
 */
public class OfflineDownloadService extends DownloadService {

    static final String CHANNEL_ID = "offline_downloads";
    private static final int NOTIFICATION_ID = 5901;
    private static final int JOB_ID = 5902;

    private DownloadNotificationHelper notificationHelper;

    public OfflineDownloadService() {
        super(
                NOTIFICATION_ID,
                DEFAULT_FOREGROUND_NOTIFICATION_UPDATE_INTERVAL,
                CHANNEL_ID,
                R.string.offline_download_channel_name,
                R.string.offline_download_channel_description
        );
    }

    @Override
    protected DownloadManager getDownloadManager() {
        return OfflineDownloads.get(this).manager();
    }

    @Override
    protected Scheduler getScheduler() {
        return new PlatformScheduler(this, JOB_ID);
    }

    @Override
    protected Notification getForegroundNotification(List<Download> downloads, int notMetRequirements) {
        return helper().buildProgressNotification(
                this,
                R.drawable.ic_notification,
                contentIntent(),
                null,
                downloads,
                notMetRequirements
        );
    }

    private DownloadNotificationHelper helper() {
        if (notificationHelper == null) notificationHelper = new DownloadNotificationHelper(this, CHANNEL_ID);
        return notificationHelper;
    }

    @Nullable
    private PendingIntent contentIntent() {
        Intent launch = new Intent(this, DownloadListActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
