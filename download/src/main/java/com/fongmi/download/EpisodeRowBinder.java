package com.fongmi.download;

import android.view.View;
import android.widget.TextView;
import com.google.android.material.progressindicator.LinearProgressIndicator;

final class EpisodeRowBinder {
    final TextView title, status, note, action, more;
    final LinearProgressIndicator progress;

    EpisodeRowBinder(View row) {
        title = row.findViewById(R.id.episode_title);
        status = row.findViewById(R.id.episode_status);
        note = row.findViewById(R.id.episode_watch);
        action = row.findViewById(R.id.episode_action);
        more = row.findViewById(R.id.episode_more);
        progress = row.findViewById(R.id.episode_progress);
        row.setTag(this);
    }

    void bind(EpisodeRowUiState data) {
        title.setText(data.title());
        status.setText(data.status());
        status.setTextColor(data.color());
        note.setText(data.note());
        note.setVisibility(data.note() == null ? View.GONE : View.VISIBLE);
        progress.setVisibility(data.percent() < 0 ? View.INVISIBLE : View.VISIBLE);
        if (data.percent() >= 0) {
            progress.setProgressCompat(data.percent(), false);
            progress.setIndicatorColor(data.color());
        }
    }
}
