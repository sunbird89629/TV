package com.fongmi.download;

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


import java.util.ArrayList;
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
    private static final int REQUEST_DOWNLOAD_CENTER = 5901;
    private static final int REQUEST_SERIES_EPISODES = 5902;
    private static final int REQUEST_VIDEO_DETAIL = 5903;

    private DownloadNotificationHelper notificationHelper;
    private OfflineSeriesStore seriesStore;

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
                R.drawable.offline_ic_notification,
                contentIntent(downloads),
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
    private PendingIntent contentIntent(List<Download> downloads) {
        List<String> ids = new ArrayList<>();
        if (downloads != null) {
            for (Download download : downloads) {
                if (download != null && download.request != null) ids.add(download.request.id);
            }
        }
        DownloadNotificationNavigation.Destination destination =
                DownloadNotificationNavigation.resolve(ids, this::groupIdFor);
        return pendingIntent(destination);
    }

    @Nullable
    private String groupIdFor(String downloadId) {
        if (seriesStore == null) seriesStore = new OfflineSeriesStore(this);
        return seriesStore.groupIdForEpisode(downloadId);
    }

    private PendingIntent pendingIntent(DownloadNotificationNavigation.Destination destination) {
        int requestCode;
        Intent launch;
        switch (destination.kind()) {
            case SERIES_EPISODES -> {
                requestCode = REQUEST_SERIES_EPISODES;
                launch = SeriesEpisodesActivity.notificationIntent(this, destination.id());
            }
            case VIDEO_DETAIL -> {
                requestCode = REQUEST_VIDEO_DETAIL;
                launch = VideoDetailActivity.notificationIntent(this, destination.id());
            }
            default -> {
                requestCode = REQUEST_DOWNLOAD_CENTER;
                launch = DownloadListActivity.notificationIntent(this);
            }
        }
        try {
            return activityPendingIntent(requestCode, launch);
        } catch (RuntimeException error) {
            return activityPendingIntent(REQUEST_DOWNLOAD_CENTER,
                    DownloadListActivity.notificationIntent(this));
        }
    }

    private PendingIntent activityPendingIntent(int requestCode, Intent launch) {
        return PendingIntent.getActivity(this, requestCode, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
