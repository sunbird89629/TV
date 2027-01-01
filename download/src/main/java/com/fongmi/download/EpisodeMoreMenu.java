package com.fongmi.download;

import android.graphics.Color;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.google.android.material.bottomsheet.BottomSheetDialog;

final class EpisodeMoreMenu {
    static void show(View anchor, String title, @Nullable Runnable restart, Runnable delete) {
        BottomSheetDialog dialog = new BottomSheetDialog(anchor.getContext());
        dialog.setContentView(R.layout.episode_more_sheet);
        View sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet != null) sheet.setBackgroundColor(Color.TRANSPARENT);
        TextView heading = dialog.findViewById(R.id.episode_sheet_title);
        heading.setText(title);
        View reset = dialog.findViewById(R.id.episode_sheet_restart);
        if (restart == null) reset.setVisibility(View.GONE);
        else reset.setOnClickListener(view -> {
            dialog.dismiss();
            restart.run();
        });
        dialog.findViewById(R.id.episode_sheet_delete).setOnClickListener(view -> {
            dialog.dismiss();
            delete.run();
        });
        dialog.findViewById(R.id.episode_sheet_cancel).setOnClickListener(view -> dialog.dismiss());
        dialog.show();
    }
}
