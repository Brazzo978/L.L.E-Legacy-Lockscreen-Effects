package com.codex.lle;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewOutlineProvider;
import java.util.Random;

/** Still winter illustration with a small foreground snowfall in the app header area. */
final class WinterBackdropView extends View {
    private static final long FRAME_INTERVAL_MS = 33L;
    private final Paint imagePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint snowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect source = new Rect();
    private final Rect destination = new Rect();
    private final Rect visibleArea = new Rect();
    private final Flake[] flakes = new Flake[32];
    private final float density;
    private final long createdAt = SystemClock.uptimeMillis();
    private Bitmap art;
    private boolean animate;

    WinterBackdropView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        snowPaint.setColor(Color.WHITE);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setBackgroundColor(0xff102b48);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), 18f * density);
            }
        });
        setClipToOutline(true);
        Random random = new Random(91L);
        for (int i = 0; i < flakes.length; i++) {
            flakes[i] = new Flake(random);
        }
    }

    void update(boolean inSeason, boolean animationsEnabled) {
        animate = animationsEnabled;
        if (inSeason && art == null) {
            art = BitmapFactory.decodeResource(getResources(), R.drawable.winter_cabin);
            updateCrop();
        } else if (!inSeason) {
            art = null;
        }
        setVisibility(art == null ? GONE : VISIBLE);
        invalidate();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        updateCrop();
    }

    private void updateCrop() {
        int width = getWidth();
        int height = getHeight();
        if (art == null || width == 0 || height == 0) {
            return;
        }
        destination.set(0, 0, width, height);
        float scale = Math.max(width / (float) art.getWidth(),
                height / (float) art.getHeight());
        int cropWidth = Math.round(width / scale);
        int cropHeight = Math.round(height / scale);
        int left = (art.getWidth() - cropWidth) / 2;
        int top = Math.max(0, Math.min(art.getHeight() - cropHeight,
                Math.round(art.getHeight() * 0.727f) - cropHeight / 2));
        source.set(left, top, left + cropWidth, top + cropHeight);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (art == null || !getLocalVisibleRect(visibleArea)) {
            return;
        }
        canvas.drawBitmap(art, source, destination, imagePaint);
        boolean moving = animate && hasWindowFocus() && getWindowVisibility() == VISIBLE;
        float seconds = moving ? (SystemClock.uptimeMillis() - createdAt) / 1000f : 0f;
        for (Flake flake : flakes) {
            float radius = flake.radius * density;
            float y = (flake.y * getHeight() + seconds * flake.speed * density)
                    % (getHeight() + 2f * radius) - radius;
            float x = flake.x * getWidth()
                    + (float) Math.sin(seconds * flake.sway + flake.y * 6f) * 5f * density;
            snowPaint.setAlpha(flake.alpha);
            canvas.drawCircle(x, y, radius, snowPaint);
        }
        if (moving) {
            postInvalidateDelayed(FRAME_INTERVAL_MS);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (hasWindowFocus) {
            invalidate();
        }
    }

    private static final class Flake {
        final float x;
        final float y;
        final float radius;
        final float speed;
        final float sway;
        final int alpha;

        Flake(Random random) {
            x = random.nextFloat();
            y = random.nextFloat();
            radius = 0.6f + random.nextFloat() * 1.25f;
            speed = 9f + random.nextFloat() * 17f;
            sway = 0.8f + random.nextFloat() * 0.8f;
            alpha = 95 + random.nextInt(115);
        }
    }
}
