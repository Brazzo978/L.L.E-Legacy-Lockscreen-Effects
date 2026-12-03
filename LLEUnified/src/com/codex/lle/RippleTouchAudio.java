package com.codex.lle;

import android.content.Context;
import android.media.SoundPool;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.util.HashSet;
import java.util.Set;

/** Shared one-shot touch samples and previous-stream fade for the Ripple renderers. */
final class RippleTouchAudio {
    private static final int FADE_STEPS = 5;
    private static final long FADE_STEP_MS = 10L;

    private final Context context;
    private final String tag;
    private final Object lock = new Object();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<Integer> loadedSamples = new HashSet<>();
    private final Set<Integer> pendingSamples = new HashSet<>();
    private SoundPool pool;
    private int downSample;
    private int dragSample;
    private int lastStream;

    RippleTouchAudio(Context context, String tag, int maxStreams) {
        this.context = context;
        this.tag = tag;
        try {
            synchronized (lock) {
                pool = new SoundPool.Builder()
                        .setMaxStreams(maxStreams)
                        .setAudioAttributes(EffectAudio.soundPoolAttributes(context))
                        .build();
                pool.setOnLoadCompleteListener(new SoundPool.OnLoadCompleteListener() {
                    @Override
                    public void onLoadComplete(SoundPool completedPool, int sampleId, int status) {
                        onSampleLoaded(completedPool, sampleId, status);
                    }
                });
                downSample = pool.load(context, R.raw.s3_ripple_down, 1);
                dragSample = pool.load(context, R.raw.s3_ripple_up, 1);
            }
        } catch (RuntimeException exception) {
            release();
            Log.w(tag, "Could not initialize original Ripple touch sounds", exception);
        }
    }

    void play(boolean down) {
        if (!OverlayPrefs.unlockEffectSoundAllowedNow(context)) {
            return;
        }
        synchronized (lock) {
            int sampleId = down ? downSample : dragSample;
            String source = down ? "down" : "up";
            if (pool == null || sampleId == 0) {
                Log.w(tag, "Ripple touch sound unavailable source=" + source);
            } else if (!loadedSamples.contains(sampleId)) {
                pendingSamples.add(sampleId);
                Log.d(tag, "Ripple touch sound queued until load source=" + source);
            } else {
                playLoadedSample(sampleId, source);
            }
        }
    }

    private void onSampleLoaded(SoundPool completedPool, int sampleId, int status) {
        synchronized (lock) {
            if (completedPool != pool) {
                return;
            }
            if (status != 0) {
                pendingSamples.remove(sampleId);
                Log.w(tag, "Ripple touch sound load failed id=" + sampleId + " status=" + status);
                return;
            }
            loadedSamples.add(sampleId);
            if (pendingSamples.remove(sampleId) && OverlayPrefs.unlockEffectSoundAllowedNow(context)) {
                playLoadedSample(sampleId, "deferred");
            }
        }
    }

    private void playLoadedSample(int sampleId, String source) {
        int streamId = pool.play(sampleId, 1.0f, 1.0f, 0, 0, 1.0f);
        if (streamId == 0) {
            Log.w(tag, "Ripple touch sound play rejected source=" + source);
            return;
        }
        Log.d(tag, "Ripple touch sound played source=" + source + " stream=" + streamId);
        if (sampleId == dragSample && lastStream != 0) {
            fadePreviousStream(pool, lastStream);
        }
        lastStream = streamId;
    }

    private void fadePreviousStream(final SoundPool activePool, final int streamId) {
        final long startedAt = SystemClock.uptimeMillis();
        handler.post(new Runnable() {
            @Override
            public void run() {
                synchronized (lock) {
                    if (activePool != pool) {
                        return;
                    }
                    long elapsedMs = SystemClock.uptimeMillis() - startedAt;
                    int step = (int) Math.min(FADE_STEPS, 1 + elapsedMs / FADE_STEP_MS);
                    float volume = 1.0f - step / (float) FADE_STEPS;
                    activePool.setVolume(streamId, volume, volume);
                    if (step < FADE_STEPS) {
                        handler.postAtTime(this, startedAt + step * FADE_STEP_MS);
                    } else {
                        Log.d(tag, "Ripple touch sound fade complete stream=" + streamId
                                + " afterMs=" + elapsedMs);
                    }
                }
            }
        });
    }

    void release() {
        synchronized (lock) {
            handler.removeCallbacksAndMessages(null);
            if (pool != null) {
                pool.setOnLoadCompleteListener(null);
                pool.release();
                pool = null;
            }
            loadedSamples.clear();
            pendingSamples.clear();
            downSample = 0;
            dragSample = 0;
            lastStream = 0;
        }
    }
}
