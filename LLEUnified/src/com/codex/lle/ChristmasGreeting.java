package com.codex.lle;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.SystemClock;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** A small in-app Christmas card. It never uses the lockscreen overlay service. */
final class ChristmasGreeting {
    private ChristmasGreeting() {}

    static Dialog create(Activity owner, Bitmap cabin, boolean animate) {
        ScrollView scroll = new ScrollView(owner);
        LinearLayout card = new LinearLayout(owner);
        card.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(card);
        card.addView(new Lights(owner, cabin, animate),
                LinearLayout.LayoutParams.MATCH_PARENT, dp(owner, 178));
        TextView title = new TextView(owner);
        title.setText(R.string.christmas_greeting);
        title.setTextSize(25);
        title.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        title.setGravity(Gravity.CENTER);
        title.setPadding(dp(owner, 16), dp(owner, 18), dp(owner, 16), dp(owner, 5));
        card.addView(title);
        TextView thanks = new TextView(owner);
        SpannableString signature = new SpannableString(owner.getString(R.string.christmas_thanks));
        int heart = signature.toString().indexOf('\u2665');
        if (heart >= 0) {
            signature.setSpan(new ForegroundColorSpan(0xffed4052), heart, heart + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        thanks.setText(signature);
        thanks.setTextSize(16);
        thanks.setGravity(Gravity.CENTER);
        thanks.setPadding(dp(owner, 16), 0, dp(owner, 16), dp(owner, 10));
        card.addView(thanks);
        card.addView(new Ornaments(owner),
                LinearLayout.LayoutParams.MATCH_PARENT, dp(owner, 58));
        AlertDialog dialog = new AlertDialog.Builder(owner)
                .setView(scroll)
                .setPositiveButton(R.string.christmas_close, null)
                .create();
        dialog.setOwnerActivity(owner);
        return dialog;
    }

    private static int dp(Context context, int value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }

    /** A row of hand-drawn snow crystals and glass ornaments beneath the signature. */
    private static final class Ornaments extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path flake = new Path();
        private final int[] colors = { 0xffdb4052, 0xff00998d, 0xffdb4052 };

        Ornaments(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            paint.setStrokeCap(Paint.Cap.ROUND);
            flake.moveTo(0f, 0f);
            flake.lineTo(0f, -10f);
            flake.moveTo(-3f, -8f);
            flake.lineTo(0f, -5f);
            flake.lineTo(3f, -8f);
        }

        @Override protected void onDraw(Canvas canvas) {
            float scale = Math.min(getWidth() / 258f, getHeight() / 58f);
            canvas.translate(getWidth() / 2f, 0f);
            canvas.scale(scale, scale);
            for (int i = -3; i <= 3; i++) {
                canvas.save();
                canvas.translate(i * 35f, 0f);
                if ((i & 1) != 0) {
                    canvas.translate(0f, 24f);
                    canvas.rotate(i * 7f);
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(1.7f);
                    paint.setColor(0xff54a7ca);
                    for (int arm = 0; arm < 6; arm++) {
                        canvas.drawPath(flake, paint);
                        canvas.rotate(60f);
                    }
                } else {
                    float y = i == 0 ? 34f : 24f;
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(0xffdfad4c);
                    paint.setStrokeWidth(1.4f);
                    canvas.drawLine(0f, 1f, 0f, y - 10f, paint);
                    canvas.drawRoundRect(-3.7f, y - 14f, 3.7f, y - 9f, 1.4f, 1.4f, paint);
                    paint.setColor(colors[(i + 2) / 2]);
                    canvas.drawCircle(0f, y, 11f, paint);
                    paint.setColor(0xffffe39c);
                    canvas.drawRect(-10.9f, y - 1.5f, 10.9f, y + 1.5f, paint);
                    paint.setColor(0xcfffffff);
                    canvas.drawCircle(-4f, y - 5f, 2.2f, paint);
                }
                canvas.restore();
            }
        }
    }

    private static final class Lights extends View {
        private static final int[] COLORS = {
                0xffffce66, 0xffff646b, 0xff65e9c2, 0xffffebac, 0xff8ad9ff
        };
        private final Bitmap cabin;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Rect crop = new Rect();
        private final Rect frame = new Rect();
        private final Path wire = new Path();
        private final boolean animate;
        private final float density;

        Lights(Context context, Bitmap art, boolean animate) {
            super(context);
            this.animate = animate;
            density = getResources().getDisplayMetrics().density;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setBackgroundColor(0xff102b48);
            // The winter theme may be switched off. Decode a small copy only in that case.
            if (art == null) {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = 2;
                art = BitmapFactory.decodeResource(getResources(), R.drawable.winter_cabin, options);
            }
            cabin = art;
        }

        private float cordY(float t) {
            float u = t <= 0.5f ? t * 2f : (t - 0.5f) * 2f;
            return density * (5f + 60f * u * (1f - u));
        }

        @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            frame.set(0, 0, w, h);
            wire.reset();
            wire.moveTo(0f, cordY(0f));
            wire.quadTo(w * 0.25f, 35f * density, w * 0.5f, cordY(0.5f));
            wire.quadTo(w * 0.75f, 35f * density, w, cordY(1f));
            if (cabin == null || w <= 0 || h <= 0) return;
            int bw = cabin.getWidth(), bh = cabin.getHeight();
            float scale = Math.max(w / (float) bw, h / (float) bh);
            int cw = Math.round(w / scale), ch = Math.round(h / scale);
            int x = (bw - cw) / 2;
            int y = Math.max(0, Math.min(bh - ch, Math.round(bh * 0.72f - ch / 2f)));
            crop.set(x, y, x + cw, y + ch);
        }

        @Override protected void onDraw(Canvas canvas) {
            if (cabin != null) canvas.drawBitmap(cabin, crop, frame, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.6f * density);
            paint.setColor(0xff092437);
            canvas.drawPath(wire, paint);
            paint.setStyle(Paint.Style.FILL);
            boolean twinkle = animate && hasWindowFocus() && isShown()
                    && getWindowVisibility() == VISIBLE;
            double phase = (SystemClock.uptimeMillis() % 3600L) * Math.PI / 1800.0;
            int count = Math.max(8, Math.min(20, Math.round(getWidth() / (24f * density))));
            for (int i = 0; i < count; i++) {
                float t = (i + 0.5f) / count;
                float x = getWidth() * t, y = cordY(t) + density * 8f;
                paint.setColor(0xff092437);
                canvas.drawRect(x - 2f * density, y - 9f * density,
                        x + 2f * density, y - 2f * density, paint);
                paint.setColor(COLORS[i % COLORS.length]);
                float glow = twinkle ? (float) (0.75 + 0.25 * Math.sin(phase + 2.4 * i)) : 1f;
                for (int layer = 3; layer > 0; layer--) {
                    paint.setAlpha(Math.round(glow * (65 - 16 * layer)));
                    canvas.drawCircle(x, y, density * (4 + 3 * layer), paint);
                }
                paint.setAlpha(255);
                canvas.drawOval(x - 3.2f * density, y - 4.5f * density,
                        x + 3.2f * density, y + 4.5f * density, paint);
                paint.setColor(0xfffff8dd);
                canvas.drawCircle(x - density, y - density, 1.15f * density, paint);
            }
            if (twinkle) postInvalidateDelayed(66L);
        }

        @Override public void onWindowFocusChanged(boolean focused) {
            super.onWindowFocusChanged(focused);
            if (focused) invalidate();
        }
    }
}
