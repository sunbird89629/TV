package com.fongmi.download;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.annotation.Nullable;

/**
 * Empty-area gesture layer:
 * <ul>
 *     <li>single tap toggles controls after a short delay;</li>
 *     <li>repeated taps on one side step rewind/forward by 10 seconds and accumulate while the
 *     feedback bubble is showing;</li>
 *     <li>a stationary long press temporarily boosts playback speed until release;</li>
 *     <li>horizontal drags preview a seek and commit it on release;</li>
 *     <li>vertical drags adjust brightness on the left half and volume on the right half, with
 *     upward drags increasing the value.</li>
 * </ul>
 */
public final class OfflineGestureLayer extends View {

    public interface Listener {
        void onSingleTap();

        void onSkip(boolean forward, int totalSeconds);

        void onSkipEnd();

        boolean onHoldSpeedStart();

        void onHoldSpeedEnd();

        boolean onSeekStart();

        void onSeekPreview(float displacementX);

        void onSeekEnd(boolean commit);

        void onAdjustStart(boolean brightness);

        void onAdjust(boolean brightness, float deltaRatio);

        void onAdjustEnd();
    }

    private enum Mode {PENDING, HOLD, SEEK, ADJUST, IGNORE}

    private static final long SINGLE_TAP_DELAY_MS = 280L;
    private static final long DOUBLE_TAP_WINDOW_MS = 320L;
    private static final long ACCUMULATE_WINDOW_MS = 900L;
    private static final long HOLD_DELAY_MS = 500L;
    private static final int STEP_SECONDS = 10;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final int touchSlop;
    @Nullable
    private Listener listener;
    private float downX;
    private float downY;
    private boolean tracking;
    private Mode mode = Mode.PENDING;
    private boolean dragEnabled = true;
    private boolean adjustBrightness;
    private boolean hasPending;
    private boolean pendingForward;
    private long pendingAt;
    private boolean resetScheduled;
    private boolean activeForward;
    private int count;
    private final Runnable holdRunnable = () -> {
        if (!tracking || mode != Mode.PENDING) return;
        mode = Mode.HOLD;
        clearPendingTapAndSkip();
        if (listener != null) listener.onHoldSpeedStart();
    };
    private final Runnable pendingTap = () -> {
        hasPending = false;
        if (listener != null) listener.onSingleTap();
    };
    private final Runnable finishAccumulation = () -> {
        resetScheduled = false;
        count = 0;
        if (listener != null) listener.onSkipEnd();
    };

    public OfflineGestureLayer(Context context) {
        this(context, null);
    }

