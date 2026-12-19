package com.codex.lle;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Read-only snapshot of the two Fold captures for the wallpaper step. */
public final class FoldCaptureChecklist extends LinearLayout {
    public FoldCaptureChecklist(Context context, boolean coverReady, boolean mainReady,
            int animateMask) {
        super(context);
        setOrientation(VERTICAL);
        AppAppearance.Palette palette = AppAppearance.palette(context);
        addScreen("Cover screen", coverReady, (animateMask & 1) != 0, palette);
        addScreen("Main screen", mainReady, (animateMask & 2) != 0, palette);
    }

    private void addScreen(String title, boolean ready, boolean animate,
            AppAppearance.Palette palette) {
        Context context = getContext();
        String status = ready ? "Captured" : "To capture";
        // Darker light-theme tones keep the small status text legible on white.
        int tone = ready ? (palette.dark ? 0xff56d89f : 0xff116b49)
                : (palette.dark ? 0xffffbf66 : 0xff905009);
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable background = new GradientDrawable();
        background.setColor(palette.surface);
        background.setCornerRadius(dp(16));
        background.setStroke(dp(1), (tone & 0x00ffffff) | 0x48000000);
        row.setBackground(background);
        row.setContentDescription(title + ", " + status);
        row.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);

        row.addView(new Mark(context, tone, ready, ready && animate), dp(26), dp(26));
        LinearLayout labels = new LinearLayout(context);
        labels.setOrientation(VERTICAL);
        labels.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        labels.addView(label(title, 15, palette.text));
        labels.addView(label(status, 13, tone));
        LayoutParams textParams = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        textParams.setMarginStart(dp(10));
        row.addView(labels, textParams);
        LayoutParams params = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        if (getChildCount() != 0) params.topMargin = dp(6);
        addView(row, params);
    }

    private TextView label(String text, int sp, int color) {
        TextView view = new TextView(getContext());
        view.setText(text);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static final class Mark extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean ready;
        private boolean pending;
        private float progress = 1f;
        private ValueAnimator animator;

        Mark(Context context, int tone, boolean ready, boolean animate) {
            super(context);
            this.ready = ready;
            pending = animate;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            paint.setColor(tone);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override protected void onDraw(Canvas canvas) {
            if (pending) {
                pending = false;
                if (animationsEnabled()) {
                    progress = 0f;
                    animator = ValueAnimator.ofFloat(0f, 1f);
                    animator.setDuration(340);
                    animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                        @Override public void onAnimationUpdate(ValueAnimator value) {
                            progress = value.getAnimatedFraction();
                            invalidate();
                        }
                    });
                    animator.start();
                }
            }
            canvas.save();
            canvas.scale(getWidth() / 26f, getHeight() / 26f);
            paint.setStrokeWidth(1.8f);
            canvas.drawCircle(13, 13, 11, paint);
            paint.setStrokeWidth(2.4f);
            if (ready) {
                float first = Math.min(1f, progress * 3f);
                canvas.drawLine(7.5f, 13, 7.5f + 3.5f * first, 13 + 3.5f * first, paint);
                if (progress > 1f / 3f) {
                    float second = (progress * 3f - 1f) / 2f;
                    canvas.drawLine(11, 16.5f, 11 + 7f * second, 16.5f - 7f * second, paint);
                }
            } else {
                canvas.drawLine(13, 7.5f, 13, 13.5f, paint);
                canvas.drawPoint(13, 18, paint);
            }
            canvas.restore();
        }

        private boolean animationsEnabled() {
            if (Build.VERSION.SDK_INT >= 26) return ValueAnimator.areAnimatorsEnabled();
            return Settings.Global.getFloat(getContext().getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
        }

        @Override protected void onDetachedFromWindow() {
            if (animator != null) {
                animator.cancel();
                animator = null;
                progress = 1f;
            }
            super.onDetachedFromWindow();
        }
    }
}
