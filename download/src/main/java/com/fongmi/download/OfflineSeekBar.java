package com.fongmi.download;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.Nullable;

/** Lightweight progress bar used by the custom offline player controls. */
public final class OfflineSeekBar extends View {

    public interface Listener {
        void onScrubStart();

        void onScrub(long positionMs);

        void onScrubEnd(long positionMs);
    }

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bufferedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint playedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private long durationMs;
    private long positionMs;
    private long bufferedMs;
    private boolean dragging;
    @Nullable
    private Listener listener;

    public OfflineSeekBar(Context context) {
        this(context, null);
    }

    public OfflineSeekBar(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        trackPaint.setStrokeCap(Paint.Cap.ROUND);
        bufferedPaint.setStrokeCap(Paint.Cap.ROUND);
        playedPaint.setStrokeCap(Paint.Cap.ROUND);
        thumbPaint.setStyle(Paint.Style.FILL);
        setColors(0x57FFFFFF, 0x7AFFFFFF, Color.WHITE, Color.WHITE);
        setClickable(true);
        setFocusable(true);
    }

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    public void setColors(int trackColor, int bufferedColor, int playedColor, int thumbColor) {
        trackPaint.setColor(trackColor);
        bufferedPaint.setColor(bufferedColor);
        playedPaint.setColor(playedColor);
        thumbPaint.setColor(thumbColor);
        invalidate();
    }

    public void setProgress(long positionMs, long durationMs, long bufferedMs) {
        this.durationMs = Math.max(0, durationMs);
        this.bufferedMs = Math.max(0, Math.min(this.durationMs, bufferedMs));
        if (!dragging) this.positionMs = Math.max(0, Math.min(this.durationMs, positionMs));
        invalidate();
    }

    public boolean isDragging() {
        return dragging;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float width = getWidth();
        float height = getHeight();
        if (width <= 0 || height <= 0) return;
        float inset = dp(8);
        float left = inset;
        float right = width - inset;
        float centerY = height / 2f;
        float stroke = dp(3);
        trackPaint.setStrokeWidth(stroke);
        bufferedPaint.setStrokeWidth(stroke);
        playedPaint.setStrokeWidth(stroke);
        canvas.drawLine(left, centerY, right, centerY, trackPaint);
        float bufferedX = left + (right - left) * fraction(bufferedMs);
        if (bufferedX > left) canvas.drawLine(left, centerY, bufferedX, centerY, bufferedPaint);
        float positionX = left + (right - left) * fraction(positionMs);
        if (positionX > left) canvas.drawLine(left, centerY, positionX, centerY, playedPaint);
        canvas.drawCircle(positionX, centerY, dp(dragging ? 8 : 6), thumbPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (durationMs <= 0) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                dragging = true;
                positionMs = positionAt(event.getX());
                if (listener != null) listener.onScrubStart();
                if (listener != null) listener.onScrub(positionMs);
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!dragging) return false;
                positionMs = positionAt(event.getX());
                if (listener != null) listener.onScrub(positionMs);
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (!dragging) return false;
                dragging = false;
                if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                    positionMs = positionAt(event.getX());
                    performClick();
                }
                if (listener != null) listener.onScrubEnd(positionMs);
                invalidate();
                return true;
            default:
                return false;
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private long positionAt(float x) {
        float inset = dp(8);
        float span = Math.max(1f, getWidth() - 2 * inset);
        float ratio = Math.max(0f, Math.min(1f, (x - inset) / span));
        return Math.round(ratio * durationMs);
    }

    private float fraction(long value) {
        if (durationMs <= 0) return 0f;
        return Math.max(0f, Math.min(1f, value / (float) durationMs));
    }

    private float dp(float value) {
        return value * density;
    }
}