    public OfflineGestureLayer(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    /** Disables drag gestures while a player panel is open. */
    public void setDragEnabled(boolean enabled) {
        dragEnabled = enabled;
        if (!enabled && tracking) {
            handler.removeCallbacks(holdRunnable);
            finishDrag(false);
        }
    }

    /** Cancels any pending tap/accumulation timers and hides the feedback bubble. */
    public void cancelAll() {
        handler.removeCallbacks(holdRunnable);
        clearPendingTapAndSkip();
        finishDrag(false);
        tracking = false;
        mode = Mode.PENDING;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                handler.removeCallbacks(holdRunnable);
                tracking = true;
                mode = Mode.PENDING;
                downX = event.getX();
                downY = event.getY();
                handler.postDelayed(holdRunnable, HOLD_DELAY_MS);
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                cancelMultiTouch();
                return true;
            case MotionEvent.ACTION_MOVE:
                handleMove(event);
                return true;
            case MotionEvent.ACTION_UP:
                if (!tracking) return false;
                tracking = false;
                handler.removeCallbacks(holdRunnable);
                if (mode != Mode.PENDING) {
                    if (mode == Mode.SEEK) dispatchSeek(event.getX() - downX);
                    finishDrag(true);
                    return true;
                }
                float dx = event.getX() - downX;
                float dy = event.getY() - downY;
                if (dx * dx + dy * dy <= touchSlop * touchSlop) {
                    boolean forward = event.getX() >= getWidth() / 2f;
                    handleTap(forward);
                    performClick();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                tracking = false;
                handler.removeCallbacks(holdRunnable);
                finishDrag(false);
                return true;
            default:
                return true;
        }
    }

    private void handleMove(MotionEvent event) {
        if (!tracking) return;
        if (event.getPointerCount() > 1) {
            cancelMultiTouch();
            return;
        }
        float dx = event.getX() - downX;
        float dy = event.getY() - downY;
        if (mode == Mode.PENDING) {
            if (dx * dx + dy * dy <= touchSlop * touchSlop) return;
            handler.removeCallbacks(holdRunnable);
            mode = Mode.IGNORE;
            clearPendingTapAndSkip();
            if (!dragEnabled || listener == null) return;
            if (Math.abs(dx) > Math.abs(dy)) {
                if (listener.onSeekStart()) mode = Mode.SEEK;
            } else if (Math.abs(dy) > Math.abs(dx)) {
                mode = Mode.ADJUST;
                adjustBrightness = downX < getWidth() / 2f;
                listener.onAdjustStart(adjustBrightness);
            }
        } else if (mode == Mode.HOLD) {
            if (dx * dx + dy * dy > touchSlop * touchSlop) finishDrag(false);
        }
        if (mode == Mode.SEEK) dispatchSeek(dx);
        else if (mode == Mode.ADJUST) dispatchAdjust(event.getY());
    }

    private void cancelMultiTouch() {
        if (!tracking || mode == Mode.IGNORE) return;
        handler.removeCallbacks(holdRunnable);
        clearPendingTapAndSkip();
        finishDrag(false);
    }

    private void finishDrag(boolean commit) {
        Mode previous = mode;
        mode = Mode.IGNORE;
        if (listener == null) return;
        if (previous == Mode.SEEK) listener.onSeekEnd(commit);
        else if (previous == Mode.ADJUST) listener.onAdjustEnd();
        else if (previous == Mode.HOLD) listener.onHoldSpeedEnd();
    }

    private void clearPendingTapAndSkip() {
        handler.removeCallbacks(holdRunnable);
        handler.removeCallbacks(pendingTap);
        handler.removeCallbacks(finishAccumulation);
        hasPending = false;
        resetScheduled = false;
        count = 0;
        if (listener != null) listener.onSkipEnd();
    }

    private void dispatchAdjust(float y) {
        int height = getHeight();
        if (height <= 0) return;
        float deltaRatio = (downY - y) / height;
        if (listener != null) listener.onAdjust(adjustBrightness, deltaRatio);
    }

    private void dispatchSeek(float displacementX) {
        if (listener != null) listener.onSeekPreview(displacementX);
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private void handleTap(boolean forward) {
        long now = SystemClock.uptimeMillis();
        if (hasPending && pendingForward == forward && now - pendingAt < DOUBLE_TAP_WINDOW_MS) {
            handler.removeCallbacks(pendingTap);
            hasPending = false;
            count = 1;
            activeForward = forward;
            dispatchSkip(forward);
            scheduleFinish();
            return;
        }
        if (resetScheduled && activeForward == forward) {
            count++;
            dispatchSkip(forward);
            scheduleFinish();
            return;
        }
        handler.removeCallbacks(pendingTap);
        handler.removeCallbacks(finishAccumulation);
        resetScheduled = false;
        count = 0;
        if (listener != null) listener.onSkipEnd();
        hasPending = true;
        pendingForward = forward;
        pendingAt = now;
        handler.postDelayed(pendingTap, SINGLE_TAP_DELAY_MS);
    }

    private void dispatchSkip(boolean forward) {
        if (listener != null) listener.onSkip(forward, count * STEP_SECONDS);
    }

    private void scheduleFinish() {
        handler.removeCallbacks(finishAccumulation);
        resetScheduled = true;
        handler.postDelayed(finishAccumulation, ACCUMULATE_WINDOW_MS);
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        if ((tracking || mode != Mode.PENDING)
                && (width != oldWidth || height != oldHeight)) {
            cancelAll();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelAll();
        super.onDetachedFromWindow();
    }
}
