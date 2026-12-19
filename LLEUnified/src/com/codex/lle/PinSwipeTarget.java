package com.codex.lle;

import android.os.Build;
import android.view.Display;

/** Immutable coordinates of the panel that received the gesture DOWN. */
final class PinSwipeTarget {
    final int id;
    final int width;
    final int height;
    final int rotation;
    final String profile;

    PinSwipeTarget(int id, int width, int height, int rotation, String profile) {
        this.id = id;
        this.width = width;
        this.height = height;
        this.rotation = rotation;
        this.profile = profile;
    }

    // Display 0 may survive a fold even though its size or touch calibration changed.
    boolean matches(int displayId, int w, int h, int currentRotation, String currentProfile) {
        return id >= 0 && id == displayId && width > 1 && height > 1
                && width == w && height == h && rotation == currentRotation
                && profile != null && profile.equals(currentProfile);
    }

    boolean canDispatch(int sdk, int state) {
        if (sdk < Build.VERSION_CODES.N || id < 0) return false;
        if (id != Display.DEFAULT_DISPLAY && sdk < Build.VERSION_CODES.R) return false;
        return state == Display.STATE_ON
                || (id == Display.DEFAULT_DISPLAY && state == Display.STATE_UNKNOWN);
    }

    // Used only when more than one internal panel is awake. Never use array order
    // or the previously selected panel as evidence of which display has focus.
    static final class Focus {
        private int focused = Display.INVALID_DISPLAY;
        private int active = Display.INVALID_DISPLAY;
        private boolean conflictingFocus;
        private boolean conflictingActivity;

        void note(int id, boolean hasFocus, boolean isActive) {
            if (hasFocus) {
                conflictingFocus |= focused != Display.INVALID_DISPLAY && focused != id;
                focused = id;
            }
            if (isActive) {
                conflictingActivity |= active != Display.INVALID_DISPLAY && active != id;
                active = id;
            }
        }

        int displayId() {
            if (conflictingFocus || conflictingActivity
                    || (focused != Display.INVALID_DISPLAY && active != Display.INVALID_DISPLAY
                    && focused != active)) return Display.INVALID_DISPLAY;
            return focused != Display.INVALID_DISPLAY ? focused : active;
        }
    }
}
