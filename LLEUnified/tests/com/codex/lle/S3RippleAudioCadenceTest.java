package com.codex.lle;

/** Covers the shared wave and audio cadence in the S3 renderer and its Ink mode. */
public final class S3RippleAudioCadenceTest {
    public static void main(String[] args) {
        assertThreshold(150, 0, false);
        assertThreshold(150, 480, false);
        assertThreshold(150, 720, false);
        assertThreshold(225, 1080, false);
        assertThreshold(300, 1440, false);
        assertThreshold(150, 0, true);
        assertThreshold(144, 720, true);
        assertThreshold(144, 724, true);
        assertThreshold(288, 1440, true);
    }

    private static void assertThreshold(int expected, int shortSide, boolean inkMode) {
        int actual = S3Arm64RippleEffectView.dragRippleThresholdPx(shortSide, inkMode);
        if (actual != expected) {
            throw new AssertionError("shortSide=" + shortSide + " inkMode=" + inkMode
                    + " expected=" + expected + " actual=" + actual);
        }
    }
}
