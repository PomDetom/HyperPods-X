package com.hyper.podsrx.hook;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;

/** Volume-bar-style capsule progress slider for Fusion Device Center adaptive strength. */
final class NativeAdaptiveSliderView extends View {
    interface OnSliderChangeListener {
        void onSliderChanged(int value, boolean released);
    }

    private static final float BAR_HEIGHT_DP = 20f;
    private static final float PREFERRED_HEIGHT_DP = 28f;
    private static final float MIN_CAP_DP = 6f;
    private static final float ANCHOR_DOT_RADIUS_DP = 2f;

    private static final int TRACK_BG = 0x1FFFFFFF;
    private static final int FILL_PRIMARY = 0xEBFFFFFF;
    private static final int ANCHOR_ON_FILL = 0x59000000;
    private static final int ANCHOR_ON_TRACK = 0x4DFFFFFF;

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint anchorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF barRect = new RectF();
    private final RectF fillRect = new RectF();
    private final Path capsulePath = new Path();

    private final float density;
    private int value = 50;
    private boolean dragging;
    private final int touchSlop;
    private float downX, downY;
    private boolean tracking;
    private OnSliderChangeListener listener;
    private Runnable anchorHapticListener;

    NativeAdaptiveSliderView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        trackPaint.setStyle(Paint.Style.FILL);
        trackPaint.setColor(TRACK_BG);
        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(FILL_PRIMARY);
        anchorPaint.setStyle(Paint.Style.FILL);
        setClickable(true);
    }

    void setOnSliderChangeListener(OnSliderChangeListener listener) {
        this.listener = listener;
    }

    void setOnAnchorHapticListener(Runnable listener) {
        this.anchorHapticListener = listener;
    }

    int getValue() {
        return value;
    }

    boolean isDragging() {
        return dragging;
    }

    void setValue(int next) {
        if (dragging) return;
        int clamped = clamp(next);
        if (this.value == clamped) return;
        this.value = clamped;
        invalidate();
    }

    @Override
    public void setEnabled(boolean enabled) {
        if (isEnabled() == enabled) return;
        super.setEnabled(enabled);
        setAlpha(enabled ? 1f : 0.4f);
        if (!enabled && tracking) {
            tracking = false;
            dragging = false;
            requestDisallowIntercept(false);
            invalidate();
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desiredHeight = Math.round(dp(PREFERRED_HEIGHT_DP));
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = resolveSize(desiredHeight, heightMeasureSpec);
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float width = getWidth();
        if (width <= 0f) return;

        float barHeight = Math.min(dp(BAR_HEIGHT_DP), getHeight());
        float centerY = getHeight() * 0.5f;
        float top = centerY - barHeight * 0.5f;
        float bottom = centerY + barHeight * 0.5f;
        float radius = barHeight * 0.5f;

        barRect.set(0f, top, width, bottom);
        capsulePath.reset();
        capsulePath.addRoundRect(barRect, radius, radius, Path.Direction.CW);

        int save = canvas.save();
        canvas.clipPath(capsulePath);

        canvas.drawRect(barRect, trackPaint);

        float fillX = (value / 100f) * width;
        float drawRight = Math.max(fillX, dp(MIN_CAP_DP));
        fillRect.set(0f, top, drawRight, bottom);
        canvas.drawRect(fillRect, fillPaint);

        float midX = width * 0.5f;
        anchorPaint.setColor(value >= 50 ? ANCHOR_ON_FILL : ANCHOR_ON_TRACK);
        canvas.drawCircle(midX, centerY, dp(ANCHOR_DOT_RADIUS_DP), anchorPaint);

        canvas.restoreToCount(save);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) return false;
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN -> {
                downX = event.getX();
                downY = event.getY();
                tracking = true;
                return true;
            }
            case MotionEvent.ACTION_MOVE -> {
                if (!tracking) return false;
                if (!dragging) {
                    float dx = Math.abs(event.getX() - downX);
                    float dy = Math.abs(event.getY() - downY);
                    if (Math.max(dx, dy) <= touchSlop) return true;
                    if (dy >= dx) {
                        tracking = false;
                        return false;
                    }
                    dragging = true;
                    requestDisallowIntercept(true);
                }
                int previous = value;
                int next = valueFromX(event.getX());
                if (next != previous) {
                    value = next;
                    invalidate();
                    if (crossedAnchor(previous, next) || isAnchor(next)) triggerAnchorHaptic();
                    if (listener != null) listener.onSliderChanged(next, false);
                }
                return true;
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!tracking) return false;
                tracking = false;
                if (!dragging && action == MotionEvent.ACTION_CANCEL) return true;
                int previous = value;
                int next = action == MotionEvent.ACTION_UP ? valueFromX(event.getX()) : value;
                dragging = false;
                value = next;
                requestDisallowIntercept(false);
                invalidate();
                if (next != previous && (crossedAnchor(previous, next) || isAnchor(next))) triggerAnchorHaptic();
                if (listener != null) listener.onSliderChanged(next, true);
                if (action == MotionEvent.ACTION_UP) performClick();
                return true;
            }
            default -> {
                return super.onTouchEvent(event);
            }
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private int valueFromX(float x) {
        float width = getWidth();
        if (width <= 0f) return value;
        float fraction = Math.max(0f, Math.min(1f, x / width));
        return clamp(Math.round(fraction * 100f));
    }

    private void requestDisallowIntercept(boolean disallow) {
        ViewParent parent = getParent();
        if (parent != null) parent.requestDisallowInterceptTouchEvent(disallow);
    }

    private void triggerAnchorHaptic() {
        if (anchorHapticListener != null) anchorHapticListener.run();
    }

    private float dp(float valueDp) {
        return valueDp * density;
    }

    private static int clamp(int value) {
        return Math.max(0, Math.min(100, value));
    }

    private static boolean isAnchor(int value) {
        return value == 0 || value == 50 || value == 100;
    }

    private static boolean crossedAnchor(int previous, int next) {
        if (previous == next) return false;
        int min = Math.min(previous, next);
        int max = Math.max(previous, next);
        return (min < 50 && max > 50) || next == 0 || next == 50 || next == 100;
    }
}
