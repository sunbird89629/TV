package com.fongmi.android.tv.offline;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;

import com.fongmi.android.tv.R;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class OfflinePlayerActivity extends AppCompatActivity {

    private static final String EXTRA_ID = "download_id";
    private static final String POSITION = "position";
    private static final String PLAY_WHEN_READY = "play_when_ready";

    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private OfflineDownloads downloads;
    private PlayerView playerView;
    private Toolbar toolbar;
    private ExoPlayer player;
    private long position;
    private boolean playWhenReady = true;
    private int loadGeneration;

    public static void start(Context context, String id) {
        context.startActivity(new Intent(context, OfflinePlayerActivity.class).putExtra(EXTRA_ID, id));
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_offline_player);
        toolbar = findViewById(R.id.download_toolbar);
        toolbar.setTitle(R.string.downloads_action_play);
        toolbar.setNavigationIcon(R.drawable.ic_control_back);
        toolbar.setNavigationContentDescription(R.string.downloads_back);
        toolbar.setNavigationOnClickListener(view -> finish());
        playerView = findViewById(R.id.offline_player);
        if (state != null) {
            position = state.getLong(POSITION);
            playWhenReady = state.getBoolean(PLAY_WHEN_READY, true);
        }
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
            player.addListener(new Player.Listener() {
                @Override
                public void onPlayerError(PlaybackException error) {
                    showError();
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
        super.onSaveInstanceState(state);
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
