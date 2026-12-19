package com.codex.lle;

final class FoldCaptureProgress {
    static final int COVER = 1;
    static final int MAIN = 2;
    static final int BOTH = COVER | MAIN;

    private FoldCaptureProgress() {}

    static boolean isCurrent(long bytes, long capturedAt, long requestedAt) {
        return bytes > 0 && (requestedAt <= 0 || capturedAt >= requestedAt);
    }

    static int mask(boolean cover, boolean main) {
        return (cover ? COVER : 0) | (main ? MAIN : 0);
    }

    static int newChecks(int shown, int ready) {
        return ready & ~shown & BOTH;
    }
}
