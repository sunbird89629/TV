package com.fongmi.android.tv.ui.activity;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.utils.FileUtil;
import com.fongmi.diagnostics.Diagnostics;
import com.fongmi.diagnostics.ErrorRecord;
import com.fongmi.diagnostics.ErrorStore;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Settings screen for local exception collection, recent-record preview and manual export. */
public final class ErrorLogActivity extends AppCompatActivity {

    private MaterialSwitch masterSwitch;
    private MaterialSwitch crashSwitch;
    private MaterialSwitch playerSwitch;
    private MaterialSwitch offlineSwitch;
    private MaterialSwitch spiderSwitch;
    private TextView statsText;
    private TextView anrNote;
    private LinearLayout recentContainer;
    private boolean binding;

    public static void start(@NonNull Context context) {
        context.startActivity(new Intent(context, ErrorLogActivity.class));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_error_log);
        Toolbar toolbar = findViewById(R.id.errorLogToolbar);
        toolbar.setNavigationOnClickListener(view -> finish());
        masterSwitch = findViewById(R.id.masterSwitch);
        crashSwitch = findViewById(R.id.crashSwitch);
        playerSwitch = findViewById(R.id.playerSwitch);
        offlineSwitch = findViewById(R.id.offlineSwitch);
        spiderSwitch = findViewById(R.id.spiderSwitch);
        statsText = findViewById(R.id.statsText);
        anrNote = findViewById(R.id.anrNote);
        recentContainer = findViewById(R.id.recentContainer);
        anrNote.setVisibility(Build.VERSION.SDK_INT < Build.VERSION_CODES.R ? View.VISIBLE : View.GONE);

        masterSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (binding) return;
            Diagnostics.setMasterEnabled(checked);
            refresh();
        });
        bindCategory(crashSwitch, Diagnostics.CATEGORY_CRASH);
        bindCategory(playerSwitch, Diagnostics.CATEGORY_PLAYER);
        bindCategory(offlineSwitch, Diagnostics.CATEGORY_OFFLINE);
        bindCategory(spiderSwitch, Diagnostics.CATEGORY_SPIDER);
        findViewById(R.id.exportButton).setOnClickListener(view -> export());
        findViewById(R.id.clearButton).setOnClickListener(view -> confirmClear());
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (masterSwitch != null) refresh();
    }

    private void bindCategory(MaterialSwitch view, String category) {
        view.setOnCheckedChangeListener((button, checked) -> {
            if (binding) return;
            Diagnostics.setCategoryEnabled(category, checked);
        });
    }

    private void refresh() {
        binding = true;
        boolean master = Diagnostics.isMasterEnabled();
        masterSwitch.setChecked(master);
        crashSwitch.setChecked(Diagnostics.isCategoryEnabled(Diagnostics.CATEGORY_CRASH));
        playerSwitch.setChecked(Diagnostics.isCategoryEnabled(Diagnostics.CATEGORY_PLAYER));
        offlineSwitch.setChecked(Diagnostics.isCategoryEnabled(Diagnostics.CATEGORY_OFFLINE));
        spiderSwitch.setChecked(Diagnostics.isCategoryEnabled(Diagnostics.CATEGORY_SPIDER));
        binding = false;
        setCategoryEnabledState(crashSwitch, master);
        setCategoryEnabledState(playerSwitch, master);
        setCategoryEnabledState(offlineSwitch, master);
        setCategoryEnabledState(spiderSwitch, master);
        refreshStats();
        refreshRecent();
    }

    private static void setCategoryEnabledState(MaterialSwitch view, boolean enabled) {
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1f : 0.45f);
    }

    private void refreshStats() {
        ErrorStore.Stats stats = Diagnostics.stats();
        String size = stats.bytes() <= 0 ? "0 B" : Formatter.formatShortFileSize(this, stats.bytes());
        statsText.setText(getString(R.string.error_log_stats, stats.count(), size));
    }

    private void refreshRecent() {
        recentContainer.removeAllViews();
        List<ErrorRecord> records = Diagnostics.recent(50);
        LayoutInflater inflater = LayoutInflater.from(this);
        if (records.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.error_log_empty);
            empty.setTextSize(13f);
            empty.setPadding(0, dp(12), 0, dp(12));
            recentContainer.addView(empty);
            return;
        }
        SimpleDateFormat format = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);
        for (ErrorRecord record : records) {
            View row = inflater.inflate(R.layout.item_error_log_row, recentContainer, false);
            TextView title = row.findViewById(R.id.rowTitle);
            TextView message = row.findViewById(R.id.rowMessage);
            String time = format.format(new Date(record.time));
            title.setText(getString(R.string.error_log_row_title, time, categoryLabel(record.category), record.event));
            String summary = record.message == null ? "" : record.message.replace('\n', ' ').trim();
            if (summary.isEmpty()) summary = record.stack == null ? "" : record.stack.split("\\R")[0];
            if (summary.length() > 200) summary = summary.substring(0, 200) + "…";
            message.setText(summary);
            message.setVisibility(summary.isEmpty() ? View.GONE : View.VISIBLE);
            row.setOnClickListener(view -> showDetail(record));
            recentContainer.addView(row);
        }
    }

    private String categoryLabel(String category) {
        if (Diagnostics.CATEGORY_CRASH.equals(category)) return getString(R.string.error_log_category_crash);
        if (Diagnostics.CATEGORY_PLAYER.equals(category)) return getString(R.string.error_log_category_player);
        if (Diagnostics.CATEGORY_OFFLINE.equals(category)) return getString(R.string.error_log_category_offline);
        if (Diagnostics.CATEGORY_SPIDER.equals(category)) return getString(R.string.error_log_category_spider);
        return category == null ? "" : category;
    }

    private void showDetail(ErrorRecord record) {
        ErrorDetailActivity.start(this, record);
    }

    private void export() {
        if (Diagnostics.stats().count() <= 0) {
            Toast.makeText(this, R.string.error_log_no_logs, Toast.LENGTH_SHORT).show();
            return;
        }
        File directory = new File(getCacheDir(), "diagnostics");
        if (!directory.exists()) directory.mkdirs();
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File out = new File(directory, "error-log-" + stamp + ".txt");
        if (!Diagnostics.writeExport(out)) {
            Toast.makeText(this, R.string.error_log_export_failed, Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Uri uri = FileUtil.getShareUri(out);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.putExtra(Intent.EXTRA_SUBJECT, getString(R.string.setting_error_log));
            intent.setClipData(ClipData.newRawUri("error-log", uri));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, getString(R.string.error_log_export_chooser)));
        } catch (Throwable error) {
            Toast.makeText(this, R.string.error_log_export_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmClear() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.error_log_clear_title)
                .setMessage(R.string.error_log_clear_message)
                .setNegativeButton(R.string.error_log_cancel, null)
                .setPositiveButton(R.string.error_log_clear_positive, (dialog, which) -> {
                    Diagnostics.clear();
                    refresh();
                })
                .show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
