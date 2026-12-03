package com.codex.lle;

/** Distances used to advance a wave and emit the associated touch sound. */
final class RippleGestureCadence {
    private static final int STOCK_THRESHOLD_PX = 150;
    private static final int S3_REFERENCE_SHORT_SIDE_PX = 720;

    private RippleGestureCadence() {
    }

    static int waterThresholdPx(int shortSide) {
        int scaled = Math.round(STOCK_THRESHOLD_PX
                * (shortSide / (float) S3_REFERENCE_SHORT_SIDE_PX));
        return Math.max(STOCK_THRESHOLD_PX, scaled);
    }

    static int inkThresholdPx(int shortSide) {
        // Indigo and the ENB4 Keyguard setRippleConfiguration both truncate this ratio.
        return shortSide > 0 ? (int) (0.2f * shortSide) : STOCK_THRESHOLD_PX;
    }
}
