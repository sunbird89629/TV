package com.fongmi.android.tv.ui.activity;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;

import com.fongmi.android.tv.R;
import com.fongmi.diagnostics.Diagnostics;
import com.fongmi.diagnostics.ErrorRecord;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;

/** Standalone page showing one stored exception record. */
public final class ErrorDetailActivity extends AppCompatActivity {

    private static final String EXTRA_ID = "error_record_id";

    public static void start(@NonNull Context context, @NonNull ErrorRecord record) {
        Intent intent = new Intent(context, ErrorDetailActivity.class);
        intent.putExtra(EXTRA_ID, record.id);
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_error_detail);
        Toolbar toolbar = findViewById(R.id.errorDetailToolbar);
        toolbar.setNavigationOnClickListener(view -> finish());
        ErrorRecord record = Diagnostics.find(getIntent().getStringExtra(EXTRA_ID));
        if (record == null) {
            findViewById(R.id.detailContent).setVisibility(View.GONE);
            findViewById(R.id.missingText).setVisibility(View.VISIBLE);
            return;
        }
        bind(record);
    }

    private void bind(@NonNull ErrorRecord record) {
        ((TextView) findViewById(R.id.eventText)).setText(record.event);
        ((TextView) findViewById(R.id.categoryText)).setText(categoryLabel(record.category));
        String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date(record.time));
        ((TextView) findViewById(R.id.timeText)).setText(time);

        TextView message = findViewById(R.id.messageText);
        if (TextUtils.isEmpty(record.message)) {
            message.setVisibility(View.GONE);
        } else {
            message.setText(record.message);
        }

        LinearLayout info = findViewById(R.id.infoContainer);
        addRow(info, getString(R.string.error_log_detail_thread), record.thread);
        addRow(info, getString(R.string.error_log_detail_app), record.app);
        addRow(info, getString(R.string.error_log_detail_device), record.device);
        addRow(info, getString(R.string.error_log_detail_process), record.process);
        hideLastDivider(info);

        View detailsSection = findViewById(R.id.detailsSection);
        LinearLayout details = findViewById(R.id.detailsContainer);
        if (record.details != null && !record.details.isEmpty()) {
            for (Map.Entry<String, String> entry : record.details.entrySet()) {
                addRow(details, entry.getKey(), entry.getValue());
            }
            hideLastDivider(details);
            detailsSection.setVisibility(View.VISIBLE);
        } else {
            detailsSection.setVisibility(View.GONE);
        }

        View stackSection = findViewById(R.id.stackSection);
        TextView stack = findViewById(R.id.stackText);
        if (TextUtils.isEmpty(record.stack)) {
            stackSection.setVisibility(View.GONE);
        } else {
            stack.setText(record.stack);
        }
    }

    private void addRow(LinearLayout container, String label, @Nullable String value) {
        View row = getLayoutInflater().inflate(R.layout.item_error_detail_kv, container, false);
        ((TextView) row.findViewById(R.id.kvLabel)).setText(label);
        String display = TextUtils.isEmpty(value) ? getString(R.string.error_log_detail_empty) : value;
        ((TextView) row.findViewById(R.id.kvValue)).setText(display);
        container.addView(row);
    }

    private static void hideLastDivider(LinearLayout container) {
        int count = container.getChildCount();
        if (count == 0) return;
        View divider = container.getChildAt(count - 1).findViewById(R.id.kvDivider);
        if (divider != null) divider.setVisibility(View.GONE);
    }

    private String categoryLabel(String category) {
        if (Diagnostics.CATEGORY_CRASH.equals(category)) return getString(R.string.error_log_category_crash);
        if (Diagnostics.CATEGORY_PLAYER.equals(category)) return getString(R.string.error_log_category_player);
        if (Diagnostics.CATEGORY_OFFLINE.equals(category)) return getString(R.string.error_log_category_offline);
        if (Diagnostics.CATEGORY_SPIDER.equals(category)) return getString(R.string.error_log_category_spider);
        return category == null ? "" : category;
    }
}
