package com.fongmi.download;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionError;
import androidx.media3.session.SessionToken;
import androidx.media3.ui.PlayerView;

import com.fongmi.diagnostics.Diagnostics;
import com.google.android.material.color.MaterialColors;
import com.google.common.util.concurrent.ListenableFuture;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class OfflinePlayerActivity extends AppCompatActivity implements OfflineGestureLayer.Listener {

    private static final String EXTRA_ID = "download_id";
    static final String ACTION_OPEN_CURRENT_PLAYBACK = "com.fongmi.download.action.OPEN_CURRENT_PLAYBACK";
    private static final String POSITION = "position";
    private static final String PLAY_WHEN_READY = "play_when_ready";
    private static final String FULLSCREEN = "fullscreen";
    private static final String FULLSCREEN_PORTRAIT = "fullscreen_portrait";
    private static final String PREVIOUS_ORIENTATION = "previous_orientation";
    private static final String CURRENT_ID = "current_id";
    private static final String SPEED = "speed";
    private static final String RESUME_OFFLINE = "resume_offline";

    private static final long CONTROLS_HIDE_DELAY_MS = 5000L;
    private static final long ADJUST_HIDE_DELAY_MS = 800L;
    private static final long ADJUST_FADE_MS = 160L;
    private static final long TICK_MS = 250L;
    private static final long SKIP_STEP_MS = 10_000L;
    private static final float[] SPEEDS = {1f, 1.25f, 1.5f, 2f};
    private static final String[] SPEED_LABELS = {"1.0x", "1.25x", "1.5x", "2.0x"};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final TextView[] speedChips = new TextView[SPEEDS.length];

    private OfflineDownloads downloads;
    private OfflineSeriesStore seriesStore;
    private View root;
    private Toolbar toolbar;
    private PlayerView playerView;
    private OfflineGestureLayer gestureLayer;
    private OfflineSeekFeedbackView seekFeedback;
    private View adjustFeedback;
    private ImageView adjustFeedbackIcon;
    private TextView adjustFeedbackLabel;
    private ProgressBar adjustFeedbackProgress;
    private TextView holdSpeedFeedback;
    private TextView seekPreview;
    private AudioManager audioManager;
    private boolean adjustingBrightness;
    private float adjustInitialBrightness;
    private int adjustInitialVolume;
    private int adjustMaxVolume;
    private int adjustLastVolumeIndex;
    private float adjustLastBrightness;
    private int adjustFeedbackGeneration;
    private int adjustFeedbackShownPercent = -1;
    private int adjustFeedbackShownIcon;
    private boolean adjustFeedbackShownBrightness;

    private View controlsPortrait;
    private ImageButton portraitRewind;
    private ImageButton portraitPlay;
    private ImageButton portraitForward;
    private ImageButton portraitFullscreen;
    private OfflineSeekBar portraitSeekBar;
    private TextView portraitTime;

    private View controlsFullscreen;
    private ImageButton fullscreenCollapse;
    private ImageButton fullscreenCast;
    private ImageButton fullscreenSettings;
    private ImageButton fullscreenPrev;
    private ImageButton fullscreenPlay;
    private ImageButton fullscreenNext;
    private ImageButton fullscreenExit;
    private ImageButton fullscreenInfo;
    private View fullscreenEpisodes;
    private TextView fullscreenTitle;
    private TextView fullscreenSubtitle;
    private TextView fullscreenTime;
    private TextView fullscreenEpisodesMeta;
    private OfflineSeekBar fullscreenSeekBar;
    private View fullscreenSettingsPanel;

    private View episodePanel;
    private TextView episodePanelMeta;
    private ListView episodeList;
    private EpisodeAdapter episodeAdapter;

    private String currentId;
    private OfflinePlayerQueue.Queue queue;
    private MediaController player;
    @Nullable
    private ListenableFuture<MediaController> controllerFuture;
    @Nullable
    private Player.Listener activeListener;
    private int controllerGeneration;
    private boolean pendingPlayCommand;
    private boolean resumeSavedPosition;
    private long position;
    private long durationMs;
    private long bufferedMs;
    private boolean playWhenReady = true;
    private boolean fullscreen;
    private boolean fullscreenPortrait;
    private int previousOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    private int loadGeneration;
    private float currentSpeed = 1f;
    private final OfflineHoldSpeed holdSpeed = new OfflineHoldSpeed();
    private boolean applyingHoldSpeed;
    private boolean controlsVisible;
    private boolean ended;
    private boolean dragging;
    private long swipeStartMs = C.TIME_UNSET;
    private boolean swipeLandscape;
    private int swipeWidth;
    private boolean settingsOpen;
    private boolean episodesOpen;

    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            updateProgressFromPlayer();
            handler.postDelayed(this, TICK_MS);
        }
    };

    private final Runnable hideControlsRunnable = () -> {
        if (!controlsVisible || episodesOpen || settingsOpen || dragging || ended) return;
        if (player == null || !player.isPlaying()) return;
        hideControls();
    };

    private final Runnable hideAdjustFeedbackRunnable = () -> {
        final int generation = ++adjustFeedbackGeneration;
        adjustFeedback.animate()
                .alpha(0f)
                .setDuration(ADJUST_FADE_MS)
                .withEndAction(() -> {
                    if (generation != adjustFeedbackGeneration) return;
                    adjustFeedback.setVisibility(View.GONE);
                    adjustFeedback.setAlpha(1f);
                })
                .start();
    };

    public static void start(Context context, String id) {
        context.startActivity(new Intent(context, OfflinePlayerActivity.class).putExtra(EXTRA_ID, id));
    }

    static Intent openCurrentIntent(Context context) {
        return new Intent(context, OfflinePlayerActivity.class)
                .setAction(ACTION_OPEN_CURRENT_PLAYBACK)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_offline_player);
        root = findViewById(R.id.offline_player_root);
        setWindowInsets();
        ViewCompat.requestApplyInsets(root);
        toolbar = findViewById(R.id.download_toolbar);
        toolbar.setTitle(R.string.downloads_action_play);
        toolbar.setNavigationIcon(R.drawable.offline_ic_back);
        tintNavigationIcon(toolbar);
        toolbar.setNavigationContentDescription(R.string.downloads_back);
        toolbar.setNavigationOnClickListener(view -> finish());
        playerView = findViewById(R.id.offline_player);
        gestureLayer = findViewById(R.id.player_gesture);
        seekFeedback = findViewById(R.id.player_seek_feedback);
        adjustFeedback = findViewById(R.id.player_adjust_feedback);
        adjustFeedbackIcon = findViewById(R.id.adjust_feedback_icon);
        adjustFeedbackLabel = findViewById(R.id.adjust_feedback_label);
        adjustFeedbackProgress = findViewById(R.id.adjust_feedback_progress);
        holdSpeedFeedback = findViewById(R.id.player_hold_speed_feedback);
        seekPreview = findViewById(R.id.player_seek_preview);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        bindPortraitControls();
        bindFullscreenControls();
        bindEpisodePanel();
        if (state != null) {
            currentId = state.getString(CURRENT_ID);
            position = state.getLong(POSITION);
            playWhenReady = state.getBoolean(PLAY_WHEN_READY, true);
            fullscreen = state.getBoolean(FULLSCREEN);
            fullscreenPortrait = state.getBoolean(FULLSCREEN_PORTRAIT);
            previousOrientation = state.getInt(PREVIOUS_ORIENTATION, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            currentSpeed = normalizeSpeed(state.getFloat(SPEED, 1f));
            pendingPlayCommand = currentId != null;
            resumeSavedPosition = state.getBoolean(RESUME_OFFLINE);
        } else {
            currentId = getIntent().getStringExtra(EXTRA_ID);
            pendingPlayCommand = currentId != null;
            resumeSavedPosition = pendingPlayCommand;
        }
        gestureLayer.setListener(this);
        updateSpeedSelection();
        updateProgressUi(0);
        if (fullscreen) {
            applyFullscreen();
            setRequestedOrientation(enterFullscreenOrientation(fullscreenPortrait));
        } else {
            root.setBackgroundColor(Color.TRANSPARENT);
            updateControlsVisibility();
        }
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (episodesOpen) {
                    closeEpisodes();
                } else if (settingsOpen) {
                    closeSettings();
                } else if (fullscreen) {
                    setFullscreen(false);
                } else {
                    finish();
                }
            }
        });
    }

    private void bindPortraitControls() {
        controlsPortrait = findViewById(R.id.controls_portrait);
        portraitRewind = findViewById(R.id.portrait_rewind);
        portraitPlay = findViewById(R.id.portrait_play);
        portraitForward = findViewById(R.id.portrait_forward);
        portraitFullscreen = findViewById(R.id.portrait_fullscreen);
        portraitSeekBar = findViewById(R.id.portrait_seekbar);
        portraitTime = findViewById(R.id.portrait_time);
        portraitRewind.setOnClickListener(view -> skipBy(-SKIP_STEP_MS));
        portraitForward.setOnClickListener(view -> skipBy(SKIP_STEP_MS));
        portraitPlay.setOnClickListener(view -> togglePlayback());
        portraitFullscreen.setOnClickListener(view -> setFullscreen(true));
        portraitSeekBar.setListener(scrubListener);
    }

    private void bindFullscreenControls() {
        controlsFullscreen = findViewById(R.id.controls_fullscreen);
        fullscreenCollapse = findViewById(R.id.fullscreen_collapse);
        fullscreenCast = findViewById(R.id.fullscreen_cast);
        fullscreenSettings = findViewById(R.id.fullscreen_settings);
        fullscreenPrev = findViewById(R.id.fullscreen_prev);
        fullscreenPlay = findViewById(R.id.fullscreen_play);
        fullscreenNext = findViewById(R.id.fullscreen_next);
        fullscreenExit = findViewById(R.id.fullscreen_exit);
        fullscreenInfo = findViewById(R.id.fullscreen_info);
        fullscreenEpisodes = findViewById(R.id.fullscreen_episodes);
        fullscreenTitle = findViewById(R.id.fullscreen_title);
        fullscreenSubtitle = findViewById(R.id.fullscreen_subtitle);
        fullscreenTime = findViewById(R.id.fullscreen_time);
        fullscreenEpisodesMeta = findViewById(R.id.fullscreen_episodes_meta);
        fullscreenSeekBar = findViewById(R.id.fullscreen_seekbar);
        fullscreenSettingsPanel = findViewById(R.id.fullscreen_settings_panel);
        speedChips[0] = findViewById(R.id.fullscreen_speed_10);
        speedChips[1] = findViewById(R.id.fullscreen_speed_125);
        speedChips[2] = findViewById(R.id.fullscreen_speed_15);
        speedChips[3] = findViewById(R.id.fullscreen_speed_20);
        fullscreenCollapse.setOnClickListener(view -> setFullscreen(false));
        fullscreenExit.setOnClickListener(view -> setFullscreen(false));
        fullscreenCast.setOnClickListener(view -> Toast.makeText(this,
                R.string.offline_player_cast_unsupported, Toast.LENGTH_SHORT).show());
        fullscreenSettings.setOnClickListener(view -> toggleSettings());
        fullscreenPrev.setOnClickListener(view -> playPrevious());
        fullscreenNext.setOnClickListener(view -> playNext());
        fullscreenPlay.setOnClickListener(view -> togglePlayback());
        fullscreenInfo.setOnClickListener(view -> Toast.makeText(this,
                getString(R.string.offline_player_info, formatTime(durationMs)), Toast.LENGTH_SHORT).show());
        fullscreenEpisodes.setOnClickListener(view -> toggleEpisodes());
        fullscreenSeekBar.setListener(scrubListener);
        int progressColor = ContextCompat.getColor(this, R.color.offline_player_progress);
        fullscreenSeekBar.setColors(0x40FFFFFF, 0x73FFFFFF, progressColor, progressColor);
        for (int i = 0; i < speedChips.length; i++) {
            final float speed = SPEEDS[i];
            final String label = SPEED_LABELS[i];
            speedChips[i].setOnClickListener(view -> selectSpeed(speed, label));
        }
    }

    private void bindEpisodePanel() {
        episodePanel = findViewById(R.id.player_episode_panel);
        episodePanelMeta = findViewById(R.id.episode_panel_meta);
        episodeList = findViewById(R.id.episode_panel_list);
        episodeAdapter = new EpisodeAdapter();
        episodeList.setAdapter(episodeAdapter);
        episodeList.setSelector(android.R.color.transparent);
        episodeList.setOnItemClickListener((parent, view, index, id) -> {
            if (queue == null || index < 0 || index >= queue.total()) return;
            OfflinePlayerQueue.Entry entry = queue.entries.get(index);
            if (entry.playable()) switchEpisode(index);
        });
        findViewById(R.id.episode_panel_close).setOnClickListener(view -> closeEpisodes());
    }

    private final OfflineSeekBar.Listener scrubListener = new OfflineSeekBar.Listener() {
        @Override
        public void onScrubStart() {
            stopHoldSpeed();
            dragging = true;
            cancelHide();
        }

        @Override
        public void onScrub(long positionMs) {
            position = positionMs;
            updateTimeTexts(positionMs);
        }

        @Override
        public void onScrubEnd(long positionMs) {
            finishScrub(positionMs, true);
        }
    };

    private void finishScrub(long targetMs, boolean commit) {
        dragging = false;
        position = targetMs;
        if (commit && player != null) {
            ended = false;
            player.seekTo(targetMs);
        }
        updateProgressFromPlayer();
        updatePlaybackUi();
        scheduleHide();
    }

    /** The orientation a fullscreen request should ask for, given the current video shape. */
    private static int enterFullscreenOrientation(boolean portraitVideo) {
        if (portraitVideo) return ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT;
        return ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
    }

    /** Restores the pre-fullscreen orientation, falling back to portrait for unspecified states. */
    private static int exitFullscreenOrientation(int previous) {
        if (previous == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                || previous == ActivityInfo.SCREEN_ORIENTATION_USER) {
            return ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        }
        return previous;
    }

    /** Hides the system bars and lets a swipe reveal them temporarily. */
    private void hideSystemUi() {
        WindowInsetsControllerCompat insets = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        insets.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        insets.hide(WindowInsetsCompat.Type.systemBars());
    }

    private void showSystemUi() {
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView()).show(WindowInsetsCompat.Type.systemBars());
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
    }

    /**
     * Keep clear of the system bars and the display cutout in normal mode.
     * Keep clear of only the display cutout in fullscreen.
     */
    private void setWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            int types = fullscreen
                    ? WindowInsetsCompat.Type.displayCutout()
                    : WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout();
            Insets safe = insets.getInsets(types);
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
    }

    /**
     * The back arrow is a vector with a hard-coded white tint and this theme is DayNight. Tint
     * the drawable itself so light mode gets an on-surface arrow, matching DownloadListActivity.
     */
    private void tintNavigationIcon(Toolbar toolbar) {
        Drawable icon = toolbar.getNavigationIcon();
        if (icon == null) return;
        Drawable tinted = icon.mutate();
        tinted.setTint(MaterialColors.getColor(toolbar, com.google.android.material.R.attr.colorOnSurface));
        toolbar.setNavigationIcon(tinted);
    }

    @Override
    protected void onStart() {
        super.onStart();
        try {
            if (downloads == null) downloads = OfflineDownloads.get(this);
            if (seriesStore == null) seriesStore = new OfflineSeriesStore(this);
        } catch (RuntimeException error) {
            reportSessionFailure("init_failed", error);
            showError();
            return;
        }
        handler.removeCallbacks(progressTicker);
        handler.post(progressTicker);
        if (currentId != null && queue == null) {
            loadRecord(currentId, position, playWhenReady);
        }
        connectController();
    }

    private void loadRecord(String id, long startPosition, boolean autoPlay) {
        final OfflineDownloads activeDownloads = downloads;
        final int generation = ++loadGeneration;
        handler.removeCallbacks(hideControlsRunnable);
        reader.execute(() -> {
            Download ready = null;
            Throwable lookupError = null;
            try {
                ready = activeDownloads.manager().getDownloadIndex().getDownload(id);
            } catch (IOException | RuntimeException error) {
                // The same error applies when the index or record is unavailable.
                lookupError = error;
            }
            Download record = ready;
            Throwable error = lookupError;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || generation != loadGeneration) return;
                if (record == null || record.state != Download.STATE_COMPLETED) {
                    String reason = record == null
                            ? (error != null ? "record_lookup_failed" : "record_missing")
                            : "record_not_completed";
                    reportLoadFailure(id, reason, error);
                    showError();
                } else {
                    onRecordLoaded(record, startPosition, autoPlay);
                }
            });
        });
    }

    private void onRecordLoaded(Download record, long startPosition, boolean autoPlay) {
        currentId = record.request.id;
        queue = OfflinePlayerQueue.load(downloads, seriesStore, record);
        if (queue == null) {
            reportLoadFailure(record.request.id, "queue_unavailable", null);
            showError();
            return;
        }
        if (player == null) {
            position = Math.max(0, startPosition);
            playWhenReady = autoPlay;
            durationMs = 0;
            bufferedMs = 0;
            ended = false;
        } else {
            MediaItem item = player.getCurrentMediaItem();
            if (item != null && item.mediaId != null) {
                int index = queue.indexOf(item.mediaId);
                if (index >= 0) {
                    currentId = item.mediaId;
                    queue = queue.withCurrent(index);
                }
            }
            ended = player.getPlaybackState() == Player.STATE_ENDED;
            updateProgressFromPlayer();
        }
        applyQueueUi();
        updatePlaybackUi();
        showControls();
    }

    private void connectController() {
        if (player != null || controllerFuture != null) return;
        final int generation = ++controllerGeneration;
        SessionToken token = new SessionToken(this, new ComponentName(this, OfflinePlaybackService.class));
        ListenableFuture<MediaController> future = new MediaController.Builder(this, token)
                .setListener(new MediaController.Listener() {
                    @Override
                    public void onError(@NonNull MediaController controller, @NonNull SessionError error) {
                        if (controller != player) return;
                        stopHoldSpeed();
                        reportSessionError(error);
                        showError();
                    }
                })
                .buildAsync();
        controllerFuture = future;
        future.addListener(() -> {
            if (generation != controllerGeneration) return;
            controllerFuture = null;
            MediaController connected;
            try {
                connected = future.get();
            } catch (Exception error) {
                if (!isFinishing() && !isDestroyed()) {
                    reportSessionFailure("controller_connect_failed", error);
                    showError();
                }
                return;
            }
            if (isFinishing() || isDestroyed()) {
                connected.release();
                return;
            }
            attachController(connected);
        }, ContextCompat.getMainExecutor(this));
    }

    private void attachController(MediaController connected) {
        player = connected;
        playerView.setPlayer(connected);
        if (fullscreen) hideSystemUi();
        activeListener = createPlayerListener(connected);
        connected.addListener(activeListener);
        if (pendingPlayCommand && currentId != null) {
            pendingPlayCommand = false;
            sendPendingPlayCommand();
            syncSpeedFromController(connected);
            showControls();
            return;
        }
        if (currentId == null) {
            MediaItem item = connected.getCurrentMediaItem();
            if (item == null || item.mediaId == null || item.mediaId.isEmpty()) {
                reportSessionFailure("no_current_item", null);
                showError();
                return;
            }
            currentId = item.mediaId;
            queue = null;
            position = Math.max(0, connected.getCurrentPosition());
            playWhenReady = connected.getPlayWhenReady();
            loadRecord(currentId, position, playWhenReady);
        }
        syncSpeedFromController(connected);
        if (queue != null) syncQueueFromController(connected);
        updateProgressFromPlayer();
        updatePlaybackUi();
        showControls();
    }

    private Player.Listener createPlayerListener(final MediaController source) {
        return new Player.Listener() {
            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                if (player != source) return;
                stopHoldSpeed();
                showError();
            }

            @Override
            public void onVideoSizeChanged(@NonNull VideoSize size) {
                if (player != source || !fullscreen || size.width <= 0 || size.height <= 0) return;
                boolean portrait = size.height > size.width;
                if (portrait == fullscreenPortrait) return;
                fullscreenPortrait = portrait;
                setRequestedOrientation(enterFullscreenOrientation(portrait));
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (player != source) return;
                if (playbackState == Player.STATE_ENDED) {
                    stopHoldSpeed();
                    ended = true;
                    playWhenReady = false;
                    controlsVisible = true;
                    cancelHide();
                } else if (playbackState == Player.STATE_IDLE) {
                    stopHoldSpeed();
                } else if (playbackState == Player.STATE_READY) {
                    ended = false;
                    if (source.getPlayWhenReady()) scheduleHide();
                }
                updatePlaybackUi();
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                if (player != source) return;
                if (isPlaying) {
                    ended = false;
                    playWhenReady = true;
                    scheduleHide();
                } else {
                    stopHoldSpeed();
                    cancelHide();
                }
                updatePlaybackUi();
            }

            @Override
            public void onMediaItemTransition(@Nullable MediaItem mediaItem, int reason) {
                if (player != source) return;
                stopHoldSpeed();
                onPlaybackItemChanged(mediaItem);
            }

            @Override
            public void onPlaybackParametersChanged(@NonNull PlaybackParameters parameters) {
                if (player != source) return;
                syncSpeed(parameters.speed);
            }
        };
    }

    private void onPlaybackItemChanged(@Nullable MediaItem item) {
        if (item == null || item.mediaId == null) return;
        boolean changed = !item.mediaId.equals(currentId);
        currentId = item.mediaId;
        if (queue != null) {
            int index = queue.indexOf(currentId);
            if (index >= 0 && index != queue.currentIndex) {
                queue = queue.withCurrent(index);
                applyQueueUi();
            }
        }
        if (changed) {
            if (swipeStartMs != C.TIME_UNSET) gestureLayer.cancelAll();
            position = 0;
            durationMs = 0;
            bufferedMs = 0;
            ended = false;
        }
        if (player != null) {
            updateProgressFromPlayer();
            updatePlaybackUi();
        }
    }

    private void syncSpeedFromController(@NonNull MediaController connected) {
        syncSpeed(connected.getPlaybackParameters().speed);
        if (holdSpeed.isRestorePending()) {
            holdSpeed.reset();
            connected.setPlaybackSpeed(currentSpeed);
        }
    }

    private void syncSpeed(float speed) {
        if (applyingHoldSpeed) return;
        float normalized = normalizeSpeed(speed);
        if (!holdSpeed.shouldSync(normalized)) return;
        if (Math.abs(normalized - currentSpeed) < 0.001f) return;
        currentSpeed = normalized;
        updateSpeedSelection();
    }

    private void syncQueueFromController(@NonNull MediaController connected) {
        if (queue == null) return;
        MediaItem item = connected.getCurrentMediaItem();
        if (item == null || item.mediaId == null) return;
        int index = queue.indexOf(item.mediaId);
        if (index < 0) return;
        currentId = item.mediaId;
        if (index != queue.currentIndex) {
            queue = queue.withCurrent(index);
            applyQueueUi();
        }
    }

    private void sendPlayCommand(@Nullable String id, long startPosition, boolean autoPlay, float speed) {
        if (player == null || id == null) return;
        Bundle args = new Bundle();
        args.putString(OfflinePlaybackService.ARG_ID, id);
        args.putLong(OfflinePlaybackService.ARG_POSITION, startPosition);
        args.putBoolean(OfflinePlaybackService.ARG_AUTOPLAY, autoPlay);
        args.putFloat(OfflinePlaybackService.ARG_SPEED, speed);
        player.sendCustomCommand(
                new SessionCommand(OfflinePlaybackService.COMMAND_PLAY_ACTION, Bundle.EMPTY), args);
    }

    private void sendPendingPlayCommand() {
        long start = resumeSavedPosition ? OfflinePlaybackService.RESUME_SAVED : position;
        resumeSavedPosition = false;
        sendPlayCommand(currentId, start, playWhenReady, currentSpeed);
    }

    private void releaseController() {
        if (controllerFuture != null) {
            MediaController.releaseFuture(controllerFuture);
            controllerFuture = null;
        }
        if (player == null) return;
        stopHoldSpeed();
        if (activeListener != null) {
            player.removeListener(activeListener);
            activeListener = null;
        }
        playerView.setPlayer(null);
        player.release();
        player = null;
    }

    private void applyQueueUi() {
        if (queue == null) return;
        String title = queue.displayTitle();
        toolbar.setTitle(title);
        fullscreenTitle.setText(title);
        fullscreenSubtitle.setText(getString(R.string.offline_player_subtitle_format, queue.total()));
        fullscreenEpisodesMeta.setText(getString(R.string.offline_player_episode_position,
                queue.currentNumber(), queue.total()));
        if (queue.series) {
            episodePanelMeta.setText(queue.seriesTitle + " · "
                    + getString(R.string.downloads_episode_count, queue.total()));
        } else {
            episodePanelMeta.setText(R.string.offline_player_downloaded);
        }
        setButtonEnabled(fullscreenPrev, queue.previousPlayable() >= 0);
        setButtonEnabled(fullscreenNext, queue.nextPlayable() >= 0);
        episodeAdapter.submit(queue);
        updateSpeedSelection();
        updatePlaybackUi();
    }

    private void setButtonEnabled(ImageButton button, boolean enabled) {
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1f : 0.32f);
    }

    private void updatePlaybackUi() {
        boolean playing = !ended && player != null && player.getPlayWhenReady()
                && player.getPlaybackState() != Player.STATE_ENDED
                && player.getPlaybackState() != Player.STATE_IDLE;
        int icon;
        int description;
        if (ended) {
            icon = R.drawable.offline_ic_player_replay;
            description = R.string.offline_player_replay;
        } else if (playing) {
            icon = R.drawable.offline_ic_player_pause;
            description = R.string.downloads_action_pause;
        } else {
            icon = R.drawable.offline_ic_player_play;
            description = R.string.downloads_action_play;
        }
        portraitPlay.setImageResource(icon);
        portraitPlay.setContentDescription(getString(description));
        fullscreenPlay.setImageResource(icon);
        fullscreenPlay.setContentDescription(getString(description));
        if (!dragging) {
            portraitSeekBar.setProgress(position, durationMs, bufferedMs);
            fullscreenSeekBar.setProgress(position, durationMs, bufferedMs);
            updateTimeTexts(position);
        }
        updateControlsVisibility();
    }

    private void updateControlsVisibility() {
        boolean showControls = controlsVisible && !episodesOpen;
        controlsPortrait.setVisibility(!fullscreen && showControls ? View.VISIBLE : View.GONE);
        controlsFullscreen.setVisibility(fullscreen && showControls ? View.VISIBLE : View.GONE);
        fullscreenSettingsPanel.setVisibility(fullscreen && showControls && settingsOpen
                ? View.VISIBLE : View.GONE);
        episodePanel.setVisibility(episodesOpen ? View.VISIBLE : View.GONE);
        toolbar.setVisibility(fullscreen ? View.GONE : View.VISIBLE);
    }

    private void updateProgressFromPlayer() {
        if (player == null) return;
        long duration = player.getDuration();
        if (duration != C.TIME_UNSET && duration > 0) durationMs = duration;
        if (dragging) {
            if (swipeLandscape) updateTimeTexts(player.getCurrentPosition());
            return;
        }
        long current = player.getCurrentPosition();
        long buffered = player.getBufferedPosition();
        position = current;
        bufferedMs = buffered == C.TIME_UNSET ? 0
                : (durationMs > 0 ? Math.min(buffered, durationMs) : Math.max(0, buffered));
        updateProgressUi(position);
    }

    private void updateProgressUi(long displayPosition) {
        updateSeekBars(displayPosition);
        updateTimeTexts(clampToDuration(displayPosition));
    }

    private void updateSeekBars(long displayPosition) {
        long duration = Math.max(0, durationMs);
        long clamped = clampToDuration(displayPosition);
        portraitSeekBar.setProgress(clamped, duration, bufferedMs);
        fullscreenSeekBar.setProgress(clamped, duration, bufferedMs);
    }

    private long clampToDuration(long displayPosition) {
        long duration = Math.max(0, durationMs);
        return Math.max(0, Math.min(duration > 0 ? duration : displayPosition, displayPosition));
    }

    private void updateTimeTexts(long displayPosition) {
        String current = formatTime(displayPosition);
        String total = formatTime(durationMs);
        portraitTime.setText(current + " · " + total);
        fullscreenTime.setText(current + " / " + total);
    }

    private static String formatTime(long ms) {
        return OfflineWatchHistory.formatTime(ms);
    }

    private void togglePlayback() {
        if (player == null) return;
        stopHoldSpeed();
        if (ended) {
            ended = false;
            position = 0;
            player.seekTo(0);
            player.setPlayWhenReady(true);
            playWhenReady = true;
            updateProgressFromPlayer();
            updatePlaybackUi();
            showControls();
            return;
        }
        boolean target = !player.getPlayWhenReady();
        if (target) {
            player.play();
            playWhenReady = true;
            showControls();
        } else {
            player.pause();
            playWhenReady = false;
            cancelHide();
            controlsVisible = true;
            updatePlaybackUi();
        }
    }

    private void skipBy(long deltaMs) {
        if (player == null) return;
        stopHoldSpeed();
        long duration = durationMs > 0 ? durationMs : player.getDuration();
        long target = player.getCurrentPosition() + deltaMs;
        if (target < 0) target = 0;
        if (duration != C.TIME_UNSET && duration > 0 && target > duration) target = duration;
        player.seekTo(target);
        position = target;
        if (ended && (duration == C.TIME_UNSET || duration <= 0 || target < duration)) {
            ended = false;
            updatePlaybackUi();
        }
        updateProgressFromPlayer();
    }

    private void selectSpeed(float speed, String label) {
        stopHoldSpeed();
        holdSpeed.reset();
        currentSpeed = normalizeSpeed(speed);
        if (player != null) player.setPlaybackSpeed(currentSpeed);
        updateSpeedSelection();
        Toast.makeText(this, getString(R.string.offline_player_speed_toast, label), Toast.LENGTH_SHORT).show();
    }

    @Override
    public boolean onHoldSpeedStart() {
        if (player == null || ended || dragging || episodesOpen || settingsOpen
                || !player.isPlaying()) return false;
        if (holdSpeed.isActive()) return true;
        if (!holdSpeed.start(currentSpeed)) return false;
        hideAdjustFeedbackNow();
        seekFeedback.hideNow();
        applyingHoldSpeed = true;
        try {
            player.setPlaybackSpeed(OfflineHoldSpeed.HOLD_SPEED);
        } finally {
            applyingHoldSpeed = false;
        }
        showHoldSpeedFeedback();
        return true;
    }

    @Override
    public void onHoldSpeedEnd() {
        stopHoldSpeed();
    }

    private void stopHoldSpeed() {
        if (!holdSpeed.end()) {
            hideHoldSpeedFeedback();
            return;
        }
        hideHoldSpeedFeedback();
        applyingHoldSpeed = true;
        try {
            if (player != null) player.setPlaybackSpeed(holdSpeed.restoreSpeed());
        } finally {
            applyingHoldSpeed = false;
        }
    }

    private void showHoldSpeedFeedback() {
        if (holdSpeedFeedback == null) return;
        holdSpeedFeedback.setVisibility(View.VISIBLE);
    }

    private void hideHoldSpeedFeedback() {
        if (holdSpeedFeedback == null) return;
        holdSpeedFeedback.setVisibility(View.GONE);
    }

    private static float normalizeSpeed(float speed) {
        for (float candidate : SPEEDS) {
            if (Math.abs(candidate - speed) < 0.001f) return candidate;
        }
        return 1f;
    }

    private void updateSpeedSelection() {
        for (int i = 0; i < speedChips.length; i++) {
            speedChips[i].setSelected(Math.abs(currentSpeed - SPEEDS[i]) < 0.001f);
        }
    }

    private void toggleSettings() {
        if (!fullscreen) return;
        settingsOpen = !settingsOpen;
        updateDragGesturesEnabled();
        if (settingsOpen) {
            controlsVisible = true;
            cancelHide();
            hideAdjustFeedbackNow();
        } else {
            scheduleHide();
        }
        updateControlsVisibility();
    }

    private void closeSettings() {
        if (!settingsOpen) return;
        settingsOpen = false;
        updateDragGesturesEnabled();
        updateControlsVisibility();
        scheduleHide();
    }

    private void toggleEpisodes() {
        if (episodesOpen) closeEpisodes();
        else openEpisodes();
    }

    private void openEpisodes() {
        if (queue == null) return;
        stopHoldSpeed();
        episodesOpen = true;
        settingsOpen = false;
        controlsVisible = false;
        cancelHide();
        gestureLayer.cancelAll();
        updateDragGesturesEnabled();
        hideAdjustFeedbackNow();
        updateControlsVisibility();
        int selection = Math.max(0, queue.currentIndex - 2);
        episodeList.post(() -> episodeList.setSelection(selection));
    }

    private void closeEpisodes() {
        if (!episodesOpen) return;
        episodesOpen = false;
        controlsVisible = true;
        updateDragGesturesEnabled();
        updateControlsVisibility();
        scheduleHide();
    }

    private void playPrevious() {
        if (queue == null) return;
        int index = queue.previousPlayable();
        if (index < 0) {
            Toast.makeText(this, R.string.offline_player_first_episode, Toast.LENGTH_SHORT).show();
            return;
        }
        switchEpisode(index);
    }

    private void playNext() {
        if (queue == null) return;
        int index = queue.nextPlayable();
        if (index < 0) {
            Toast.makeText(this, R.string.offline_player_last_episode, Toast.LENGTH_SHORT).show();
            return;
        }
        switchEpisode(index);
    }

    private void switchEpisode(int index) {
        if (queue == null || index < 0 || index >= queue.total()) return;
        OfflinePlayerQueue.Entry entry = queue.entries.get(index);
        if (!entry.playable()) return;
        if (index == queue.currentIndex) {
            closeEpisodes();
            return;
        }
        if (player == null) return;
        stopHoldSpeed();
        gestureLayer.cancelAll();
        hideAdjustFeedbackNow();
        hideSeekPreview();
        seekFeedback.hideNow();
        cancelHide();
        episodesOpen = false;
        settingsOpen = false;
        controlsVisible = false;
        dragging = false;
        ended = false;
        updateDragGesturesEnabled();
        sendPlayCommand(entry.id, OfflinePlaybackService.RESUME_SAVED, true, currentSpeed);
        updateControlsVisibility();
    }

    private void setFullscreen(boolean enable) {
        if (fullscreen == enable) return;
        stopHoldSpeed();
        fullscreen = enable;
        episodesOpen = false;
        settingsOpen = false;
        dragging = false;
        gestureLayer.cancelAll();
        hideAdjustFeedbackNow();
        hideSeekPreview();
        updateDragGesturesEnabled();
        if (enable) {
            previousOrientation = getRequestedOrientation();
            fullscreenPortrait = isPortraitVideo();
            setRequestedOrientation(enterFullscreenOrientation(fullscreenPortrait));
        } else {
            fullscreenPortrait = false;
            setRequestedOrientation(exitFullscreenOrientation(previousOrientation));
        }
        applyFullscreen();
        showControls();
    }

    private void applyFullscreen() {
        root.setBackgroundColor(fullscreen ? Color.BLACK : Color.TRANSPARENT);
        if (fullscreen) hideSystemUi();
        else showSystemUi();
        updateControlsVisibility();
        ViewCompat.requestApplyInsets(root);
    }

    private boolean isPortraitVideo() {
        if (player == null) return false;
        VideoSize size = player.getVideoSize();
        if (size.width <= 0 || size.height <= 0) return false;
        return size.height > size.width;
    }

    private void showControls() {
        controlsVisible = true;
        updateControlsVisibility();
        scheduleHide();
    }

    private void hideControls() {
        controlsVisible = false;
        settingsOpen = false;
        updateDragGesturesEnabled();
        cancelHide();
        updateControlsVisibility();
    }

    private void scheduleHide() {
        cancelHide();
        if (!controlsVisible || episodesOpen || settingsOpen || dragging || ended) return;
        if (player == null || !player.isPlaying()) return;
        handler.postDelayed(hideControlsRunnable, CONTROLS_HIDE_DELAY_MS);
    }

    private void cancelHide() {
        handler.removeCallbacks(hideControlsRunnable);
    }

    @Override
    public void onSingleTap() {
        hideAdjustFeedbackNow();
        if (episodesOpen) {
            closeEpisodes();
            return;
        }
        if (settingsOpen) {
            closeSettings();
            return;
        }
        if (controlsVisible) hideControls();
        else showControls();
    }

    @Override
    public void onSkip(boolean forward, int totalSeconds) {
        hideAdjustFeedbackNow();
        skipBy(forward ? SKIP_STEP_MS : -SKIP_STEP_MS);
        seekFeedback.show(forward, totalSeconds);
    }

    @Override
    public void onSkipEnd() {
        seekFeedback.hideNow();
    }

    @Override
    public boolean onSeekStart() {
        if (player == null || dragging
                || !player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                || !player.isCurrentMediaItemSeekable()) return false;
        stopHoldSpeed();
        long duration = player.getDuration();
        if (duration <= 0L) return false;
        boolean landscape = isLandscapeLayout();
        int width = landscape ? effectiveLandscapeSeekWidth() : 0;
        if (landscape && width <= 0) return false;
        durationMs = duration;
        swipeStartMs = Math.max(0L, Math.min(duration, player.getCurrentPosition()));
        swipeLandscape = landscape;
        swipeWidth = width;
        dragging = true;
        hideAdjustFeedbackNow();
        hideSeekPreview();
        showControls();
        return true;
    }

    @Override
    public void onSeekPreview(float displacementX) {
        if (swipeStartMs == C.TIME_UNSET) return;
        long deltaMs = swipeLandscape
                ? OfflineSeekMath.landscapeDeltaMs(displacementX, swipeWidth)
                : OfflineSeekMath.portraitDeltaMs(displacementX);
        position = OfflineSeekMath.targetMs(swipeStartMs, deltaMs, durationMs);
        if (swipeLandscape) {
            updateSeekBars(position);
            showSeekPreview(position);
        } else {
            updateProgressUi(position);
        }
    }

    @Override
    public void onSeekEnd(boolean commit) {
        if (swipeStartMs == C.TIME_UNSET) {
            hideSeekPreview();
            return;
        }
        long targetMs = commit ? position : swipeStartMs;
        swipeStartMs = C.TIME_UNSET;
        swipeLandscape = false;
        swipeWidth = 0;
        hideSeekPreview();
        finishScrub(targetMs, commit);
    }

    private boolean isLandscapeLayout() {
        Configuration config = getResources().getConfiguration();
        if (config.orientation == Configuration.ORIENTATION_LANDSCAPE) return true;
        if (config.orientation == Configuration.ORIENTATION_PORTRAIT) return false;
        return root != null && root.getWidth() > root.getHeight();
    }

    /** Effective landscape gesture/video width, excluding system bar and cutout insets. */
    private int effectiveLandscapeSeekWidth() {
        if (gestureLayer != null && gestureLayer.getWidth() > 0) return gestureLayer.getWidth();
        if (playerView != null && playerView.getWidth() > 0) return playerView.getWidth();
        if (root != null && root.getWidth() > 0) return root.getWidth();
        return 0;
    }

    private void showSeekPreview(long targetMs) {
        if (seekPreview == null) return;
        long offsetMs = OfflineSeekMath.actualOffsetMs(swipeStartMs, targetMs);
        String text = getString(R.string.offline_player_seek_preview,
                formatTime(targetMs), formatTime(durationMs), OfflineSeekMath.offsetLabel(offsetMs));
        if (!text.contentEquals(seekPreview.getText())) seekPreview.setText(text);
        if (seekPreview.getVisibility() != View.VISIBLE) seekPreview.setVisibility(View.VISIBLE);
    }

    private void hideSeekPreview() {
        if (seekPreview != null && seekPreview.getVisibility() != View.GONE) {
            seekPreview.setVisibility(View.GONE);
        }
    }

    @Override
    public void onAdjustStart(boolean brightness) {
        stopHoldSpeed();
        seekFeedback.hideNow();
        adjustingBrightness = brightness;
        if (brightness) {
            adjustInitialBrightness = readCurrentBrightness();
            adjustLastBrightness = adjustInitialBrightness;
            showAdjustFeedback(true, OfflineAdjustMath.percent(adjustInitialBrightness));
        } else {
            adjustMaxVolume = 0;
            adjustInitialVolume = 0;
            if (audioManager != null) {
                adjustMaxVolume = Math.max(0, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                adjustInitialVolume = Math.max(0, Math.min(adjustMaxVolume,
                        audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)));
            }
            adjustLastVolumeIndex = adjustInitialVolume;
            showAdjustFeedback(false, OfflineAdjustMath.volumePercent(adjustInitialVolume, adjustMaxVolume));
        }
    }

    @Override
    public void onAdjust(boolean brightness, float deltaRatio) {
        if (brightness != adjustingBrightness) return;
        if (brightness) {
            float value = OfflineAdjustMath.brightness(adjustInitialBrightness, deltaRatio);
            if (Math.abs(value - adjustLastBrightness) > 0.0001f) {
                adjustLastBrightness = value;
                applyWindowBrightness(value);
            }
            showAdjustFeedback(true, OfflineAdjustMath.percent(value));
        } else if (audioManager != null) {
            int index = OfflineAdjustMath.volumeIndex(adjustInitialVolume, adjustMaxVolume, deltaRatio);
            if (index != adjustLastVolumeIndex) {
                adjustLastVolumeIndex = index;
                try {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0);
                } catch (RuntimeException ignored) {
                }
            }
            showAdjustFeedback(false, OfflineAdjustMath.volumePercent(index, adjustMaxVolume));
        }
    }

    @Override
    public void onAdjustEnd() {
        handler.removeCallbacks(hideAdjustFeedbackRunnable);
        if (adjustFeedback.getVisibility() == View.VISIBLE) {
            handler.postDelayed(hideAdjustFeedbackRunnable, ADJUST_HIDE_DELAY_MS);
        }
    }

    private void updateDragGesturesEnabled() {
        gestureLayer.setDragEnabled(!episodesOpen && !settingsOpen);
    }

    private float readCurrentBrightness() {
        float value = getWindow().getAttributes().screenBrightness;
        if (value >= 0f && value <= 1f) return value;
        try {
            int system = Settings.System.getInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS);
            return Math.max(0f, Math.min(1f, system / 255f));
        } catch (RuntimeException | Settings.SettingNotFoundException error) {
            return 0.5f;
        }
    }

    private void applyWindowBrightness(float value) {
        WindowManager.LayoutParams attributes = getWindow().getAttributes();
        attributes.screenBrightness = value;
        getWindow().setAttributes(attributes);
    }

    private void showAdjustFeedback(boolean brightness, int percent) {
        int clamped = Math.max(0, Math.min(100, percent));
        int iconRes = adjustIconRes(brightness, clamped);
        handler.removeCallbacks(hideAdjustFeedbackRunnable);
        adjustFeedbackGeneration++;
        adjustFeedback.animate().cancel();
        adjustFeedback.setAlpha(1f);
        if (clamped != adjustFeedbackShownPercent
                || brightness != adjustFeedbackShownBrightness
                || iconRes != adjustFeedbackShownIcon) {
            adjustFeedbackShownPercent = clamped;
            adjustFeedbackShownBrightness = brightness;
            adjustFeedbackShownIcon = iconRes;
            adjustFeedbackIcon.setImageResource(iconRes);
            adjustFeedbackLabel.setText(getString(brightness
                    ? R.string.offline_player_brightness_percent
                    : R.string.offline_player_volume_percent, clamped));
            adjustFeedbackProgress.setProgress(clamped);
        }
        if (adjustFeedback.getVisibility() != View.VISIBLE) adjustFeedback.setVisibility(View.VISIBLE);
    }

    private static int adjustIconRes(boolean brightness, int percent) {
        if (brightness) {
            if (percent < 35) return R.drawable.offline_ic_bright_low;
            if (percent < 70) return R.drawable.offline_ic_bright_medium;
            return R.drawable.offline_ic_bright_high;
        }
        if (percent < 35) return R.drawable.offline_ic_volume_low;
        if (percent < 70) return R.drawable.offline_ic_volume_medium;
        return R.drawable.offline_ic_volume_high;
    }

    private void hideAdjustFeedbackNow() {
        handler.removeCallbacks(hideAdjustFeedbackRunnable);
        adjustFeedbackGeneration++;
        if (adjustFeedback != null) {
            adjustFeedback.animate().cancel();
            adjustFeedback.setAlpha(1f);
            adjustFeedback.setVisibility(View.GONE);
        }
    }

    private void reportLoadFailure(String id, String reason, @Nullable Throwable error) {
        try {
            Map<String, String> details = new LinkedHashMap<>();
            details.put("id", id == null ? "" : id);
            details.put("reason", reason == null ? "" : reason);
            Diagnostics.record(Diagnostics.CATEGORY_PLAYER, "offline.playback.load_failed",
                    "Offline playback load failed: " + reason, error, details);
        } catch (Throwable ignored) {
        }
    }

    private void reportSessionFailure(String reason, @Nullable Throwable error) {
        try {
            Map<String, String> details = new LinkedHashMap<>();
            if (currentId != null) details.put("id", currentId);
            details.put("reason", reason == null ? "" : reason);
            Diagnostics.record(Diagnostics.CATEGORY_PLAYER, "offline.playback.session_failed",
                    "Offline playback session failed: " + reason, error, details);
        } catch (Throwable ignored) {
        }
    }

    private void reportSessionError(SessionError error) {
        try {
            Map<String, String> details = new LinkedHashMap<>();
            if (currentId != null) details.put("id", currentId);
            details.put("reason", "session_error");
            details.put("error", String.valueOf(error));
            Diagnostics.record(Diagnostics.CATEGORY_PLAYER, "offline.playback.session_failed",
                    "Offline playback session error", null, details);
        } catch (Throwable ignored) {
        }
    }

    private void showError() {
        if (isFinishing()) return;
        Toast.makeText(this, R.string.downloads_play_error, Toast.LENGTH_LONG).show();
        finish();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle state) {
        stopHoldSpeed();
        savePosition();
        state.putString(CURRENT_ID, currentId);
        state.putLong(POSITION, position);
        state.putBoolean(PLAY_WHEN_READY, playWhenReady);
        state.putBoolean(FULLSCREEN, fullscreen);
        state.putBoolean(FULLSCREEN_PORTRAIT, fullscreenPortrait);
        state.putInt(PREVIOUS_ORIENTATION, previousOrientation);
        state.putFloat(SPEED, currentSpeed);
        state.putBoolean(RESUME_OFFLINE, resumeSavedPosition);
        super.onSaveInstanceState(state);
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration config) {
        super.onConfigurationChanged(config);
        stopHoldSpeed();
        gestureLayer.cancelAll();
        hideAdjustFeedbackNow();
        hideSeekPreview();
        if (fullscreen) hideSystemUi();
        updateControlsVisibility();
        ViewCompat.requestApplyInsets(root);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) {
            stopHoldSpeed();
            if (swipeStartMs != C.TIME_UNSET) gestureLayer.cancelAll();
            hideSeekPreview();
        } else if (fullscreen) {
            hideSystemUi();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) return;
        String requested = intent.getStringExtra(EXTRA_ID);
        if (requested == null || requested.trim().isEmpty()) return;
        setIntent(intent);
        requested = requested.trim();
        stopHoldSpeed();
        currentId = requested;
        resumeSavedPosition = true;
        position = 0;
        playWhenReady = true;
        ended = false;
        dragging = false;
        settingsOpen = false;
        episodesOpen = false;
        gestureLayer.cancelAll();
        hideAdjustFeedbackNow();
        hideSeekPreview();
        updateDragGesturesEnabled();
        queue = null;
        loadRecord(currentId, position, playWhenReady);
        if (player != null) {
            sendPendingPlayCommand();
        } else {
            pendingPlayCommand = true;
        }
    }

    @Override
    protected void onPause() {
        stopHoldSpeed();
        gestureLayer.cancelAll();
        hideSeekPreview();
        super.onPause();
    }

    @Override
    protected void onStop() {
        loadGeneration++;
        controllerGeneration++;
        handler.removeCallbacks(progressTicker);
        stopHoldSpeed();
        gestureLayer.cancelAll();
        cancelHide();
        hideAdjustFeedbackNow();
        hideSeekPreview();
        seekFeedback.hideNow();
        savePosition();
        if (player != null) {
            player.sendCustomCommand(new SessionCommand(OfflinePlaybackService.COMMAND_SAVE_ACTION, Bundle.EMPTY), Bundle.EMPTY);
        }
        releaseController();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        reader.shutdownNow();
        controllerGeneration++;
        stopHoldSpeed();
        releaseController();
        super.onDestroy();
    }

    private void savePosition() {
        if (player == null) return;
        position = player.getCurrentPosition();
        playWhenReady = player.getPlayWhenReady() && !ended;
    }

    private final class EpisodeAdapter extends BaseAdapter {
        @Nullable
        private OfflinePlayerQueue.Queue queued;

        void submit(@Nullable OfflinePlayerQueue.Queue next) {
            queued = next;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return queued == null ? 0 : queued.total();
        }

        @Override
        public OfflinePlayerQueue.Entry getItem(int position) {
            return queued.entries.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public boolean areAllItemsEnabled() {
            return false;
        }

        @Override
        public boolean isEnabled(int position) {
            return position >= 0 && position < getCount() && getItem(position).playable();
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View view = convertView;
            if (view == null) {
                view = LayoutInflater.from(parent.getContext())
                        .inflate(R.layout.item_offline_player_episode, parent, false);
            }
            OfflinePlayerQueue.Entry entry = getItem(position);
            boolean current = position == queued.currentIndex;
            boolean playable = entry.playable();
            View card = view.findViewById(R.id.episode_row_card);
            TextView name = view.findViewById(R.id.episode_row_name);
            TextView stateView = view.findViewById(R.id.episode_row_state);
            card.setBackgroundResource(current
                    ? R.drawable.offline_player_episode_row_current_bg
                    : R.drawable.offline_player_episode_row_bg);
            card.setAlpha(playable ? 1f : 0.42f);
            name.setText(entry.title);
            int nameColor = current
                    ? ContextCompat.getColor(OfflinePlayerActivity.this, R.color.offline_black)
                    : ContextCompat.getColor(OfflinePlayerActivity.this, R.color.offline_white);
            name.setTextColor(nameColor);
            stateView.setText(stateLabel(entry, current));
            stateView.setTextColor(current
                    ? ContextCompat.getColor(OfflinePlayerActivity.this, R.color.offline_secondary)
                    : 0x8CFFFFFF);
            return view;
        }

        private int stateLabel(OfflinePlayerQueue.Entry entry, boolean current) {
            if (current) return R.string.offline_player_now_playing;
            return switch (entry.status) {
                case READY -> R.string.offline_player_downloaded;
                case DOWNLOADING -> R.string.downloads_active;
                case PAUSED -> R.string.downloads_paused;
                case FAILED -> R.string.downloads_failed;
                case WAITING -> R.string.downloads_waiting;
            };
        }
    }
}
