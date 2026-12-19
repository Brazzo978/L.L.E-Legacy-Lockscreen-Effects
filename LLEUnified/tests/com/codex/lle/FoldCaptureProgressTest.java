package com.codex.lle;

public final class FoldCaptureProgressTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Unexpected Fold capture status");
    }

    public static void main(String[] args) {
        check(!FoldCaptureProgress.isCurrent(0, 100, 100));
        check(!FoldCaptureProgress.isCurrent(25, 99, 100));
        check(FoldCaptureProgress.isCurrent(25, 100, 100));
        check(FoldCaptureProgress.isCurrent(25, 101, 100));
        check(FoldCaptureProgress.isCurrent(25, 0, 0));
        check(FoldCaptureProgress.mask(false, false) == 0);
        check(FoldCaptureProgress.mask(true, false) == 1);
        check(FoldCaptureProgress.mask(false, true) == 2);
        check(FoldCaptureProgress.mask(true, true) == 3);
        int[][] expected = {{0,1,2,3}, {0,0,2,2}, {0,1,0,1}, {0,0,0,0}};
        for (int previous = 0; previous <= 3; previous++) {
            for (int current = 0; current <= 3; current++) {
                check(FoldCaptureProgress.newChecks(previous, current) == expected[previous][current]);
            }
        }
        System.out.println("PASS Fold capture (25 checks)");
    }
}
