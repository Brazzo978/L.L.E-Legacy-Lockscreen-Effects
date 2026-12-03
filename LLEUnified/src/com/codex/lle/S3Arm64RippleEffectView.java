package com.codex.lle;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;

import com.android.internal.policy.impl.keyguard.sec.JniWaterRippleRender;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Isolated lifecycle host for the app-owned ARM64 S3 Water Ripple port.
 *
 * <p>This is the ARM64 beta renderer selected by the S3 picker entry. It serializes
 * simulation, bitmap upload and all GLES calls on the GLSurfaceView render thread. The original
 * process-global native semantics are preserved with an explicit single-owner gate.</p>
 */
public final class S3Arm64RippleEffectView extends GLSurfaceView
        implements UnlockEffectRenderer, BackgroundSourceRenderer, UnlockEffectReadiness {
    private static final String TAG = "LLE64S3Ripple";
    private static final long GL_CLEANUP_TIMEOUT_MS = 350L;
    private static final long LONG_PRESS_RIPPLE_MS = 600L;
    private static final int STOCK_DRAG_RIPPLE_THRESHOLD_PX = 150;
    private static final int INK_DRAG_RIPPLE_THRESHOLD_PX = 180;
    private static final int STOCK_REFERENCE_SHORT_SIDE_PX = 720;
    private static final int DRAG_SOUND_FADE_STEPS = 5;
    private static final long DRAG_SOUND_FADE_STEP_MS = 10L;
    /* The original renderer advances the solver once per frame and targets a 60 Hz display.
     * Keep that intended cadence on a monotonic clock so faster panels change presentation
     * smoothness only, never propagation speed. */
    private static final int SIMULATION_HZ = 60;
    private static final int MAX_SIMULATION_STEPS_PER_FRAME = 4;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    /* A compositor/pause gap is discarded rather than replaying several old
     * wave frames after unlock.  66.667 ms is four recovered 60 Hz ticks. */
    private static final long MAX_ADAPTIVE_FRAME_DELTA_NS = 66_666_667L;

    private static final AtomicReference<S3Arm64RippleEffectView> NATIVE_OWNER =
            new AtomicReference<>();

    private final boolean inkMode;
    private final boolean adaptiveRefresh;
    private final EffectWorkshopConfig.Values workshop;
    private final RippleRenderer rippleRenderer = new RippleRenderer();
    private final Object bitmapLock = new Object();
    private final Set<Bitmap> ownedBitmaps = Collections.newSetFromMap(
            new IdentityHashMap<Bitmap, Boolean>());
    private final Object touchSoundLock = new Object();
    private final Handler touchSoundHandler = new Handler(Looper.getMainLooper());
    private final Object readinessLock = new Object();

    private volatile boolean destroyed;
    private volatile boolean paused;
    private volatile boolean externalBackground;
    private final boolean ownsNativeSlot;

    private long gestureDownTimeMs;
    private float lastScreenX;
    private float lastScreenY;
    private long backgroundSerial;
    private volatile int backgroundDebugSourceWidth;
    private volatile int backgroundDebugSourceHeight;
    private volatile int backgroundDebugInitialTargetWidth;
    private volatile int backgroundDebugInitialTargetHeight;
    private volatile int backgroundDebugSurfaceWidth;
    private volatile int backgroundDebugSurfaceHeight;
    private volatile int backgroundDebugActiveWidth;
    private volatile int backgroundDebugActiveHeight;
    private volatile int backgroundDebugMapPasses;
    private volatile boolean backgroundDebugDeferredUntilSurface;
    private volatile String backgroundDebugStatus = "not_set";
    private Runnable affordanceRunnable;
    private volatile int affordanceGeneration;
    private SoundPool touchSoundPool;
    private int touchDownSoundId;
    private int touchUpSoundId;
    private int lastTouchStreamId;
    private final Set<Integer> loadedTouchSoundIds = new HashSet<Integer>();
    private final Set<Integer> pendingTouchSoundIds = new HashSet<Integer>();
    private int readinessState = UnlockEffectReadiness.STATE_CONSTRUCTED;
    private String readinessDetail = "constructed";
    private UnlockEffectReadiness.ReadinessListener readinessListener;

    public S3Arm64RippleEffectView(Context context) {
        this(context, false, false);
    }

    S3Arm64RippleEffectView(Context context, boolean inkMode) {
        this(context, inkMode, false);
    }

    S3Arm64RippleEffectView(Context context, boolean inkMode, boolean adaptiveRefresh) {
        super(context);
        this.inkMode = inkMode;
        workshop = EffectWorkshopPrefs.values(context, inkMode ? 12 : 10);
        this.adaptiveRefresh = adaptiveRefresh;
        ownsNativeSlot = NATIVE_OWNER.compareAndSet(null, this);

        setEGLContextClientVersion(2);
        setEGLConfigChooser(8, 8, 8, 8, 16, 0);
        setPreserveEGLContextOnPause(false);
        setZOrderOnTop(true);
        getHolder().setFormat(PixelFormat.TRANSLUCENT);
        setBackgroundColor(Color.TRANSPARENT);
        setRenderer(rippleRenderer);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
        initializeTouchSounds(context);

        if (!ownsNativeSlot) {
            Log.e(TAG, effectName() + " singleton already owned; this view stays inert");
            failReadiness("native singleton already owned");
        } else if (!S3RippleLifecycleNative.isAvailable()) {
            failReadiness("native bridge unavailable");
        }
    }

    @Override
    public int getReadinessState() {
        synchronized (readinessLock) {
            return readinessState;
        }
    }

    @Override
    public String getReadinessDetail() {
        synchronized (readinessLock) {
            return readinessDetail;
        }
    }

    @Override
    public void setReadinessListener(UnlockEffectReadiness.ReadinessListener listener) {
        synchronized (readinessLock) {
            readinessListener = listener;
        }
        notifyReadinessListener(listener);
    }

    @Override
    public View asView() {
        return this;
    }

    @Override
    public String effectName() {
        return inkMode ? "N4 Ink in Water ARM64" : "S3 Water Ripple ARM64";
    }

    /**
     * True when this view owns the process singleton and the complete v3 native overlay bridge
     * can be called. Asynchronous GL setup/render failures make subsequent checks return false.
     */
    boolean isReady() {
        return ownsNativeSlot
                && !destroyed
                && S3RippleLifecycleNative.isAvailable()
                && !rippleRenderer.hasInitializationFailed();
    }

    @Override
    public void beginGesture(float screenX, float screenY) {
        cancelPendingAffordance();
        if (!canAcceptCommands()) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        gestureDownTimeMs = now;
        lastScreenX = screenX;
        lastScreenY = screenY;
        queueTouch(MotionEvent.ACTION_DOWN, screenX, screenY, now, now);
    }

    @Override
    public void updateGesture(float screenX, float screenY) {
        if (!canAcceptCommands()) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        long down = gestureDownTimeMs != 0L ? gestureDownTimeMs : now;
        lastScreenX = screenX;
        lastScreenY = screenY;
        queueTouch(MotionEvent.ACTION_MOVE, screenX, screenY, down, now);
    }

    /** Realigns the incremental drag origin after Samsung-style multi-touch suppression. */
    public void realignGesture(float screenX, float screenY) {
        if (!canAcceptCommands()) {
            return;
        }
        final long eventTime = SystemClock.uptimeMillis();
        final float[] local = toLocalCoordinates(screenX, screenY);
        lastScreenX = screenX;
        lastScreenY = screenY;
        queueEvent(new Runnable() {
            @Override
            public void run() {
                rippleRenderer.realignTouch(local[0], local[1], eventTime);
            }
        });
    }

    @Override
    public void finishGesture(boolean completed) {
        finishGestureAt(lastScreenX, lastScreenY, completed);
    }

    /** Sends the terminal UP at its real screen coordinates without synthesizing a MOVE. */
    public void finishGestureAt(float screenX, float screenY, boolean completed) {
        if (!canAcceptCommands()) {
            gestureDownTimeMs = 0L;
            return;
        }
        long now = SystemClock.uptimeMillis();
        long down = gestureDownTimeMs != 0L ? gestureDownTimeMs : now;
        lastScreenX = screenX;
        lastScreenY = screenY;
        queueTouch(MotionEvent.ACTION_UP, screenX, screenY, down, now);
        gestureDownTimeMs = 0L;
    }

    @Override
    public void cancelGesture() {
        if (canAcceptCommands()) {
            long now = SystemClock.uptimeMillis();
            long down = gestureDownTimeMs != 0L ? gestureDownTimeMs : now;
            queueTouch(MotionEvent.ACTION_CANCEL, lastScreenX, lastScreenY, down, now);
        }
        gestureDownTimeMs = 0L;
    }

    @Override
    public void resetEffect() {
        cancelPendingAffordance();
        if (!canAcceptCommands()) {
            return;
        }
        queueEvent(new Runnable() {
            @Override
            public void run() {
                rippleRenderer.resetSimulation();
                requestRender();
            }
        });
    }

    @Override
    public void warmUp() {
        if (!destroyed && paused) {
            onResume();
        } else if (canAcceptCommands()) {
            requestRender();
        }
    }

    @Override
    public void showUnlockAffordance(final Rect screenRect, long startDelayMs) {
        if (!canAcceptCommands()) {
            return;
        }
        cancelPendingAffordance();
        final int generation = affordanceGeneration;
        final Rect target = screenRect == null
                ? new Rect(0, 0, Math.max(1, getWidth()), Math.max(1, getHeight()))
                : new Rect(screenRect);
        affordanceRunnable = new Runnable() {
            @Override
            public void run() {
                affordanceRunnable = null;
                if (!canAcceptCommands() || generation != affordanceGeneration
                        || !OverlayPrefs.unlockHintAllowedNow(getContext())) {
                    return;
                }
                final long eventTime = SystemClock.uptimeMillis();
                final float[] local = toLocalCoordinates(
                        target.exactCenterX(), target.exactCenterY());
                queueEvent(new Runnable() {
                    @Override
                    public void run() {
                        rippleRenderer.injectAffordance(
                                local[0], local[1], eventTime, generation);
                    }
                });
                requestRender();
            }
        };
        postDelayed(affordanceRunnable, Math.max(0L, startDelayMs));
    }

    @Override
    public boolean hasBackgroundSourceBitmap() {
        return externalBackground;
    }

    @Override
    public void setBackgroundSourceBitmap(Bitmap source, final String sourceName) {
        if (!canAcceptCommands() || source == null || source.isRecycled()) {
            return;
        }

        final int viewWidth = getWidth();
        final int viewHeight = getHeight();
        final int resourceWidth = getResources().getDisplayMetrics().widthPixels;
        final int resourceHeight = getResources().getDisplayMetrics().heightPixels;
        final boolean deferUntilSurface = viewWidth <= 0 || viewHeight <= 0;
        // The service cache is captured at the physical display size. Resource metrics can
        // exclude navigation/system-bar insets (for example 1920x1128 on a 1920x1200 tablet).
        // Mapping to those usable-area metrics here and then mapping again to the real GLES
        // surface zooms/crops the bitmap twice. Preserve the source until the surface exists.
        final int targetWidth = Math.max(1,
                deferUntilSurface ? source.getWidth() : viewWidth);
        final int targetHeight = Math.max(1,
                deferUntilSurface ? source.getHeight() : viewHeight);
        backgroundDebugSourceWidth = source.getWidth();
        backgroundDebugSourceHeight = source.getHeight();
        backgroundDebugInitialTargetWidth = targetWidth;
        backgroundDebugInitialTargetHeight = targetHeight;
        backgroundDebugSurfaceWidth = 0;
        backgroundDebugSurfaceHeight = 0;
        backgroundDebugActiveWidth = 0;
        backgroundDebugActiveHeight = 0;
        backgroundDebugMapPasses = 0;
        backgroundDebugDeferredUntilSurface = deferUntilSurface;
        backgroundDebugStatus = deferUntilSurface ? "awaiting_surface" : "initial_mapping";
        Log.i(TAG, "background plan mode=" + backgroundDebugMode()
                + " sourceKind=" + safeBackgroundSourceKind(sourceName)
                + " source=" + dimensions(source.getWidth(), source.getHeight())
                + " view=" + dimensions(viewWidth, viewHeight)
                + " resources=" + dimensions(resourceWidth, resourceHeight)
                + " initialTarget=" + dimensions(targetWidth, targetHeight)
                + " deferred=" + deferUntilSurface);
        final Bitmap candidate = createMappedBackground(
                source, targetWidth, targetHeight, "initial");
        if (candidate == null) {
            backgroundDebugStatus = "initial_mapping_failed";
            Log.e(TAG, "background normalization failed mode=" + backgroundDebugMode()
                    + " sourceKind=" + safeBackgroundSourceKind(sourceName));
            return;
        }
        backgroundDebugActiveWidth = candidate.getWidth();
        backgroundDebugActiveHeight = candidate.getHeight();
        backgroundDebugStatus = deferUntilSurface
                ? "preserved_until_surface" : "initial_mapping_ready";

        final long serial;
        synchronized (bitmapLock) {
            if (destroyed) {
                candidate.recycle();
                return;
            }
            ownedBitmaps.add(candidate);
            serial = ++backgroundSerial;
        }
        invalidateResourceReadiness("background pending");

        try {
            queueEvent(new Runnable() {
                @Override
                public void run() {
                    rippleRenderer.installBackground(candidate, serial, sourceName);
                }
            });
            requestRender();
        } catch (RuntimeException exception) {
            recycleOwnedBitmap(candidate);
            Log.e(TAG, "Could not queue background upload", exception);
        }
    }

    @Override
    public void clearBackgroundSourceBitmap() {
        final long serial;
        synchronized (bitmapLock) {
            serial = ++backgroundSerial;
        }
        externalBackground = false;
        backgroundDebugStatus = "cleared";
        invalidateResourceReadiness("background cleared");
        if (!canAcceptCommands()) {
            if (paused && !destroyed) {
                rippleRenderer.clearBackgroundWhilePaused(serial);
            }
            return;
        }
        queueEvent(new Runnable() {
            @Override
            public void run() {
                rippleRenderer.clearBackground(serial);
            }
        });
        requestRender();
    }

    @Override
    public void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        gestureDownTimeMs = 0L;
        cancelPendingAffordance();

        pauseRendererBounded(true);
        recycleAllOwnedBitmaps();
        releaseTouchSounds();
        externalBackground = false;
        NATIVE_OWNER.compareAndSet(this, null);
    }

    @Override
    public void onPause() {
        pauseRendererBounded(false);
    }

    @Override
    public void onResume() {
        if (destroyed || !ownsNativeSlot || !paused) {
            return;
        }
        super.onResume();
        paused = false;
        advanceReadiness(UnlockEffectReadiness.STATE_ATTACHED, "resumed");
        requestRender();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        advanceReadiness(UnlockEffectReadiness.STATE_ATTACHED, "attached");
        if (paused && !destroyed) {
            onResume();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        pauseRendererBounded(false);
        super.onDetachedFromWindow();
    }

    private boolean canAcceptCommands() {
        return !destroyed && !paused && ownsNativeSlot;
    }

    private void advanceReadiness(int state, String detail) {
        UnlockEffectReadiness.ReadinessListener listener;
        synchronized (readinessLock) {
            if (readinessState == UnlockEffectReadiness.STATE_FAILED
                    || state <= readinessState) {
                return;
            }
            readinessState = state;
            readinessDetail = detail;
            listener = readinessListener;
        }
        notifyReadinessListener(listener);
    }

    private void setReadinessState(int state, String detail) {
        UnlockEffectReadiness.ReadinessListener listener;
        synchronized (readinessLock) {
            if (readinessState == state && readinessDetail.equals(detail)) {
                return;
            }
            readinessState = state;
            readinessDetail = detail;
            listener = readinessListener;
        }
        notifyReadinessListener(listener);
    }

    private void invalidateResourceReadiness(String detail) {
        UnlockEffectReadiness.ReadinessListener listener = null;
        synchronized (readinessLock) {
            if (readinessState >= UnlockEffectReadiness.STATE_RESOURCES_READY) {
                readinessState = UnlockEffectReadiness.STATE_SURFACE_READY;
                readinessDetail = detail;
                listener = readinessListener;
            }
        }
        notifyReadinessListener(listener);
    }

    private void failReadiness(String detail) {
        setReadinessState(UnlockEffectReadiness.STATE_FAILED, detail);
    }

    private void markReadinessDetached(String detail) {
        setReadinessState(UnlockEffectReadiness.STATE_DETACHED, detail);
    }

    private void notifyReadinessListener(
            UnlockEffectReadiness.ReadinessListener listener) {
        if (listener == null) {
            return;
        }
        try {
            listener.onReadinessChanged();
        } catch (RuntimeException error) {
            Log.w(TAG, "Readiness listener failed", error);
        }
    }

    private void queueTouch(
            final int action,
            float screenX,
            float screenY,
            final long downTimeMs,
            final long eventTimeMs) {
        final float[] local = toLocalCoordinates(screenX, screenY);
        queueEvent(new Runnable() {
            @Override
            public void run() {
                rippleRenderer.handleTouch(
                        action, local[0], local[1], downTimeMs, eventTimeMs);
            }
        });
        requestRender();
    }

    private float[] toLocalCoordinates(float screenX, float screenY) {
        int[] location = new int[2];
        getLocationOnScreen(location);
        return new float[] {screenX - location[0], screenY - location[1]};
    }

    private void cancelPendingAffordance() {
        ++affordanceGeneration;
        Runnable pending = affordanceRunnable;
        affordanceRunnable = null;
        if (pending != null) {
            removeCallbacks(pending);
        }
    }

    private void initializeTouchSounds(Context context) {
        SoundPool pool = null;
        try {
            pool = new SoundPool.Builder()
                    .setMaxStreams(10)
                    .setAudioAttributes(EffectAudio.soundPoolAttributes(getContext()))
                    .build();
            pool.setOnLoadCompleteListener(new SoundPool.OnLoadCompleteListener() {
                @Override
                public void onLoadComplete(
                        SoundPool completedPool, int sampleId, int status) {
                    onTouchSoundLoadComplete(completedPool, sampleId, status);
                }
            });
            synchronized (touchSoundLock) {
                touchSoundPool = pool;
                loadedTouchSoundIds.clear();
                pendingTouchSoundIds.clear();
            }
            int downId = pool.load(context, R.raw.s3_ripple_down, 1);
            int upId = pool.load(context, R.raw.s3_ripple_up, 1);
            synchronized (touchSoundLock) {
                touchDownSoundId = downId;
                touchUpSoundId = upId;
            }
        } catch (RuntimeException exception) {
            if (pool != null) {
                pool.release();
            }
            synchronized (touchSoundLock) {
                touchSoundPool = null;
                touchDownSoundId = 0;
                touchUpSoundId = 0;
                loadedTouchSoundIds.clear();
                pendingTouchSoundIds.clear();
            }
            Log.w(TAG, "Could not initialize original Ripple touch sounds", exception);
        }
    }

    private void onTouchSoundLoadComplete(
            SoundPool completedPool, int sampleId, int status) {
        synchronized (touchSoundLock) {
            if (completedPool != touchSoundPool) {
                return;
            }
            if (status != 0) {
                pendingTouchSoundIds.remove(sampleId);
                Log.w(TAG, "Ripple touch sound load failed id=" + sampleId
                        + " status=" + status);
                return;
            }
            loadedTouchSoundIds.add(sampleId);
            if (pendingTouchSoundIds.remove(sampleId)
                    && OverlayPrefs.unlockEffectSoundAllowedNow(getContext())
                    && systemLockSoundsEnabled()) {
                playLoadedTouchSoundLocked(completedPool, sampleId, "deferred");
            }
        }
    }

    private void playTouchSound(boolean down) {
        if (!OverlayPrefs.unlockEffectSoundAllowedNow(getContext())
                || !systemLockSoundsEnabled()) {
            return;
        }
        synchronized (touchSoundLock) {
            int soundId = down ? touchDownSoundId : touchUpSoundId;
            if (touchSoundPool == null || soundId == 0) {
                Log.w(TAG, "Ripple touch sound unavailable source="
                        + (down ? "down" : "up"));
                return;
            }
            if (!loadedTouchSoundIds.contains(soundId)) {
                pendingTouchSoundIds.add(soundId);
                Log.d(TAG, "Ripple touch sound queued until load source="
                        + (down ? "down" : "up"));
                return;
            }
            playLoadedTouchSoundLocked(
                    touchSoundPool, soundId, down ? "down" : "up");
        }
    }

    private void playLoadedTouchSoundLocked(
            SoundPool pool, int soundId, String source) {
        if (destroyed) {
            return;
        }
        int streamId = pool.play(soundId, 1.0f, 1.0f, 0, 0, 1.0f);
        if (streamId == 0) {
            Log.w(TAG, "Ripple touch sound play rejected source=" + source);
            return;
        }
        Log.d(TAG, "Ripple touch sound played source=" + source + " stream=" + streamId);
        if (!inkMode && soundId == touchUpSoundId && lastTouchStreamId != 0) {
            // Samsung fades the previous sound on a drag. Retain the actual ID because a
            // SoundPool stream ID is an opaque handle in the Android API.
            fadeTouchStream(pool, lastTouchStreamId);
        }
        lastTouchStreamId = streamId;
    }

    private void fadeTouchStream(final SoundPool pool, final int streamId) {
        final long startedAt = SystemClock.uptimeMillis();
        touchSoundHandler.post(new Runnable() {
            @Override
            public void run() {
                synchronized (touchSoundLock) {
                    if (pool != touchSoundPool || destroyed) {
                        return;
                    }
                    long elapsedMs = SystemClock.uptimeMillis() - startedAt;
                    int step = (int) Math.min(DRAG_SOUND_FADE_STEPS,
                            1 + elapsedMs / DRAG_SOUND_FADE_STEP_MS);
                    float volume = 1.0f - step / (float) DRAG_SOUND_FADE_STEPS;
                    pool.setVolume(streamId, volume, volume);
                    if (step < DRAG_SOUND_FADE_STEPS) {
                        touchSoundHandler.postAtTime(this,
                                startedAt + step * DRAG_SOUND_FADE_STEP_MS);
                    } else {
                        Log.d(TAG, "Ripple touch sound fade complete stream=" + streamId
                                + " afterMs=" + elapsedMs);
                    }
                }
            }
        });
    }

    private boolean systemLockSoundsEnabled() {
        try {
            return EffectAudio.platformSoundSwitchAllows(getContext());
        } catch (RuntimeException exception) {
            return true;
        }
    }

    private void releaseTouchSounds() {
        synchronized (touchSoundLock) {
            touchSoundHandler.removeCallbacksAndMessages(null);
            if (touchSoundPool != null) {
                touchSoundPool.setOnLoadCompleteListener(null);
                touchSoundPool.release();
                touchSoundPool = null;
            }
            touchDownSoundId = 0;
            touchUpSoundId = 0;
            lastTouchStreamId = 0;
            loadedTouchSoundIds.clear();
            pendingTouchSoundIds.clear();
        }
    }

    /** Converts Android's top-down screen Y to Samsung's down-positive ripple input axis. */
    static float mapScreenYToRippleAxis(float localY, int surfaceHeight, float yRatio) {
        if (surfaceHeight <= 0) {
            return 0.0f;
        }
        return (localY - surfaceHeight * 0.5f) * yRatio / surfaceHeight;
    }

    static int dragRippleThresholdPx(int shortSide, boolean inkMode) {
        int reference = inkMode ? INK_DRAG_RIPPLE_THRESHOLD_PX : STOCK_DRAG_RIPPLE_THRESHOLD_PX;
        int scaled = Math.round(reference * (shortSide / (float) STOCK_REFERENCE_SHORT_SIDE_PX));
        return Math.max(reference, scaled);
    }

    /** Fixed legacy solver clock; rendering may still follow the display refresh rate. */
    static final class SimulationClock {
        private static final long MAX_ACCUMULATOR_UNITS =
                NANOS_PER_SECOND * MAX_SIMULATION_STEPS_PER_FRAME;
        private static final long MAX_FRAME_DELTA_NS =
                (MAX_ACCUMULATOR_UNITS + SIMULATION_HZ - 1L) / SIMULATION_HZ;

        private long previousFrameNs = Long.MIN_VALUE;
        private long accumulatorUnits;

        int advance(long frameTimeNs) {
            if (previousFrameNs == Long.MIN_VALUE) {
                previousFrameNs = frameTimeNs;
                return 0;
            }
            long elapsedNs = frameTimeNs - previousFrameNs;
            previousFrameNs = frameTimeNs;
            if (elapsedNs <= 0L) {
                return 0;
            }

            long boundedElapsedNs = Math.min(elapsedNs, MAX_FRAME_DELTA_NS);
            long elapsedUnits = boundedElapsedNs * SIMULATION_HZ;
            accumulatorUnits = Math.min(
                    MAX_ACCUMULATOR_UNITS,
                    accumulatorUnits + elapsedUnits);
            int steps = (int) (accumulatorUnits / NANOS_PER_SECOND);
            accumulatorUnits -= (long) steps * NANOS_PER_SECOND;
            return steps;
        }

        void reset() {
            previousFrameNs = Long.MIN_VALUE;
            accumulatorUnits = 0L;
        }
    }

    /** The opt-in path advances Water Ripple from elapsed display time. */
    private boolean usesAdaptivePhysics() {
        return !inkMode && adaptiveRefresh;
    }

    /**
     * Display-refresh clock for the opt-in physics path.  It intentionally has
     * no accumulator: a stalled compositor frame is forgotten, so the next
     * fresh vsync cannot replay an unlock/ink backlog.
     */
    static final class AdaptiveFrameClock {
        private long previousFrameNs = Long.MIN_VALUE;

        /** Returns a usable elapsed duration, or zero for first/duplicate/stalled frames. */
        long advance(long frameTimeNs) {
            if (previousFrameNs == Long.MIN_VALUE) {
                previousFrameNs = frameTimeNs;
                return 0L;
            }
            long elapsedNs = frameTimeNs - previousFrameNs;
            previousFrameNs = frameTimeNs;
            if (elapsedNs <= 0L || elapsedNs > MAX_ADAPTIVE_FRAME_DELTA_NS) {
                return 0L;
            }
            return elapsedNs;
        }

        void reset() {
            previousFrameNs = Long.MIN_VALUE;
        }
    }

    private static float adaptivePhysicsTicks(long elapsedNs) {
        if (elapsedNs <= 0L) {
            return 0.0f;
        }
        double stockTicks = elapsedNs * (double) SIMULATION_HZ / NANOS_PER_SECOND;
        /* Nanoseconds cannot exactly express 1/60.  Snap only the sub-microsecond
         * rational rounding band so an intended 60 Hz frame remains the exact
         * recovered oracle; real frame jitter continues to use measured time. */
        if (Math.abs(stockTicks - 1.0d) <= 0.0001d) {
            return 1.0f;
        }
        return (float) Math.min((double) MAX_SIMULATION_STEPS_PER_FRAME, stockTicks);
    }

    private void pauseRendererBounded(final boolean finalDestroy) {
        if (paused) {
            if (finalDestroy) {
                rippleRenderer.releaseBitmapReferences();
            }
            return;
        }

        if (rippleRenderer.isGlThread()) {
            rippleRenderer.releaseCurrentContext(finalDestroy);
        } else {
            final CountDownLatch released = new CountDownLatch(1);
            try {
                queueEvent(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            rippleRenderer.releaseCurrentContext(finalDestroy);
                        } finally {
                            released.countDown();
                        }
                    }
                });
                requestRender();
                if (!released.await(GL_CLEANUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    Log.w(TAG, "Timed out waiting for bounded GL cleanup");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                Log.w(TAG, "Interrupted during bounded GL cleanup", exception);
            } catch (RuntimeException exception) {
                Log.w(TAG, "GL cleanup could not be queued", exception);
            }
        }

        super.onPause();
        paused = true;
        markReadinessDetached(finalDestroy ? "destroyed" : "context released");
        if (finalDestroy) {
            rippleRenderer.releaseBitmapReferences();
        }
    }

    String backgroundMappingDebugSnapshot() {
        return "s3_background_mode=" + backgroundDebugMode() + '\n'
                + "s3_background_source_dimensions="
                + dimensions(backgroundDebugSourceWidth, backgroundDebugSourceHeight) + '\n'
                + "s3_background_initial_target_dimensions="
                + dimensions(backgroundDebugInitialTargetWidth,
                        backgroundDebugInitialTargetHeight) + '\n'
                + "s3_background_surface_dimensions="
                + dimensions(backgroundDebugSurfaceWidth, backgroundDebugSurfaceHeight) + '\n'
                + "s3_background_active_dimensions="
                + dimensions(backgroundDebugActiveWidth, backgroundDebugActiveHeight) + '\n'
                + "s3_background_map_passes=" + backgroundDebugMapPasses + '\n'
                + "s3_background_deferred_until_surface="
                + backgroundDebugDeferredUntilSurface + '\n'
                + "s3_background_mapping_status=" + backgroundDebugStatus + '\n';
    }

    private String backgroundDebugMode() {
        return inkMode ? "ink" : "ripple";
    }

    private static String safeBackgroundSourceKind(String sourceName) {
        if (BackgroundSourceRenderer.SHARED_CACHE_SOURCE.equals(sourceName)) {
            return "shared_cache";
        }
        return sourceName == null || sourceName.length() == 0
                ? "unspecified" : "external";
    }

    private static String dimensions(int width, int height) {
        return Math.max(0, width) + "x" + Math.max(0, height);
    }

    private Bitmap createMappedBackground(
            Bitmap source, int width, int height, String stage) {
        if (source.getWidth() == width && source.getHeight() == height) {
            Bitmap normalized;
            try {
                normalized = source.copy(Bitmap.Config.ARGB_8888, false);
            } catch (RuntimeException exception) {
                Log.e(TAG, "ARGB_8888 background copy failed", exception);
                return null;
            }
            if (normalized == null) {
                return null;
            }
            Log.i(TAG, "background mapping stage=" + stage
                    + " mode=" + backgroundDebugMode()
                    + " transform=none dimensions=" + dimensions(width, height));
            return normalized;
        }

        /*
         * A mismatched source is synchronously rasterized into the owned target.
         * Drawing straight from the service-owned ARGB cache avoids holding an
         * otherwise redundant full-size normalized copy during rotation/tablet
         * remapping; the resulting target pixels and ownership remain unchanged.
         */
        float sourceRatio = source.getWidth() / (float) source.getHeight();
        float targetRatio = width / (float) height;
        Rect sourceRect;
        if (sourceRatio > targetRatio) {
            int cropWidth = Math.max(1, Math.round(source.getHeight() * targetRatio));
            int left = Math.max(0, (source.getWidth() - cropWidth) / 2);
            sourceRect = new Rect(left, 0,
                    Math.min(source.getWidth(), left + cropWidth),
                    source.getHeight());
        } else {
            int cropHeight = Math.max(1, Math.round(source.getWidth() / targetRatio));
            int top = Math.max(0, (source.getHeight() - cropHeight) / 2);
            sourceRect = new Rect(0, top, source.getWidth(),
                    Math.min(source.getHeight(), top + cropHeight));
        }

        backgroundDebugMapPasses++;
        Log.i(TAG, "background mapping stage=" + stage
                + " mode=" + backgroundDebugMode()
                + " transform=center_crop source="
                + dimensions(source.getWidth(), source.getHeight())
                + " target=" + dimensions(width, height)
                + " crop=" + dimensions(sourceRect.width(), sourceRect.height())
                + " offset=" + sourceRect.left + "," + sourceRect.top
                + " sourceRatio=" + sourceRatio + " targetRatio=" + targetRatio
                + " pass=" + backgroundDebugMapPasses);

        Bitmap mapped = null;
        try {
            mapped = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            new Canvas(mapped).drawBitmap(
                    source, sourceRect, new Rect(0, 0, width, height), paint);
            return mapped;
        } catch (RuntimeException exception) {
            if (mapped != null && !mapped.isRecycled()) {
                mapped.recycle();
            }
            Log.e(TAG, "Background crop failed", exception);
            return null;
        }
    }

    private void ownBitmap(Bitmap bitmap) {
        if (bitmap == null) {
            return;
        }
        synchronized (bitmapLock) {
            ownedBitmaps.add(bitmap);
        }
    }

    private void recycleOwnedBitmap(Bitmap bitmap) {
        if (bitmap == null) {
            return;
        }
        synchronized (bitmapLock) {
            ownedBitmaps.remove(bitmap);
        }
        if (!bitmap.isRecycled()) {
            bitmap.recycle();
        }
    }

    private void recycleAllOwnedBitmaps() {
        Bitmap[] bitmaps;
        synchronized (bitmapLock) {
            bitmaps = ownedBitmaps.toArray(new Bitmap[ownedBitmaps.size()]);
            ownedBitmaps.clear();
        }
        for (Bitmap bitmap : bitmaps) {
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }
    }

    private final class RippleRenderer implements GLSurfaceView.Renderer {
        private static final int DETAIL_WIDTH = 104;
        private static final int DETAIL_HEIGHT = 104;
        private static final int SURFACE_WIDTH = DETAIL_WIDTH - 4;
        private static final int SURFACE_HEIGHT = DETAIL_HEIGHT - 4;
        private static final int MESH_WIDTH = 50;
        private static final int MESH_HEIGHT = 50;
        private static final int S3_PORTRAIT_X_BEGIN = 3;
        private static final int S3_PORTRAIT_Y_BEGIN = 21;
        private static final int S3_PORTRAIT_X_END = 101;
        private static final int S3_PORTRAIT_Y_END = 83;
        private static final int S3_LANDSCAPE_X_BEGIN = 21;
        private static final int S3_LANDSCAPE_Y_BEGIN = 3;
        private static final int S3_LANDSCAPE_X_END = 83;
        private static final int S3_LANDSCAPE_Y_END = 101;

        private static final float REDUCTION_RATE = 0.94f;
        private static final float WAVE_COEFFICIENT = 0.5f;
        private static final float PORTRAIT_INTENSITY = 0.5f;
        private static final float LANDSCAPE_INTENSITY = 0.35f;
        private static final float REFRACTIVE_INDEX = 0.93f;
        private static final float REFLECTION_RATIO = 0.13f;
        private static final float ALPHA_RATIO_1 = 1.0f;
        private static final float ALPHA_RATIO_2 = 1.0f;
        private static final float FRESNEL_RATIO = 0.1f;
        private static final float SPECULAR_RATIO = 0.5f;
        private static final float EXPONENT_RATIO = 20.0f;
        private static final int INDIGO_PERSISTENCE_FRAMES = 180;

        private final float[] vertices = new float[SURFACE_WIDTH * SURFACE_HEIGHT * 3];
        private final short[] indices = new short[
                (SURFACE_WIDTH - 1) * (SURFACE_HEIGHT - 1) * 6];
        private final float[] heights = new float[DETAIL_WIDTH * DETAIL_HEIGHT];
        private final float[] velocity = new float[DETAIL_WIDTH * DETAIL_HEIGHT];
        private final float[] gpuHeights = new float[SURFACE_WIDTH * SURFACE_HEIGHT * 3];
        private final float[] viewMatrix = new float[16];
        private final float[] projectionMatrix = new float[16];
        private final float[] worldMatrix = new float[16];
        private final float[] worldViewMatrix = new float[16];
        private final float[] mvpMatrix = new float[16];
        private final SimulationClock simulationClock = new SimulationClock();
        private final AdaptiveFrameClock adaptiveFrameClock = new AdaptiveFrameClock();

        private Thread glThread;
        private Bitmap activeBackground;
        private Bitmap waterBitmap;
        private boolean nativeBridgeAvailable;
        private boolean meshInitialized;
        private boolean surfaceReady;
        private boolean gpuReady;
        private boolean nativeGpuInitialized;
        private boolean backgroundTextureLoaded;
        private boolean waterTextureLoaded;
        private boolean glTouched;
        private boolean renderErrorLogged;
        private volatile boolean initializationFailed;
        private volatile boolean simulationIdle = true;
        private volatile int contextGeneration;
        private int initializedGeneration;
        private int surfaceWidth;
        private int surfaceHeight;
        private int initializedWidth;
        private int initializedHeight;
        private int drawCount;
        private float previousTouchX;
        private float previousTouchY;
        private int rippleDistance;
        private long activeDownTimeMs;
        private long lastTouchEventTimeMs;
        private int inkFramesRemaining;
        private int inkDragMode;

        @Override
        public void onSurfaceCreated(GL10 gl, EGLConfig config) {
            glThread = Thread.currentThread();
            ++contextGeneration;
            initializedGeneration = 0;
            initializedWidth = 0;
            initializedHeight = 0;
            surfaceReady = true;
            gpuReady = false;
            nativeGpuInitialized = false;
            backgroundTextureLoaded = false;
            waterTextureLoaded = false;
            renderErrorLogged = false;
            initializationFailed = false;
            drawCount = 0;
            simulationClock.reset();

            clearTransparent();
            setReadinessState(UnlockEffectReadiness.STATE_SURFACE_READY,
                    "surface generation=" + contextGeneration);
            nativeBridgeAvailable = ownsNativeSlot && S3RippleLifecycleNative.isAvailable();
            if (!nativeBridgeAvailable) {
                initializationFailed = true;
                failReadiness("native bridge unavailable");
                Log.w(TAG, "Full Water Ripple GLES bridge is not packaged in this build");
                return;
            }

            try {
                // Context loss invalidates old names. Never glDelete them in the new context.
                S3RippleLifecycleNative.nativeAbandonGpu();
                nativeGpuInitialized = false;
                JniWaterRippleRender.initWaters(
                        vertices,
                        indices,
                        SURFACE_WIDTH * SURFACE_HEIGHT,
                        MESH_HEIGHT,
                        MESH_WIDTH,
                        SURFACE_HEIGHT,
                        SURFACE_WIDTH);
                meshInitialized = true;
                ensureWaterBitmap();
                Log.i(TAG, "GLES context generation=" + contextGeneration);
            } catch (Throwable throwable) {
                nativeBridgeAvailable = false;
                meshInitialized = false;
                initializationFailed = true;
                failReadiness("context setup failed: " + throwable.getClass().getSimpleName());
                Log.e(TAG, "Water Ripple context setup failed", throwable);
            }
        }

        @Override
        public void onSurfaceChanged(GL10 gl, int width, int height) {
            surfaceWidth = width;
            surfaceHeight = height;
            backgroundDebugSurfaceWidth = Math.max(0, width);
            backgroundDebugSurfaceHeight = Math.max(0, height);
            Log.i(TAG, "background surface mode=" + backgroundDebugMode()
                    + " generation=" + contextGeneration
                    + " surface=" + dimensions(width, height)
                    + " active=" + dimensions(
                            activeBackground == null ? 0 : activeBackground.getWidth(),
                            activeBackground == null ? 0 : activeBackground.getHeight())
                    + " gpuReady=" + gpuReady);
            buildMvp(width, height);
            if (!surfaceReady || !nativeBridgeAvailable || !meshInitialized
                    || width <= 0 || height <= 0) {
                return;
            }

            if (initializedGeneration == contextGeneration
                    && initializedWidth == width && initializedHeight == height
                    && gpuReady) {
                publishResourcesReadyIfComplete();
                return;
            }
            setReadinessState(UnlockEffectReadiness.STATE_SURFACE_READY,
                    "surface resize " + width + "x" + height);

            try {
                // A same-context resize gets a full, bounded rebuild. A new context was already
                // abandoned in onSurfaceCreated and therefore must not delete stale names.
                if (initializedGeneration == contextGeneration && nativeGpuInitialized) {
                    S3RippleLifecycleNative.nativeDestroyGpu();
                    nativeGpuInitialized = false;
                }
                gpuReady = false;
                backgroundTextureLoaded = false;
                waterTextureLoaded = false;
                if (!S3RippleLifecycleNative.nativeInitGpu(vertices, indices)) {
                    initializationFailed = true;
                    failReadiness("GLES initialization failed");
                    logNativeError("GLES init failed");
                    return;
                }
                nativeGpuInitialized = true;
                if (inkMode && !S3RippleLifecycleNative.nativeInitInk(width, height)) {
                    initializationFailed = true;
                    failReadiness("Indigo density initialization failed");
                    logNativeError("Indigo density init failed");
                    return;
                }
                if (inkMode && workshop.enabled) {
                    S3RippleLifecycleNative.nativeConfigureInk(workshop.get("ink_radius"),
                            workshop.get("ink_impulse"), workshop.get("ink_velocity"),
                            workshop.get("ink_advection"), workshop.get("ink_decay"),
                            workshop.get("velocity_decay"), workshop.intValue("jacobi_iterations"));
                }
                gpuReady = true;
                initializationFailed = false;
                initializedGeneration = contextGeneration;
                initializedWidth = width;
                initializedHeight = height;
                remapActiveBackgroundForSurface(width, height);
                waterTextureLoaded = uploadWaterTexture();
                backgroundTextureLoaded = uploadActiveBackground();
                externalBackground = backgroundTextureLoaded;
                backgroundDebugStatus = backgroundTextureLoaded
                        ? "uploaded_after_surface" : "surface_upload_pending";
                if (!waterTextureLoaded) {
                    initializationFailed = true;
                    failReadiness("reflection texture upload failed");
                    return;
                }
                if (activeBackground != null && !backgroundTextureLoaded) {
                    initializationFailed = true;
                    failReadiness("background texture upload failed");
                    return;
                }
                publishResourcesReadyIfComplete();
                drawCount = 0;
                simulationClock.reset();
                adaptiveFrameClock.reset();
                Log.i(TAG, "surface initialized generation=" + contextGeneration
                        + " size=" + width + "x" + height
                        + " dragThreshold=" + dragRippleThresholdPx());
            } catch (Throwable throwable) {
                gpuReady = false;
                initializationFailed = true;
                failReadiness("surface init failed: "
                        + throwable.getClass().getSimpleName());
                Log.e(TAG, "Water Ripple surface init failed", throwable);
            }
        }

        @Override
        public void onDrawFrame(GL10 gl) {
            clearTransparent();
            if (!surfaceReady || !gpuReady || !meshInitialized
                    || !backgroundTextureLoaded || !waterTextureLoaded
                    || destroyed) {
                return;
            }

            try {
                float bitmapRatio = Math.max(surfaceWidth, surfaceHeight)
                        / (float) Math.max(1, Math.min(surfaceWidth, surfaceHeight));
                boolean landscape = surfaceWidth > surfaceHeight;
                int renderMeshWidth = landscape
                        ? MESH_WIDTH : Math.max(1, (int) (MESH_WIDTH / bitmapRatio));
                int renderMeshHeight = landscape
                        ? Math.max(1, (int) (MESH_HEIGHT * bitmapRatio)) : MESH_HEIGHT;

                boolean rendered = S3RippleLifecycleNative.nativeRender(
                        inkMode,
                        gpuHeights,
                        mvpMatrix,
                        surfaceWidth,
                        surfaceHeight,
                        renderMeshWidth,
                        renderMeshHeight,
                        DETAIL_WIDTH / 2,
                        DETAIL_HEIGHT / 2,
                        workshop.get("refraction"),
                        workshop.get("reflection"),
                        ALPHA_RATIO_1,
                        ALPHA_RATIO_2,
                        workshop.get("fresnel"),
                        workshop.get("specular"),
                        workshop.get("exponent"));
                if (!rendered) {
                    if (!renderErrorLogged) {
                        logNativeError("normal render failed");
                        renderErrorLogged = true;
                    }
                    gpuReady = false;
                    initializationFailed = true;
                    failReadiness("transparent draw failed");
                    return;
                }
                advanceReadiness(UnlockEffectReadiness.STATE_FIRST_FRAME_READY,
                        "first transparent frame");

                final boolean wasSimulating = !simulationIdle;
                if (usesAdaptivePhysics()) {
                    long elapsedNs = adaptiveFrameClock.advance(System.nanoTime());
                    if (drawCount > 0 && !simulationIdle && elapsedNs > 0L) {
                        stepAdaptiveSimulation(elapsedNs);
                        if (simulationIdle) {
                            adaptiveFrameClock.reset();
                        }
                    }
                } else {
                    // Preserve the original recovered 60 Hz solver cadence verbatim.
                    int simulationSteps = simulationClock.advance(System.nanoTime());
                    if (drawCount > 0 && !simulationIdle) {
                        for (int step = 0; step < simulationSteps; ++step) {
                            stepSimulation();
                            if (simulationIdle) {
                                simulationClock.reset();
                                break;
                            }
                        }
                    }
                }
                if (drawCount < 2) {
                    ++drawCount;
                }
                // Drawing precedes the solver step. Request a final frame even when
                // the step just settled, so the surface presents the settled result.
                if (wasSimulating) {
                    requestRender();
                }
            } catch (Throwable throwable) {
                gpuReady = false;
                initializationFailed = true;
                failReadiness("frame failed: " + throwable.getClass().getSimpleName());
                Log.e(TAG, "Water Ripple frame failed", throwable);
            }
        }

        void installBackground(Bitmap candidate, long serial, String sourceName) {
            if (destroyed || serial != currentBackgroundSerial()) {
                Log.i(TAG, "background install discarded mode=" + backgroundDebugMode()
                        + " reason=" + (destroyed ? "destroyed" : "stale_serial")
                        + " serial=" + serial + " current=" + currentBackgroundSerial());
                recycleOwnedBitmap(candidate);
                return;
            }

            Bitmap previous = activeBackground;
            if (!gpuReady) {
                activeBackground = candidate;
                backgroundTextureLoaded = false;
                externalBackground = false;
                backgroundDebugActiveWidth = candidate.getWidth();
                backgroundDebugActiveHeight = candidate.getHeight();
                backgroundDebugStatus = "queued_until_surface";
                Log.i(TAG, "background install queued mode=" + backgroundDebugMode()
                        + " sourceKind=" + safeBackgroundSourceKind(sourceName)
                        + " serial=" + serial + " candidate="
                        + dimensions(candidate.getWidth(), candidate.getHeight()));
                if (previous != null && previous != candidate) {
                    recycleOwnedBitmap(previous);
                }
                return;
            }

            boolean uploaded = false;
            try {
                uploaded = S3RippleLifecycleNative.nativeUploadBitmap(
                        S3RippleLifecycleNative.TEXTURE_BACKGROUND, candidate);
            } catch (Throwable throwable) {
                Log.e(TAG, "background upload threw", throwable);
            }

            if (uploaded) {
                activeBackground = candidate;
                backgroundTextureLoaded = true;
                externalBackground = true;
                backgroundDebugActiveWidth = candidate.getWidth();
                backgroundDebugActiveHeight = candidate.getHeight();
                backgroundDebugStatus = "uploaded_direct";
                publishResourcesReadyIfComplete();
                if (previous != null && previous != candidate) {
                    recycleOwnedBitmap(previous);
                }
                Log.i(TAG, "background uploaded mode=" + backgroundDebugMode()
                        + " sourceKind=" + safeBackgroundSourceKind(sourceName)
                        + " serial=" + serial + " size="
                        + dimensions(candidate.getWidth(), candidate.getHeight())
                        + " surface=" + dimensions(surfaceWidth, surfaceHeight)
                        + " mapPasses=" + backgroundDebugMapPasses);
            } else {
                recycleOwnedBitmap(candidate);
                backgroundTextureLoaded = previous != null
                        && S3RippleLifecycleNative.nativeUploadBitmap(
                        S3RippleLifecycleNative.TEXTURE_BACKGROUND, previous);
                externalBackground = backgroundTextureLoaded;
                backgroundDebugStatus = "upload_failed";
                failReadiness("background upload failed");
                logNativeError("background upload failed");
            }
        }

        void clearBackground(long serial) {
            if (serial != currentBackgroundSerial()) {
                return;
            }
            if (gpuReady && backgroundTextureLoaded) {
                S3RippleLifecycleNative.nativeFreeTexture(
                        S3RippleLifecycleNative.TEXTURE_BACKGROUND);
            }
            backgroundTextureLoaded = false;
            externalBackground = false;
            Bitmap previous = activeBackground;
            activeBackground = null;
            recycleOwnedBitmap(previous);
        }

        void clearBackgroundWhilePaused(long serial) {
            if (serial != currentBackgroundSerial()) {
                return;
            }
            backgroundTextureLoaded = false;
            externalBackground = false;
            Bitmap previous = activeBackground;
            activeBackground = null;
            recycleOwnedBitmap(previous);
        }

        void handleTouch(
                int action,
                float localX,
                float localY,
                long downTimeMs,
                long eventTimeMs) {
            if (!meshInitialized || destroyed || eventTimeMs < lastTouchEventTimeMs) {
                return;
            }
            lastTouchEventTimeMs = eventTimeMs;
            if (simulationIdle) {
                if (usesAdaptivePhysics()) {
                    adaptiveFrameClock.reset();
                } else {
                    simulationClock.reset();
                }
            }
            simulationIdle = false;

            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    glTouched = true;
                    activeDownTimeMs = downTimeMs;
                    previousTouchX = localX;
                    previousTouchY = localY;
                    rippleDistance = 0;
                    inkDragMode = 0;
                    injectInk(localX, localY, localX, localY, 0);
                    inject(localX, localY, 4.0f * currentIntensity());
                    playTouchSound(true);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (!glTouched) {
                        break;
                    }
                    float oldTouchX = previousTouchX;
                    float oldTouchY = previousTouchY;
                    float dx = localX - oldTouchX;
                    float dy = localY - oldTouchY;
                    rippleDistance += (int) Math.sqrt(dx * dx + dy * dy);
                    previousTouchX = localX;
                    previousTouchY = localY;
                    inkDragMode = 2;
                    injectInk(localX, localY, oldTouchX, oldTouchY, 2);
                    if (rippleDistance > dragRippleThresholdPx()) {
                        rippleDistance = 0;
                        float trailStrength = 3.0f * currentIntensity();
                        inject(localX, localY, trailStrength);
                        playTouchSound(false);
                    }
                    break;
                case MotionEvent.ACTION_UP:
                    if (glTouched) {
                        injectInk(localX, localY, previousTouchX, previousTouchY, 1);
                    }
                    if (glTouched && eventTimeMs - activeDownTimeMs > LONG_PRESS_RIPPLE_MS) {
                        inject(localX, localY, 4.0f * currentIntensity());
                        playTouchSound(true);
                    }
                    glTouched = false;
                    inkDragMode = 0;
                    activeDownTimeMs = 0L;
                    rippleDistance = 0;
                    break;
                case MotionEvent.ACTION_CANCEL:
                    if (glTouched) {
                        injectInk(localX, localY, previousTouchX, previousTouchY, 3);
                    }
                    glTouched = false;
                    inkDragMode = 0;
                    activeDownTimeMs = 0L;
                    rippleDistance = 0;
                    break;
                default:
                    break;
            }
        }

        void realignTouch(float localX, float localY, long eventTimeMs) {
            if (!meshInitialized || destroyed || eventTimeMs < lastTouchEventTimeMs) {
                return;
            }
            lastTouchEventTimeMs = eventTimeMs;
            if (glTouched) {
                previousTouchX = localX;
                previousTouchY = localY;
                rippleDistance = 0;
            }
        }

        void injectAffordance(
                float localX, float localY, long eventTimeMs, int generation) {
            if (!meshInitialized || destroyed || generation != affordanceGeneration
                    || eventTimeMs < lastTouchEventTimeMs) {
                return;
            }
            lastTouchEventTimeMs = eventTimeMs;
            if (simulationIdle) {
                if (usesAdaptivePhysics()) {
                    adaptiveFrameClock.reset();
                } else {
                    simulationClock.reset();
                }
            }
            simulationIdle = false;
            injectInk(localX, localY, localX, localY, 0);
            /* An affordance is a bounded synthetic tap, not a held finger.
             * Close it explicitly so Indigo's long-press continuation cannot
             * keep feeding density after the hint animation has finished. */
            injectInk(localX, localY, localX, localY, 1);
            inject(localX, localY, 4.0f * currentIntensity());
        }

        void resetSimulation() {
            Arrays.fill(heights, 0.0f);
            Arrays.fill(velocity, 0.0f);
            Arrays.fill(gpuHeights, 0.0f);
            glTouched = false;
            rippleDistance = 0;
            activeDownTimeMs = 0L;
            inkFramesRemaining = 0;
            inkDragMode = 0;
            if (inkMode && gpuReady) {
                S3RippleLifecycleNative.nativeResetInk();
            }
            drawCount = 0;
            simulationIdle = true;
            simulationClock.reset();
            adaptiveFrameClock.reset();
        }

        boolean isGlThread() {
            return Thread.currentThread() == glThread;
        }

        boolean hasInitializationFailed() {
            return initializationFailed;
        }

        void releaseCurrentContext(boolean finalDestroy) {
            if (nativeBridgeAvailable && nativeGpuInitialized) {
                try {
                    S3RippleLifecycleNative.nativeDestroyGpu();
                } catch (Throwable throwable) {
                    Log.w(TAG, "native GLES destroy failed", throwable);
                }
            }
            nativeGpuInitialized = false;
            gpuReady = false;
            surfaceReady = false;
            backgroundTextureLoaded = false;
            waterTextureLoaded = false;
            initializedGeneration = 0;
            initializedWidth = 0;
            initializedHeight = 0;
            glTouched = false;
            inkFramesRemaining = 0;
            inkDragMode = 0;
            simulationIdle = true;
            simulationClock.reset();
            markReadinessDetached(finalDestroy ? "destroyed" : "context released");
            if (finalDestroy) {
                releaseBitmapReferences();
            }
        }

        void releaseBitmapReferences() {
            Bitmap background = activeBackground;
            Bitmap water = waterBitmap;
            activeBackground = null;
            waterBitmap = null;
            recycleOwnedBitmap(background);
            recycleOwnedBitmap(water);
        }

        private void publishResourcesReadyIfComplete() {
            if (surfaceReady && gpuReady && meshInitialized
                    && backgroundTextureLoaded && waterTextureLoaded) {
                advanceReadiness(UnlockEffectReadiness.STATE_RESOURCES_READY,
                        "GPU and textures ready " + surfaceWidth + "x" + surfaceHeight);
            }
        }

        private void stepSimulation() {
            boolean landscape = surfaceWidth > surfaceHeight;
            int xBegin = landscape ? S3_LANDSCAPE_X_BEGIN : S3_PORTRAIT_X_BEGIN;
            int yBegin = landscape ? S3_LANDSCAPE_Y_BEGIN : S3_PORTRAIT_Y_BEGIN;
            int xEnd = landscape ? S3_LANDSCAPE_X_END : S3_PORTRAIT_X_END;
            int yEnd = landscape ? S3_LANDSCAPE_Y_END : S3_PORTRAIT_Y_END;
            int empty = JniWaterRippleRender.move(
                    velocity,
                    heights,
                    xBegin,
                    yBegin,
                    xEnd,
                    yEnd,
                    DETAIL_WIDTH,
                    DETAIL_HEIGHT,
                    true,
                    workshop.get("wave_damping"),
                    workshop.get("wave_coefficient"));
            fillGpuHeights();
            if (inkMode && inkFramesRemaining > 0) {
                if (!S3RippleLifecycleNative.nativeAdvanceInk(
                        previousTouchX, previousTouchY, inkDragMode)) {
                    logNativeError("Indigo density advance failed");
                    inkFramesRemaining = 0;
                } else {
                    --inkFramesRemaining;
                }
            }
            simulationIdle = empty != 0 && !glTouched
                    && (!inkMode || inkFramesRemaining <= 0);
        }

        /** Advances the Water Ripple opt-in path once per presented display frame. */
        private void stepAdaptiveSimulation(long elapsedNs) {
            final float stockTicks = adaptivePhysicsTicks(elapsedNs);
            if (stockTicks <= 0.0f) {
                return;
            }
            boolean landscape = surfaceWidth > surfaceHeight;
            int xBegin = landscape ? S3_LANDSCAPE_X_BEGIN : S3_PORTRAIT_X_BEGIN;
            int yBegin = landscape ? S3_LANDSCAPE_Y_BEGIN : S3_PORTRAIT_Y_BEGIN;
            int xEnd = landscape ? S3_LANDSCAPE_X_END : S3_PORTRAIT_X_END;
            int yEnd = landscape ? S3_LANDSCAPE_Y_END : S3_PORTRAIT_Y_END;
            int empty = JniWaterRippleRender.moveAdaptive(
                    velocity,
                    heights,
                    xBegin,
                    yBegin,
                    xEnd,
                    yEnd,
                    DETAIL_WIDTH,
                    DETAIL_HEIGHT,
                    true,
                    workshop.get("wave_damping"),
                    workshop.get("wave_coefficient"),
                    stockTicks);
            fillGpuHeights();
            simulationIdle = empty != 0 && !glTouched;
        }

        private void fillGpuHeights() {
            // Exact original transposed packing and three-neighbor height tuple.
            for (int i = 0; i < SURFACE_HEIGHT; ++i) {
                for (int j = 0; j < SURFACE_WIDTH; ++j) {
                    int target = (SURFACE_HEIGHT * j + i) * 3;
                    gpuHeights[target] = heights[(j + 2) * DETAIL_WIDTH + i + 2];
                    gpuHeights[target + 1] = heights[(j + 2) * DETAIL_WIDTH + i + 1];
                    gpuHeights[target + 2] = heights[(j + 1) * DETAIL_WIDTH + i + 2];
                }
            }
        }

        private void inject(float localX, float localY, float strength) {
            if (surfaceWidth <= 0 || surfaceHeight <= 0) {
                return;
            }
            boolean landscape = surfaceWidth > surfaceHeight;
            float xRatio = landscape ? 45.0f : 30.0f;
            float yRatio = landscape ? 25.0f : 46.0f;
            float glX = (localX - surfaceWidth * 0.5f) * xRatio / surfaceWidth;
            float glY = mapScreenYToRippleAxis(localY, surfaceHeight, yRatio);

            // Samsung calls ripple(glY, glX, ...); the native mesh-to-detail mapper uses this
            // swapped basis and the render path transposes the height field back.
            JniWaterRippleRender.ripple(
                    velocity,
                    MESH_WIDTH,
                    MESH_HEIGHT,
                    DETAIL_WIDTH,
                    DETAIL_HEIGHT,
                    glY,
                    glX,
                    strength);
        }

        private void injectInk(
                float currentX,
                float currentY,
                float previousX,
                float previousY,
                int mode) {
            if (!inkMode || !gpuReady) {
                return;
            }
            if (!S3RippleLifecycleNative.nativeInjectInk(
                    currentX, currentY, previousX, previousY, mode)) {
                logNativeError("Indigo injection failed");
                return;
            }
            inkFramesRemaining = INDIGO_PERSISTENCE_FRAMES;
        }

        private float currentIntensity() {
            return (surfaceWidth > surfaceHeight ? LANDSCAPE_INTENSITY : PORTRAIT_INTENSITY)
                    * workshop.get("wave_intensity");
        }

        private int dragRippleThresholdPx() {
            return S3Arm64RippleEffectView.dragRippleThresholdPx(
                    Math.min(surfaceWidth, surfaceHeight), inkMode);
        }

        private boolean uploadActiveBackground() {
            return activeBackground != null && !activeBackground.isRecycled()
                    && S3RippleLifecycleNative.nativeUploadBitmap(
                    S3RippleLifecycleNative.TEXTURE_BACKGROUND, activeBackground);
        }

        private void remapActiveBackgroundForSurface(int width, int height) {
            if (activeBackground == null || activeBackground.isRecycled()) {
                backgroundDebugStatus = "surface_without_background";
                return;
            }
            if (activeBackground.getWidth() == width
                    && activeBackground.getHeight() == height) {
                backgroundDebugActiveWidth = activeBackground.getWidth();
                backgroundDebugActiveHeight = activeBackground.getHeight();
                backgroundDebugStatus = "surface_exact_no_remap";
                Log.i(TAG, "background surface mapping mode=" + backgroundDebugMode()
                        + " transform=none dimensions=" + dimensions(width, height)
                        + " mapPasses=" + backgroundDebugMapPasses);
                return;
            }
            Log.w(TAG, "background surface remap mode=" + backgroundDebugMode()
                    + " from=" + dimensions(
                            activeBackground.getWidth(), activeBackground.getHeight())
                    + " to=" + dimensions(width, height)
                    + " priorPasses=" + backgroundDebugMapPasses);
            Bitmap remapped = createMappedBackground(
                    activeBackground, width, height, "surface");
            if (remapped == null) {
                backgroundDebugStatus = "surface_remap_failed";
                return;
            }
            Bitmap previous = activeBackground;
            activeBackground = remapped;
            backgroundDebugActiveWidth = remapped.getWidth();
            backgroundDebugActiveHeight = remapped.getHeight();
            backgroundDebugStatus = "surface_remapped";
            ownBitmap(remapped);
            recycleOwnedBitmap(previous);
        }

        private boolean uploadWaterTexture() {
            return waterBitmap != null && !waterBitmap.isRecycled()
                    && S3RippleLifecycleNative.nativeUploadBitmap(
                    S3RippleLifecycleNative.TEXTURE_WATER, waterBitmap);
        }

        private void ensureWaterBitmap() {
            if (waterBitmap != null && !waterBitmap.isRecycled()) {
                return;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inScaled = false;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap decoded = BitmapFactory.decodeResource(
                    getResources(), R.drawable.s3_reflectionmap, options);
            if (decoded == null) {
                throw new IllegalStateException("s3_reflectionmap decode failed");
            }
            Bitmap normalized = decoded.getConfig() == Bitmap.Config.ARGB_8888
                    ? decoded : decoded.copy(Bitmap.Config.ARGB_8888, false);
            if (normalized == null) {
                decoded.recycle();
                throw new IllegalStateException("s3_reflectionmap RGBA copy failed");
            }
            if (normalized != decoded) {
                decoded.recycle();
            }
            waterBitmap = normalized;
            ownBitmap(normalized);
        }

        private void buildMvp(int width, int height) {
            if (width <= 0 || height <= 0) {
                Matrix.setIdentityM(mvpMatrix, 0);
                return;
            }
            float ratio = width / (float) height;
            Matrix.setLookAtM(
                    viewMatrix, 0,
                    0.0f, 0.0f, 1.0f,
                    0.0f, 0.0f, 0.0f,
                    0.0f, 1.0f, 0.0f);
            perspectiveM(projectionMatrix, 45.0f, ratio, 0.1f, 500.0f);
            Matrix.setIdentityM(worldMatrix, 0);
            Matrix.multiplyMM(worldViewMatrix, 0, viewMatrix, 0, worldMatrix, 0);
            Matrix.translateM(
                    worldViewMatrix,
                    0,
                    0.0f,
                    0.0f,
                    width > height ? -23.8f : -43.05f);
            Matrix.multiplyMM(mvpMatrix, 0, projectionMatrix, 0, worldViewMatrix, 0);
        }

        private void perspectiveM(
                float[] matrix, float angle, float aspect, float near, float far) {
            // Exact Samsung helper, including its nonstandard direct use of angle.
            float f = (float) Math.tan(0.5d * (Math.PI - angle));
            float range = near - far;
            Arrays.fill(matrix, 0.0f);
            matrix[0] = f / aspect;
            matrix[5] = f;
            matrix[10] = far / range;
            matrix[11] = -1.0f;
            matrix[14] = near * far / range;
        }

        private void clearTransparent() {
            GLES20.glViewport(0, 0, Math.max(1, surfaceWidth), Math.max(1, surfaceHeight));
            GLES20.glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
        }

        private void logNativeError(String prefix) {
            String detail = "";
            try {
                detail = S3RippleLifecycleNative.nativeGetLastError();
            } catch (Throwable ignored) {
                // Preserve the original failure when the bridge itself is unavailable.
            }
            Log.e(TAG, prefix + (detail == null || detail.length() == 0 ? "" : ": " + detail));
        }

        private long currentBackgroundSerial() {
            synchronized (bitmapLock) {
                return backgroundSerial;
            }
        }
    }
}
