package tr.com.kumtas.yakut.aectest.audio;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 100% Offline Neural Silero VAD Barge-In Engine ("Konuşunca Anında Sus").
 *
 * Runs Silero VAD (silero_vad.onnx, 643 KB) continuously on 32 ms (512-sample) post-AEC windows
 * on its own dedicated thread (<0.5 ms inference per frame on Snapdragon 732G).
 *
 * When enabled and Yakut is speaking under hardware/software AEC protection, ANY real human voice
 * lasting ~160-192 ms cuts Yakut immediately — NO magic keyword required!
 */
public final class SileroBargeInDetector implements AutoCloseable {
    private static final String TAG = "YakutSileroVad";
    private static final int SAMPLE_RATE = 16000;
    private static final int WINDOW_SAMPLES = 512; // 32.0 ms @ 16 kHz (native Silero VAD window)
    private static final String MODEL_ASSET_PATH = "vad/silero_vad.onnx";

    public interface Callback {
        void onVadReady(boolean ready, String statusText);
        void onNaturalBargeIn(float vadProb, long speechOnsetMs, long detectedMs);
    }

    private static final class VadWindow {
        final float[] samples512;
        final float cleanRms;
        final boolean speakingNow;
        final boolean aecProtected;

        VadWindow(float[] samples512, float cleanRms, boolean speakingNow, boolean aecProtected) {
            this.samples512 = samples512;
            this.cleanRms = cleanRms;
            this.speakingNow = speakingNow;
            this.aecProtected = aecProtected;
        }
    }

    private final Context appContext;
    private final Callback callback;
    private final NaturalBargeInTracker tracker = new NaturalBargeInTracker();
    private final AudioConditioner conditioner = new AudioConditioner();
    private final ArrayBlockingQueue<VadWindow> queue = new ArrayBlockingQueue<>(32);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean enabled = new AtomicBoolean(true);
    private final AtomicBoolean pendingReset = new AtomicBoolean(false);

    // Accumulator touched only from audio thread
    private final float[] accum512 = new float[WINDOW_SAMPLES];
    private int accumPos = 0;

    private volatile boolean ready = false;
    private volatile String status = "Silero VAD yükleniyor...";
    private volatile float lastVadProb = 0f;
    private volatile float micBoostMultiplier = 1.0f;
    private final Thread workerThread;

    public SileroBargeInDetector(Context context, Callback callback) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
        this.workerThread = new Thread(this::runWorker, "YakutTest-SileroVAD");
        this.workerThread.setPriority(Thread.NORM_PRIORITY + 1);
        this.workerThread.start();
    }

    public boolean isReady() {
        return ready && !closed.get();
    }

    public String getStatus() {
        return status;
    }

    public boolean isEnabled() {
        return enabled.get();
    }

    public void setEnabled(boolean isEnabled) {
        enabled.set(isEnabled);
        if (!isEnabled) {
            queue.clear();
            pendingReset.set(true);
            lastVadProb = 0f;
        }
    }

    public void setMicBoostMultiplier(float mult) {
        this.micBoostMultiplier = Math.max(0.6f, Math.min(2.5f, mult));
    }

    public float getLastVadProb() {
        return lastVadProb;
    }

    public void resetState() {
        tracker.reset();
        queue.clear();
        pendingReset.set(true);
        lastVadProb = 0f;
    }

    /**
     * Called from the 10ms audio loop with 160-sample (10 ms) post-AEC audio frames.
     * Accumulates exact 512-sample (32 ms) windows and dispatches non-blockingly to Silero VAD thread.
     */
    public void offerFrame10ms(float[] clean160, boolean speakingNow, boolean aecProtected) {
        if (closed.get() || !ready || clean160 == null || clean160.length == 0) {
            return;
        }
        int srcPos = 0;
        while (srcPos < clean160.length) {
            int copy = Math.min(WINDOW_SAMPLES - accumPos, clean160.length - srcPos);
            System.arraycopy(clean160, srcPos, accum512, accumPos, copy);
            accumPos += copy;
            srcPos += copy;

            if (accumPos >= WINDOW_SAMPLES) {
                float[] win = new float[WINDOW_SAMPLES];
                double sumSq = 0.0;
                for (int i = 0; i < WINDOW_SAMPLES; i++) {
                    float v = accum512[i];
                    win[i] = v;
                    sumSq += (double) v * (double) v;
                }
                float rms = (float) Math.sqrt(sumSq / WINDOW_SAMPLES);
                accumPos = 0;

                VadWindow item = new VadWindow(win, rms, speakingNow, aecProtected);
                if (!queue.offer(item)) {
                    queue.poll();
                    queue.offer(item);
                }
            }
        }
    }

    private void runWorker() {
        Vad vad = null;
        try {
            SileroVadModelConfig silero = new SileroVadModelConfig();
            silero.setModel(MODEL_ASSET_PATH);
            silero.setThreshold(NaturalBargeInTracker.DEFAULT_PROB_THRESHOLD);
            silero.setMinSilenceDuration(0.25f);
            silero.setMinSpeechDuration(0.16f);
            silero.setWindowSize(WINDOW_SAMPLES);
            silero.setMaxSpeechDuration(8.0f);

            VadModelConfig cfg = new VadModelConfig();
            cfg.setSileroVadModelConfig(silero);
            cfg.setSampleRate(SAMPLE_RATE);
            cfg.setNumThreads(1);
            cfg.setProvider("cpu");
            cfg.setDebug(false);

            vad = new Vad(appContext.getAssets(), cfg);
            if (closed.get()) return;

            ready = true;
            status = "Silero VAD Hazır (Doğal Araya Girme)";
            callback.onVadReady(true, status);
            Log.i(TAG, "Silero VAD initialized cleanly (512-sample / 32ms window).");

            while (!closed.get()) {
                if (pendingReset.compareAndSet(true, false)) {
                    vad.reset();
                    tracker.reset();
                    conditioner.reset();
                    lastVadProb = 0f;
                }

                VadWindow win = queue.poll(35, TimeUnit.MILLISECONDS);
                if (win == null) continue;

                // Keep ultra-quiet digital silence untouched so 0.000 HW-AEC echo produces 0.00 VAD prob
                float prob;
                if (win.cleanRms < 0.0005f) {
                    prob = 0f;
                } else {
                    float[] conditioned = conditioner.process(
                            win.samples512,
                            win.speakingNow,
                            Math.min(1.5f, micBoostMultiplier)
                    );
                    prob = vad.compute(conditioned);
                    if (Float.isNaN(prob) || prob < 0f) prob = 0f;
                    else if (prob > 1f) prob = 1f;
                }

                lastVadProb = prob;

                if (!enabled.get()) {
                    continue;
                }

                long now = SystemClock.elapsedRealtime();
                NaturalBargeInTracker.Decision dec = tracker.evaluateFrame(
                        prob, win.cleanRms, win.speakingNow, win.aecProtected, now
                );
                if (dec.triggered) {
                    callback.onNaturalBargeIn(dec.vadProb, dec.speechOnsetMs, now);
                    vad.reset();
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            ready = false;
            status = "Silero VAD Hata: " + t.getClass().getSimpleName();
            Log.e(TAG, "SileroBargeInDetector error: " + t.getMessage(), t);
            callback.onVadReady(false, status);
        } finally {
            ready = false;
            if (vad != null) {
                try { vad.release(); } catch (Throwable ignored) {}
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        queue.clear();
        workerThread.interrupt();
        try {
            workerThread.join(1200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
