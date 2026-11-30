package com.hyper.podsrx.hook;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/** Crisp vector icons drawn on Canvas for Fusion Device Center quick-action tiles. */
final class NativeQuickActionIconView extends View {
    enum Kind { FIND, CONVERSATION, PERSONALIZED, SETTINGS }

    private final Kind kind;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private int iconColor = 0xCCFFFFFF;

    NativeQuickActionIconView(Context context, Kind kind) {
        super(context);
        this.kind = kind;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(iconColor);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(iconColor);
    }

    void setIconColor(int color) {
        if (this.iconColor == color) return;
        this.iconColor = color;
        stroke.setColor(color);
        fill.setColor(color);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float size = Math.min(getWidth(), getHeight());
        if (size <= 0f) return;
        float left = (getWidth() - size) * 0.5f;
        float top = (getHeight() - size) * 0.5f;
        float unit = size / 24f;
        stroke.setStrokeWidth(1.8f * unit);

        int saved = canvas.save();
        canvas.translate(left, top);
        switch (kind) {
            case FIND -> drawFind(canvas, unit);
            case CONVERSATION -> drawConversation(canvas, unit);
            case PERSONALIZED -> drawPersonalized(canvas, unit);
            case SETTINGS -> drawSettings(canvas, unit);
        }
        canvas.restoreToCount(saved);
    }

    private void drawFind(Canvas canvas, float u) {
        path.reset();
        path.moveTo(6.5f * u, 16.5f * u);
        path.lineTo(6.5f * u, 10.2f * u);
        rect.set(6.5f * u, 4.7f * u, 17.5f * u, 15.7f * u);
        path.arcTo(rect, 180f, 180f, false);
        path.lineTo(17.5f * u, 16.5f * u);
        path.lineTo(19f * u, 18f * u);
        path.lineTo(5f * u, 18f * u);
        path.close();
        canvas.drawPath(path, stroke);

        canvas.drawLine(12f * u, 3.2f * u, 12f * u, 4.7f * u, stroke);
        rect.set(9.8f * u, 18.2f * u, 14.2f * u, 21.4f * u);
        canvas.drawArc(rect, 15f, 150f, false, stroke);
    }

    private void drawConversation(Canvas canvas, float u) {
        canvas.drawCircle(8.6f * u, 8.2f * u, 2.7f * u, stroke);
        rect.set(3.8f * u, 13.2f * u, 13.4f * u, 22.8f * u);
        canvas.drawArc(rect, 192f, 156f, false, stroke);

        rect.set(12.2f * u, 6.2f * u, 18.0f * u, 13.8f * u);
        canvas.drawArc(rect, -48f, 96f, false, stroke);
        rect.set(13.8f * u, 4.0f * u, 21.2f * u, 16.0f * u);
        canvas.drawArc(rect, -52f, 104f, false, stroke);
    }

    private void drawPersonalized(Canvas canvas, float u) {
        float w = 2.4f * u;
        float r = w * 0.5f;
        drawBar(canvas, 5.2f * u, 9.5f * u, 16.5f * u, w, r);
        drawBar(canvas, 9.8f * u, 5.0f * u, 19.0f * u, w, r);
        drawBar(canvas, 14.4f * u, 7.2f * u, 17.5f * u, w, r);
        drawBar(canvas, 19.0f * u, 10.5f * u, 15.8f * u, w, r);
    }

    private void drawBar(Canvas canvas, float cx, float top, float bottom, float width, float radius) {
        rect.set(cx - width * 0.5f, top, cx + width * 0.5f, bottom);
        canvas.drawRoundRect(rect, radius, radius, fill);
    }

    private void drawSettings(Canvas canvas, float u) {
        float cx = 12f * u;
        float cy = 12f * u;
        canvas.drawCircle(cx, cy, 3.0f * u, stroke);
        canvas.drawCircle(cx, cy, 6.2f * u, stroke);
        for (int i = 0; i < 8; i++) {
            double angle = i * (Math.PI / 4.0);
            float cos = (float) Math.cos(angle);
            float sin = (float) Math.sin(angle);
            canvas.drawLine(cx + cos * 6.4f * u, cy + sin * 6.4f * u,
                cx + cos * 8.8f * u, cy + sin * 8.8f * u, stroke);
        }
    }
}
