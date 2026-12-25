package com.fongmi.download;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionError;
import androidx.media3.session.SessionResult;
import androidx.media3.session.SessionCommands;

import com.fongmi.diagnostics.Diagnostics;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Background owner of the offline player.
 *
 * <p>Holding the {@link ExoPlayer} in a {@link MediaSessionService} lets downloaded episodes keep
 * playing while the screen is locked or the player activity is in the background. The session
 * exposes lock screen and notification controls, and the activity only connects as a
 * {@code MediaController} to observe and drive the same player.</p>
 *
 * <p>Playback stays strictly local: every playlist item is built from
 * {@link OfflineDownloads#playbackFactory} which only reads the download cache.</p>
 */
public final class OfflinePlaybackService extends MediaSessionService {

    static final String COMMAND_PLAY_ACTION = "com.fongmi.download.action.PLAY_OFFLINE";
    static final String COMMAND_SAVE_ACTION = "com.fongmi.download.action.SAVE_OFFLINE_PROGRESS";
    static final String ARG_ID = "id";
    static final String ARG_POSITION = "position";
    static final String ARG_AUTOPLAY = "autoplay";
    static final String ARG_SPEED = "speed";
    static final long RESUME_SAVED = -1L;

    private static final String CHANNEL_ID = "offline_playback";
    private static final int NOTIFICATION_ID = 5904;
    private static final long CHECKPOINT_INTERVAL_MS = 5_000L;
    private static final float[] SPEEDS = {1f, 1.25f, 1.5f, 2f};
    private static final SessionCommand COMMAND_PLAY_OFFLINE = new SessionCommand(COMMAND_PLAY_ACTION, Bundle.EMPTY);
    private static final SessionCommand COMMAND_SAVE_OFFLINE = new SessionCommand(COMMAND_SAVE_ACTION, Bundle.EMPTY);

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "offline-playback-load");
        thread.setDaemon(true);
        return thread;
    });

    private OfflineDownloads downloads;
    private OfflineSeriesStore seriesStore;
    private ExoPlayer player;
    private MediaSession session;
    private int loadGeneration;
    private boolean released;
    private final Map<String, Long> playlistEpochs = new LinkedHashMap<>();
    private String durationItemId;
    private long knownDurationMs;
    private final Runnable checkpoint = new Runnable() {
        @Override
        public void run() {
            if (player == null || !player.isPlaying()) return;
            saveCurrentProgress();
            main.postDelayed(this, CHECKPOINT_INTERVAL_MS);
        }
    };

    private final MediaSession.Callback sessionCallback = new MediaSession.Callback() {
        @NonNull
        @Override
        public MediaSession.ConnectionResult onConnect(@NonNull MediaSession session, @NonNull MediaSession.ControllerInfo controller) {
            SessionCommands commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    .add(COMMAND_PLAY_OFFLINE)
                    .add(COMMAND_SAVE_OFFLINE)
                    .build();
            return new MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(commands)
                    .build();
        }

        @NonNull
        @Override
        public ListenableFuture<SessionResult> onCustomCommand(@NonNull MediaSession session,
                                                               @NonNull MediaSession.ControllerInfo controller,
                                                               @NonNull SessionCommand customCommand,
                                                               @NonNull Bundle args) {
            if (COMMAND_SAVE_ACTION.equals(customCommand.customAction)) {
                saveCurrentProgress();
                return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
            }
            if (!COMMAND_PLAY_OFFLINE.customAction.equals(customCommand.customAction)) {
                return MediaSession.Callback.super.onCustomCommand(session, controller, customCommand, args);
            }
            String id = args.getString(ARG_ID);
            if (id == null || id.isEmpty()) {
                return Futures.immediateFuture(new SessionResult(SessionError.ERROR_BAD_VALUE));
            }
            long position = args.getLong(ARG_POSITION, RESUME_SAVED);
            boolean autoplay = args.getBoolean(ARG_AUTOPLAY, true);
            float speed = normalizeSpeed(args.getFloat(ARG_SPEED, 1f));
            boolean accepted = playOffline(id, position, autoplay, speed);
            return Futures.immediateFuture(new SessionResult(
                    accepted ? SessionResult.RESULT_SUCCESS : SessionError.ERROR_UNKNOWN));
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        downloads = OfflineDownloads.get(this);
        seriesStore = new OfflineSeriesStore(this);
        player = new ExoPlayer.Builder(this)
                .setAudioAttributes(AudioAttributes.DEFAULT, true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build();
        player.setRepeatMode(Player.REPEAT_MODE_OFF);
        // Lock screen "previous" should move to the previous episode like the in-app control,
        // instead of restarting the current episode when it has played for more than 3 seconds.
        player.setMaxSeekToPreviousPositionMs(Long.MAX_VALUE);
        player.addListener(new Player.Listener() {
            @Override
            public void onPositionDiscontinuity(@NonNull Player.PositionInfo oldPosition,
                                                @NonNull Player.PositionInfo newPosition, int reason) {
                if (oldPosition.mediaItem == null || newPosition.mediaItem == null) return;
                String oldId = oldPosition.mediaItem.mediaId;
                boolean changed = !oldId.equals(newPosition.mediaItem.mediaId);
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION && changed) {
                    saveProgress(oldId, oldPosition.positionMs, durationFor(oldId), true);
                } else if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    if (changed) saveProgress(oldId, oldPosition.positionMs, durationFor(oldId), false);
                    else saveCurrentProgress(newPosition.positionMs == 0L);
                }
            }

            @Override
            public void onIsPlayingChanged(boolean playing) {
                main.removeCallbacks(checkpoint);
                if (playing) main.postDelayed(checkpoint, CHECKPOINT_INTERVAL_MS);
                else saveCurrentProgress();
            }

            @Override
            public void onEvents(@NonNull Player source, @NonNull Player.Events events) {
                if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)
                        || events.contains(Player.EVENT_TIMELINE_CHANGED)
                        || events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)) {
                    rememberDuration();
                }
                if (events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)
                        && source.getPlaybackState() == Player.STATE_ENDED) saveCurrentProgress();
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                reportPlayerError(error);
            }
        });
        session = new MediaSession.Builder(this, player)
                .setId("offline-playback")
                .setSessionActivity(openPlayerIntent())
                .setCallback(sessionCallback)
                .build();
        setupNotification();
    }

    @Nullable
    @Override
    public MediaSession onGetSession(@NonNull MediaSession.ControllerInfo controllerInfo) {
        return session;
    }

    private PendingIntent openPlayerIntent() {
        Intent intent = new Intent(this, OfflinePlayerActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void setupNotification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.offline_player_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(getString(R.string.offline_player_channel_description));
            manager.createNotificationChannel(channel);
        }
        DefaultMediaNotificationProvider provider = new DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(CHANNEL_ID)
                .setChannelName(R.string.offline_player_channel_name)
                .setNotificationId(NOTIFICATION_ID)
                .build();
        provider.setSmallIcon(R.drawable.offline_ic_notification);
        setMediaNotificationProvider(provider);
    }

    /**
     * Starts or switches offline playback. Returns false only when the request could not be
     * accepted; asynchronous load failures are reported through the session error callback.
     */
    private boolean playOffline(String id, long positionMs, boolean autoplay, float speed) {
        if (released || id == null || id.isEmpty() || downloads.isRemoved(id)) return false;
        final int generation = ++loadGeneration;
        int existing = findPlaylistIndex(id);
        if (existing >= 0 && isCurrentDownload(id)) {
            boolean current = existing == player.getCurrentMediaItemIndex();
            int state = player.getPlaybackState();
            if (current && state != Player.STATE_IDLE && state != Player.STATE_ENDED) {
                if (autoplay) player.play();
                else player.pause();
            } else {
                player.seekTo(existing, startPosition(id, positionMs));
                player.setPlayWhenReady(autoplay);
                if (state == Player.STATE_IDLE) player.prepare();
            }
            return true;
        }
        final long epoch = OfflineDownloads.removalEpoch(id);
        try {
            loader.execute(() -> loadRecord(generation, id, epoch, positionMs, autoplay, speed));
        } catch (RejectedExecutionException ignored) {
            return false;
        }
        return true;
    }

    private int findPlaylistIndex(String id) {
        for (int i = 0; i < player.getMediaItemCount(); i++) {
            MediaItem item = player.getMediaItemAt(i);
            if (item != null && id.equals(item.mediaId)) return i;
        }
        return -1;
    }

    private void loadRecord(int generation, String id, long epoch, long positionMs, boolean autoplay, float speed) {
        Download record = null;
        Throwable loadError = null;
        try {
            record = downloads.manager().getDownloadIndex().getDownload(id);
        } catch (Exception error) {
            // Treated as a missing record below, but keep the failure for diagnostics.
            loadError = error;
        }
        Download loaded = record;
        Throwable error = loadError;
        main.post(() -> {
            if (released || generation != loadGeneration) return;
            if (loaded == null) {
                sendError(id, error != null ? "record_lookup_failed" : "record_missing", error);
                return;
            }
            if (loaded.state != Download.STATE_COMPLETED || downloads.isRemoved(id)
                    || OfflineDownloads.removalChanged(id, epoch)) {
                sendError(id, "record_not_completed", null);
                return;
            }
            try {
                applyRecord(loaded, positionMs, autoplay, speed);
            } catch (RuntimeException failure) {
                sendError(id, "apply_failed", failure);
            }
        });
    }

    private void applyRecord(Download record, long positionMs, boolean autoplay, float speed) {
        OfflinePlayerQueue.Queue queue = OfflinePlayerQueue.load(downloads, seriesStore, record);
        if (queue == null) {
            sendError(record.request.id, "queue_unavailable", null);
            return;
        }
        int requestedEntry = queue.indexOf(record.request.id);
        List<Integer> playable = OfflinePlayerQueue.playableIndices(queue);
        List<MediaSource> sources = new ArrayList<>();
        Map<String, Long> epochs = new LinkedHashMap<>();
        int startIndex = -1;
        for (int entryIndex : playable) {
            OfflinePlayerQueue.Entry entry = queue.entries.get(entryIndex);
            Download episode = downloads.download(entry.id);
            if (episode == null || episode.state != Download.STATE_COMPLETED) continue;
            MediaMetadata metadata = new MediaMetadata.Builder()
                    .setTitle(OfflinePlayerQueue.entryDisplayTitle(queue, entryIndex))
                    .setArtist(getString(R.string.offline_player_notification_artist))
                    .build();
            MediaItem item = episode.request.toMediaItem(new MediaItem.Builder().setMediaMetadata(metadata));
            sources.add(new DefaultMediaSourceFactory(downloads.playbackFactory(episode.request))
                    .createMediaSource(item));
            epochs.put(entry.id, OfflineDownloads.removalEpoch(entry.id));
            if (entryIndex == requestedEntry) startIndex = sources.size() - 1;
        }
        if (sources.isEmpty() || startIndex < 0) {
            sendError(record.request.id, "playlist_unavailable", null);
            return;
        }
        saveCurrentProgress();
        playlistEpochs.clear();
        playlistEpochs.putAll(epochs);
        durationItemId = null;
        knownDurationMs = 0L;
        player.setMediaSources(sources, startIndex, startPosition(record.request.id, positionMs));
        player.setPlaybackSpeed(normalizeSpeed(speed));
        player.setPlayWhenReady(autoplay);
        player.prepare();
    }

    private long startPosition(String id, long requestedPosition) {
        return requestedPosition == RESUME_SAVED ? downloads.watchHistory().resumePosition(id)
                : Math.max(0L, requestedPosition);
    }

    private boolean isCurrentDownload(String id) {
        Long epoch = playlistEpochs.get(id);
        return epoch != null && !OfflineDownloads.removalChanged(id, epoch) && !downloads.isRemoved(id);
    }

    private void rememberDuration() {
        MediaItem current = player.getCurrentMediaItem();
        if (current == null) return;
        if (!current.mediaId.equals(durationItemId)) {
            durationItemId = current.mediaId;
            knownDurationMs = 0L;
        }
        long duration = player.getDuration();
        if (duration > 0) knownDurationMs = duration;
    }

    private long durationFor(String id) {
        return id.equals(durationItemId) ? knownDurationMs : 0L;
    }

    private void saveCurrentProgress() {
        saveCurrentProgress(false);
    }

    private void saveCurrentProgress(boolean seekToStart) {
        if (player == null || player.getPlaybackState() == Player.STATE_IDLE) return;
        MediaItem item = player.getCurrentMediaItem();
        if (item == null) return;
        if (isCurrentDownload(item.mediaId)) {
            downloads.watchHistory().save(item.mediaId, player.getCurrentPosition(), player.getDuration(),
                    player.getPlaybackState() == Player.STATE_ENDED, seekToStart);
        }
    }

    private void saveProgress(String id, long position, long duration, boolean finished) {
        if (isCurrentDownload(id)) downloads.watchHistory().save(id, position, duration, finished, false);
    }

    private void sendError(String id, String reason, @Nullable Throwable error) {
        try {
            Map<String, String> details = new LinkedHashMap<>();
            details.put("id", id == null ? "" : id);
            details.put("reason", reason == null ? "" : reason);
            Diagnostics.record(Diagnostics.CATEGORY_PLAYER, "offline.playback.load_failed",
                    "Offline playback load failed: " + reason, error, details);
        } catch (Throwable ignored) {
        }
        if (session == null) return;
        session.sendError(new SessionError(SessionError.ERROR_UNKNOWN, "Cannot play offline download"));
    }

    private void reportPlayerError(PlaybackException error) {
        try {
            String mediaId = "";
            long position = 0L;
            if (player != null) {
                MediaItem current = player.getCurrentMediaItem();
                if (current != null && current.mediaId != null) mediaId = current.mediaId;
                position = Math.max(0L, player.getCurrentPosition());
            }
            Map<String, String> details = new LinkedHashMap<>();
            details.put("mediaId", mediaId);
            details.put("positionMs", String.valueOf(position));
            details.put("errorCodeName", String.valueOf(error.getErrorCodeName()));
            details.put("errorCode", String.valueOf(error.errorCode));
            String message = error.getErrorCodeName();
            if (error.getMessage() != null && !error.getMessage().isEmpty()) message += ": " + error.getMessage();
            Diagnostics.record(Diagnostics.CATEGORY_PLAYER, "player.error", message, error, details);
        } catch (Throwable ignored) {
        }
    }

    private static float normalizeSpeed(float speed) {
        for (float candidate : SPEEDS) {
            if (Math.abs(candidate - speed) < 0.001f) return candidate;
        }
        return 1f;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (player != null) {
            saveCurrentProgress();
            player.stop();
            player.clearMediaItems();
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        saveCurrentProgress();
        released = true;
        loadGeneration++;
        main.removeCallbacksAndMessages(null);
        loader.shutdownNow();
        if (session != null) {
            session.release();
            session = null;
        }
        if (player != null) {
            player.release();
            player = null;
        }
        super.onDestroy();
    }
}
