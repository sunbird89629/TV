package com.fongmi.download;

import android.view.View;
import android.widget.PopupMenu;

final class EpisodeMoreMenu {
    static void show(View anchor, Runnable restart, Runnable delete) {
        PopupMenu menu = new PopupMenu(anchor.getContext(), anchor);
        if (restart != null) menu.getMenu().add(R.string.downloads_action_restart_download)
                .setOnMenuItemClickListener(item -> { restart.run(); return true; });
        menu.getMenu().add(R.string.downloads_video_delete)
                .setOnMenuItemClickListener(item -> { delete.run(); return true; });
        menu.getMenu().add(android.R.string.cancel);
        menu.show();
    }
}
