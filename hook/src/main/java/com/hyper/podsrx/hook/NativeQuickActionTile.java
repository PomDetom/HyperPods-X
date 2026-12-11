package com.hyper.podsrx.hook;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

final class NativeQuickActionTile extends LinearLayout {
    private static final int INACTIVE_BACKGROUND = 0x14FFFFFF;
    private static final int ACTIVE_BACKGROUND = 0xEBFFFFFF;
    private static final int INACTIVE_TINT = 0xCCFFFFFF;
    private static final int ACTIVE_TINT = 0xFF0D84FF;
    private static final long SELECTION_DURATION_MS = 180L;
    private static final ArgbEvaluator COLORS = new ArgbEvaluator();

    private final GradientDrawable background = new GradientDrawable();
    private final NativeQuickActionIconView icon;
    private final TextView label;
    private final ValueAnimator selectionAnimator = new ValueAnimator();
    private float selection;

    NativeQuickActionTile(Context context, float density, int endMargin, NativeQuickActionIconView.Kind kind,
            int labelRes, Typeface typeface) {
        super(context);
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER);
        setFocusable(true);
        LayoutParams params = new LayoutParams(0, Math.round(64f * density), 1f);
        params.setMarginEnd(endMargin);
        setLayoutParams(params);
        int horizontalPadding = Math.round(4f * density);
        setPadding(horizontalPadding, 0, horizontalPadding, 0);
        background.setCornerRadius(18f * density);
        background.setColor(INACTIVE_BACKGROUND);
        setBackground(background);

        icon = new NativeQuickActionIconView(context, kind);
        int iconSize = Math.round(22f * density);
        addView(icon, new LayoutParams(iconSize, iconSize));

        label = new TextView(context);
        LayoutParams labelParams = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        labelParams.topMargin = Math.round(5f * density);
        label.setLayoutParams(labelParams);
        label.setGravity(Gravity.CENTER);
        label.setText(HookStrings.get(context, labelRes));
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setTypeface(typeface);
        label.setTextColor(INACTIVE_TINT);
        addView(label);

        selectionAnimator.setDuration(SELECTION_DURATION_MS);
        selectionAnimator.setInterpolator(new DecelerateInterpolator());
        selectionAnimator.addUpdateListener(animation -> drawSelection((float) animation.getAnimatedValue()));
    }

    void setVisualState(boolean available, boolean canClick, boolean selected) {
        if (isEnabled() != canClick) setEnabled(canClick);
        setAlpha(available ? 1f : 0.4f);
        if (isSelected() == selected) return;

        setSelected(selected);
        selectionAnimator.cancel();
        float target = selected ? 1f : 0f;
        if (isAttachedToWindow() && isLaidOut() && ValueAnimator.areAnimatorsEnabled() && selection != target) {
            selectionAnimator.setFloatValues(selection, target);
            selectionAnimator.start();
        } else {
            drawSelection(target);
        }
    }

    private void drawSelection(float progress) {
        selection = progress;
        background.setColor((int) COLORS.evaluate(progress, INACTIVE_BACKGROUND, ACTIVE_BACKGROUND));
        int tint = (int) COLORS.evaluate(progress, INACTIVE_TINT, ACTIVE_TINT);
        icon.setIconColor(tint);
        label.setTextColor(tint);
    }

    @Override
    protected void onDetachedFromWindow() {
        selectionAnimator.cancel();
        drawSelection(isSelected() ? 1f : 0f);
        super.onDetachedFromWindow();
    }
}
