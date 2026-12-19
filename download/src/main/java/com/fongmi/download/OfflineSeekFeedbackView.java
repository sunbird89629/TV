package com.fongmi.download;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import androidx.annotation.Nullable;

/** Ripple-style feedback bubble for double-tap rewind/forward, matching the H5 prototype. */
public final class OfflineSeekFeedbackView extends View {

    private static final long SHOW_MS = 900L;

    private final Paint circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrowPath = new Path();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hideRunnable = this::animateHide;
    private final float density;
    private final float scaledDensity;
    @Nullable
    private ValueAnimator scaleAnimator;
    @Nullable
    private ValueAnimator rippleAnimator;
    @Nullable
    private ValueAnimator alphaAnimator;
    private boolean visible;
    private boolean forward;
    private int seconds = 10;
    private float scale = 1f;
    private float ripple = 1f;
    private float alpha = 1f;

    public OfflineSeekFeedbackView(Context context) {
        this(context, null);
    }

    public OfflineSeekFeedbackView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        scaledDensity = getResources().getDisplayMetrics().scaledDensity;
        circlePaint.setStyle(Paint.Style.FILL);
        circlePaint.setColor(Color.WHITE);
        ripplePaint.setStyle(Paint.Style.STROKE);
        ripplePaint.setColor(Color.WHITE);
        ripplePaint.setStrokeWidth(dp(2));
        arrowPaint.setStyle(Paint.Style.FILL);
        arrowPaint.setColor(Color.WHITE);
        textPaint.setColor(Color.WHITE);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(sp(12));
        textPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    public void show(boolean forward, int totalSeconds) {
        this.forward = forward;
        this.seconds = Math.max(10, totalSeconds);
        cancelAnimators();
        handler.removeCallbacks(hideRunnable);
        visible = true;
        alpha = 1f;
        scale = 0.86f;
        ripple = 0f;
        scaleAnimator = ValueAnimator.ofFloat(0.86f, 1f);
        scaleAnimator.setDuration(140)
                .setInterpolator(new DecelerateInterpolator());
        scaleAnimator.addUpdateListener(animation -> {
            scale = (float) animation.getAnimatedValue();
            invalidate();
        });
        scaleAnimator.start();
        rippleAnimator = ValueAnimator.ofFloat(0f, 1f);
        rippleAnimator.setDuration(480)
                .setInterpolator(new DecelerateInterpolator());
        rippleAnimator.addUpdateListener(animation -> {
            ripple = (float) animation.getAnimatedValue();
            invalidate();
        });
        rippleAnimator.start();
        handler.postDelayed(hideRunnable, SHOW_MS);
        invalidate();
    }

    public void hideNow() {
        cancelAnimators();
        handler.removeCallbacks(hideRunnable);
        visible = false;
        invalidate();
    }

    private void animateHide() {
        if (!visible) return;
        cancelAnimators();
        alphaAnimator = ValueAnimator.ofFloat(alpha, 0f);
        alphaAnimator.setDuration(140);
        alphaAnimator.addUpdateListener(animation -> {
            alpha = (float) animation.getAnimatedValue();
            invalidate();
        });
        alphaAnimator.addListener(new SimpleAnimatorListener() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                visible = false;
                alpha = 1f;
                invalidate();
            }
        });
        alphaAnimator.start();
    }

    private void cancelAnimators() {
        if (scaleAnimator != null) {
            scaleAnimator.cancel();
            scaleAnimator = null;
        }
        if (rippleAnimator != null) {
            rippleAnimator.cancel();
            rippleAnimator = null;
        }
        if (alphaAnimator != null) {
            alphaAnimator.cancel();
            alphaAnimator = null;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!visible) return;
        float width = getWidth();
        float height = getHeight();
        if (width <= 0 || height <= 0) return;
        float cx = forward ? width * 0.71875f : width * 0.28125f;
        float cy = height * 0.5f;
        float radius = dp(56);
        canvas.save();
        canvas.translate(cx, cy);
        canvas.scale(scale, scale);
        circlePaint.setAlpha(Math.round(255 * 0.22f * alpha));
        canvas.drawCircle(0, 0, radius, circlePaint);
        if (ripple < 1f) {
            ripplePaint.setAlpha(Math.round(255 * 0.75f * (1f - ripple) * alpha));
            canvas.drawCircle(0, 0, radius * (1f + 0.48f * ripple), ripplePaint);
        }
        arrowPaint.setAlpha(Math.round(255 * alpha));
        canvas.save();
        if (!forward) canvas.scale(-1f, 1f);
        arrowPath.reset();
        float left = -dp(19);
        float top = -dp(24);
        float bottom = -dp(24) + dp(26);
        arrowPath.moveTo(left, top);
        arrowPath.lineTo(left + dp(15), (top + bottom) / 2f);
        arrowPath.lineTo(left, bottom);
        arrowPath.close();
        arrowPath.moveTo(left + dp(19), top);
        arrowPath.lineTo(left + dp(34), (top + bottom) / 2f);
        arrowPath.lineTo(left + dp(19), bottom);
        arrowPath.close();
        canvas.drawPath(arrowPath, arrowPaint);
        canvas.restore();
        textPaint.setAlpha(Math.round(255 * alpha));
        String label = getContext().getString(forward
                ? R.string.offline_player_seek_forward : R.string.offline_player_seek_back, seconds);
        canvas.drawText(label, 0, dp(24), textPaint);
        canvas.restore();
    }

    @Override
    protected void onDetachedFromWindow() {
        hideNow();
        super.onDetachedFromWindow();
    }

    private float dp(float value) {
        return value * density;
    }

    private float sp(float value) {
        return value * scaledDensity;
    }

    private abstract static class SimpleAnimatorListener implements android.animation.Animator.AnimatorListener {
        @Override
        public void onAnimationStart(android.animation.Animator animation) {
        }

        @Override
        public void onAnimationEnd(android.animation.Animator animation) {
        }

        @Override
        public void onAnimationCancel(android.animation.Animator animation) {
        }

        @Override
        public void onAnimationRepeat(android.animation.Animator animation) {
        }
    }
}
