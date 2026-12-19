package com.codex.lle;

import android.view.Display;

public final class PinSwipeTargetTest {
    private static int checks;

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
        checks++;
    }

    public static void main(String[] args) {
        PinSwipeTarget cover = new PinSwipeTarget(0, 1080, 2520, 0, "cover");
        PinSwipeTarget main = new PinSwipeTarget(1, 1968, 2184, 0, "main");
        check(cover.canDispatch(24, Display.STATE_ON), "Android 7 primary");
        check(cover.canDispatch(29, Display.STATE_ON), "Android 10 primary");
        check(!cover.canDispatch(23, Display.STATE_ON), "gesture API unavailable");
        check(!main.canDispatch(29, Display.STATE_ON), "no implicit display 0");
        check(main.canDispatch(30, Display.STATE_ON), "Android 11 explicit panel");
        check(main.canDispatch(36, Display.STATE_ON), "recent Android");
        check(!main.canDispatch(35, Display.STATE_UNKNOWN), "unknown secondary");
        check(cover.canDispatch(35, Display.STATE_UNKNOWN), "unknown primary");
        check(!cover.canDispatch(35, Display.STATE_OFF), "panel off");
        check(!main.canDispatch(35, Display.STATE_DOZE), "AOD");
        check(!main.canDispatch(35, Display.STATE_DOZE_SUSPEND), "AOD suspended");
        check(cover.matches(0, 1080, 2520, 0, "cover"), "unchanged cover");
        check(main.matches(1, 1968, 2184, 0, "main"), "unchanged main");
        check(!main.matches(0, 1968, 2184, 0, "main"), "id changed on retry");
        check(!cover.matches(1, 1080, 2520, 0, "cover"), "other panel, identical size");
        check(!cover.matches(0, 1968, 2184, 0, "cover"), "same logical id, new size");
        check(!main.matches(1, 1968, 2184, 2, "main"), "half turn");
        check(!main.matches(1, 1968, 2184, 0, "single"), "profile changed");
        check(!main.matches(-1, 1968, 2184, 0, "main"), "display removed");
        check(!new PinSwipeTarget(-1, 10, 10, 0, "single").canDispatch(35, Display.STATE_ON),
                "invalid origin");
        check(!new PinSwipeTarget(0, 1, 1, 0, "single").matches(0, 1, 1, 0, "single"),
                "unavailable geometry");
        PinSwipeTarget.Focus focus = new PinSwipeTarget.Focus();
        focus.note(0, false, false);
        check(focus.displayId() == -1, "no evidence");
        focus.note(1, false, true);
        check(focus.displayId() == 1, "active only");
        focus.note(1, true, true);
        check(focus.displayId() == 1, "same panel");
        focus.note(0, true, false);
        check(focus.displayId() == -1, "two focused panels");
        focus = new PinSwipeTarget.Focus();
        focus.note(1, true, false);
        check(focus.displayId() == 1, "focused only");
        focus.note(0, false, true);
        check(focus.displayId() == -1, "conflicting active and focused");
        focus = new PinSwipeTarget.Focus();
        focus.note(0, false, true);
        focus.note(1, false, true);
        check(focus.displayId() == -1, "two active panels");
        System.out.println("PinSwipeTargetTest PASS (" + checks + " checks)");
    }
}
