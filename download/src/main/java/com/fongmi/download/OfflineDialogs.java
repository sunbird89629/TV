package com.fongmi.download;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.TextView;

import com.google.android.material.button.MaterialButton;

/** Centered confirmation card matching the downloads design: title, message, cancel and danger. */
public final class OfflineDialogs {

    private OfflineDialogs() {
    }

    public static void confirm(Context context, CharSequence title, CharSequence message, int okLabel,
                               Runnable onConfirm) {
        Dialog dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View content = LayoutInflater.from(context).inflate(R.layout.view_offline_confirm, null);
        ((TextView) content.findViewById(R.id.confirm_title)).setText(title);
        ((TextView) content.findViewById(R.id.confirm_message)).setText(message);
        MaterialButton ok = content.findViewById(R.id.confirm_ok);
        ok.setText(okLabel);
        ok.setOnClickListener(view -> {
            dialog.dismiss();
            if (onConfirm != null) onConfirm.run();
        });
        MaterialButton cancel = content.findViewById(R.id.confirm_cancel);
        cancel.setOnClickListener(view -> dialog.dismiss());
        dialog.setContentView(content);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams params = window.getAttributes();
            params.dimAmount = 0.4f;
            window.setAttributes(params);
            window.setGravity(Gravity.CENTER);
        }
        dialog.setOnShowListener(ignored -> {
            Window shown = dialog.getWindow();
            if (shown != null) {
                shown.setLayout(dp(context, 300), ViewGroup.LayoutParams.WRAP_CONTENT);
            }
        });
        dialog.show();
        if (window != null) {
            window.setLayout(dp(context, 300), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
