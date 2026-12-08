package com.fongmi.download;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;

import com.google.android.material.color.MaterialColors;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class OfflinePlayerActivity extends AppCompatActivity {

    private static final String EXTRA_ID = "download_id";
    private static final String POSITION = "position";
    private static final String PLAY_WHEN_READY = "play_when_ready";
    private static final String FULLSCREEN = "fullscreen";
    private static final String FULLSCREEN_PORTRAIT = "fullscreen_portrait";
    private static final String PREVIOUS_ORIENTATION = "previous_orientation";

    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private OfflineDownloads downloads;
    private PlayerView playerView;
    private Toolbar toolbar;
    private View root;
    private ExoPlayer player;
    private long position;
    private boolean playWhenReady = true;
    private boolean fullscreen;
    private boolean fullscreenPortrait;
    private int previousOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    private int loadGeneration;

    public static void start(Context context, String id) {
        context.startActivity(new Intent(context, OfflinePlayerActivity.class).putExtra(EXTRA_ID, id));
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
        playerView.setFullscreenButtonClickListener(this::setFullscreen);
        if (state != null) {
            position = state.getLong(POSITION);
            playWhenReady = state.getBoolean(PLAY_WHEN_READY, true);
            fullscreen = state.getBoolean(FULLSCREEN);
            fullscreenPortrait = state.getBoolean(FULLSCREEN_PORTRAIT);
            previousOrientation = state.getInt(PREVIOUS_ORIENTATION, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        }
        playerView.setFullscreenButtonState(fullscreen);
        if (fullscreen) {
            applyFullscreen();
            setRequestedOrientation(enterFullscreenOrientation(fullscreenPortrait));
        }
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (fullscreen) setFullscreen(false);
                else finish();
            }
        });
    }

    /** The orientation a fullscreen request should ask for, given the current video shape. */
    private static int enterFullscreenOrientation(boolean portraitVideo) {
        if (portraitVideo) return ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT;
        return ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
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

    private void setFullscreen(boolean enable) {
        if (fullscreen == enable) return;
        fullscreen = enable;
        if (enable) {
            previousOrientation = getRequestedOrientation();
            fullscreenPortrait = isPortraitVideo();
            setRequestedOrientation(enterFullscreenOrientation(fullscreenPortrait));
        } else {
            fullscreenPortrait = false;
            setRequestedOrientation(previousOrientation);
        }
        applyFullscreen();
    }

    private void applyFullscreen() {
        root.setBackgroundColor(fullscreen ? Color.BLACK : Color.TRANSPARENT);
        toolbar.setVisibility(fullscreen ? View.GONE : View.VISIBLE);
        playerView.setFullscreenButtonState(fullscreen);
        if (fullscreen) {
            hideSystemUi();
            playerView.showController();
        } else {
            showSystemUi();
        }
        ViewCompat.requestApplyInsets(root);
    }

    private boolean isPortraitVideo() {
        if (player == null) return false;
        VideoSize size = player.getVideoSize();
        if (size.width <= 0 || size.height <= 0) return false;
        return size.height > size.width;
    }

    @Override
    protected void onStart() {
        super.onStart();
        String id = getIntent().getStringExtra(EXTRA_ID);
        if (id == null) {
            showError();
            return;
        }
        try {
            downloads = OfflineDownloads.get(this);
        } catch (RuntimeException error) {
            showError();
            return;
        }
        int generation = ++loadGeneration;
        reader.execute(() -> {
            Download ready = null;
            try {
                ready = downloads.manager().getDownloadIndex().getDownload(id);
            } catch (IOException | RuntimeException ignored) {
                // The same error applies when the index or record is unavailable.
            }
            Download record = ready;
            runOnUiThread(() -> {
                if (isFinishing() || generation != loadGeneration) return;
                if (record == null || record.state != Download.STATE_COMPLETED) showError();
                else play(record);
            });
        });
    }

    private void play(Download record) {
        toolbar.setTitle(downloads.title(record.request));
        try {
            player = new ExoPlayer.Builder(this)
                    .setMediaSourceFactory(new DefaultMediaSourceFactory(downloads.playbackFactory(record.request)))
                    .setAudioAttributes(AudioAttributes.DEFAULT, true)
                    .build();
            playerView.setPlayer(player);
            playerView.setFullscreenButtonState(fullscreen);
            if (fullscreen) hideSystemUi();
            player.addListener(new Player.Listener() {
                @Override
                public void onPlayerError(PlaybackException error) {
                    showError();
                }

                @Override
                public void onVideoSizeChanged(VideoSize size) {
                    if (!fullscreen || size.width <= 0 || size.height <= 0) return;
                    boolean portrait = size.height > size.width;
                    if (portrait == fullscreenPortrait) return;
                    fullscreenPortrait = portrait;
                    setRequestedOrientation(enterFullscreenOrientation(portrait));
                }
            });
            player.setMediaItem(record.request.toMediaItem(), position);
            player.setPlayWhenReady(playWhenReady);
            player.prepare();
        } catch (RuntimeException error) {
            showError();
        }
    }

    private void showError() {
        if (isFinishing()) return;
        Toast.makeText(this, R.string.downloads_play_error, Toast.LENGTH_LONG).show();
        finish();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        savePosition();
        state.putLong(POSITION, position);
        state.putBoolean(PLAY_WHEN_READY, playWhenReady);
        state.putBoolean(FULLSCREEN, fullscreen);
        state.putBoolean(FULLSCREEN_PORTRAIT, fullscreenPortrait);
        state.putInt(PREVIOUS_ORIENTATION, previousOrientation);
        super.onSaveInstanceState(state);
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration config) {
        super.onConfigurationChanged(config);
        if (fullscreen) hideSystemUi();
        ViewCompat.requestApplyInsets(root);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (fullscreen && hasFocus) hideSystemUi();
    }

    @Override
    protected void onStop() {
        loadGeneration++;
        if (player != null) {
            savePosition();
            playerView.setPlayer(null);
            player.release();
            player = null;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        reader.shutdownNow();
        super.onDestroy();
    }

    private void savePosition() {
        if (player == null) return;
        position = player.getCurrentPosition();
        playWhenReady = player.getPlayWhenReady();
    }
}
