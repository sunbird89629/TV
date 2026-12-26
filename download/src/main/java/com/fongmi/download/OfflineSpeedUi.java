package com.fongmi.download;

import android.widget.TextView;

/** Shared binding for the title-bar aggregate transfer speed. */
final class OfflineSpeedUi {

    private OfflineSpeedUi() {
    }

    static void bindTotal(TextView view, TransferSpeedSampler.Snapshot snapshot) {
        if (view == null) return;
        double rate = snapshot == null ? 0d : snapshot.totalBytesPerSecond();
        view.setText(TransferSpeedSampler.formatSpeed(rate));
    }
}
