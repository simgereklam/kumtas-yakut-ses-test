package tr.com.kumtas.yakut.aectest.audio;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizerResult;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 100% Offline, Zero-API-Key Continuous Streaming Turkish Command Recognizer
 * powered by sherpa-onnx + atasoglu/seda-v0.2-tiny (c16 streaming Zipformer2).
 *
 * Key properties:
 * - No fragile energy-gate clip chopping: feeds every 80ms post-AEC frame continuously.
 * - Adaptive soft-AGC lifts quiet post-AEC3 double-talk ("dur" / "sus") cleanly while gating room hiss.
 * - Resets stream immediately after every matched command and periodically during silence, so it
 *   runs continuously for 20, 50, or 100+ consecutive commands without ever stopping or leaking memory.
 */
public final class StreamingSedaRecognizer implements AutoCloseable {
    private static final String TAG = "YakutTestSeda";
    private static final int SAMPLE_RATE = 16000;
    private static final String ASSET_DIR = "seda-tr";

    public interface Callback {
        void onRecognizerReady(boolean ready, String statusText);
        void onLiveTranscript(String partialText);
        void onCommandDetected(CommandDetector.Command command, String label, String fullText, long detectedMs);
        void onEchoRejected(String rejectedText);
        void onNonCommandSettled(String heardText);
    }

    public interface PlaybackStateProvider {
        boolean isSpeakingNow();
        boolean isPausedNow();
    }

    private static final class AudioChunk {
        final float[] samples;
        final boolean duringPlayback;

        AudioChunk(float[] samples, boolean duringPlayback) {
            this.samples = samples;
            this.duringPlayback = duringPlayback;
        }
    }

    private final Context appContext;
    private final Callback callback;
    private final PlaybackStateProvider stateProvider;
    private final CommandDetector detector = new CommandDetector();

    private final ArrayBlockingQueue<AudioChunk> queue = new ArrayBlockingQueue<>(36);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean enabled = new AtomicBoolean(true);
    private final AtomicBoolean pendingReset = new AtomicBoolean(false);

    // User-adjustable mic sensitivity boost multiplier (1.0f = Normal, 1.8f = Yüksek [default], 2.8f = Maks)
    private volatile float micBoostMultiplier = 1.8f;
    private volatile boolean ready = false;
    private volatile String status = "Yükleniyor...";
    private final Thread workerThread;

    // Soft-AGC envelope state (only touched on workerThread)
    private float smoothedGain = 4.0f;

    public StreamingSedaRecognizer(Context context, Callback callback, PlaybackStateProvider stateProvider) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
        this.stateProvider = stateProvider;
        this.workerThread = new Thread(this::runWorker, "YakutTest-SedaStream");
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
        }
    }

    public float getMicBoostMultiplier() {
        return micBoostMultiplier;
    }

    public void setMicBoostMultiplier(float mult) {
        this.micBoostMultiplier = Math.max(0.6f, Math.min(3.5f, mult));
    }

    public void resetState() {
        detector.reset();
        queue.clear();
        pendingReset.set(true);
    }

    /**
     * Non-blocking enqueue of a 40ms (640-sample) 16 kHz float[-1, 1] post-AEC audio chunk.
     * Drops oldest frame if ever backed up so command latency never drifts.
     */
    public void offerChunk(float[] samples16k, boolean duringPlayback) {
        if (closed.get() || !ready || !enabled.get() || samples16k == null || samples16k.length == 0) {
            return;
        }
        AudioChunk chunk = new AudioChunk(samples16k, duringPlayback);
        if (!queue.offer(chunk)) {
            queue.poll();
            queue.offer(chunk);
        }
    }

    private void runWorker() {
        OnlineRecognizer rec = null;
        OnlineStream stream = null;
        try {
            OnlineTransducerModelConfig transducer = new OnlineTransducerModelConfig();
            transducer.setEncoder(ASSET_DIR + "/encoder.int8.onnx");
            transducer.setDecoder(ASSET_DIR + "/decoder.onnx");
            transducer.setJoiner(ASSET_DIR + "/joiner.int8.onnx");

            OnlineModelConfig modelConfig = new OnlineModelConfig();
            modelConfig.setTransducer(transducer);
            modelConfig.setTokens(ASSET_DIR + "/tokens.txt");
            modelConfig.setNumThreads(2);
            modelConfig.setProvider("cpu");
            modelConfig.setDebug(false);

            OnlineRecognizerConfig config = new OnlineRecognizerConfig();
            config.setModelConfig(modelConfig);
            config.setEnableEndpoint(true);
            // Beam search (without hotwords/bpe.model) noticeably improves short Turkish command accuracy
            config.setDecodingMethod("modified_beam_search");

            rec = new OnlineRecognizer(appContext.getAssets(), config);
            stream = rec.createStream("");

            if (closed.get()) return;
            ready = true;
            status = "Seda TR Beam Hazır (Çevrimdışı)";
            callback.onRecognizerReady(true, status);
            Log.i(TAG, "Streaming Seda v0.2-tiny (c16, beam) initialized cleanly.");

            String lastTranscript = "";
            long lastChangeMs = SystemClock.elapsedRealtime();
            long lastResetMs = lastChangeMs;

            while (!closed.get()) {
                if (pendingReset.compareAndSet(true, false)) {
                    rec.reset(stream);
                    lastTranscript = "";
                    smoothedGain = 4.0f;
                    lastChangeMs = SystemClock.elapsedRealtime();
                    lastResetMs = lastChangeMs;
                    callback.onLiveTranscript("");
                }

                AudioChunk item = queue.poll(35, TimeUnit.MILLISECONDS);
                if (item == null) continue;
                if (!enabled.get()) continue;

                float[] conditioned = applySoftKneeAgc(item.samples, item.duringPlayback);
                stream.acceptWaveform(conditioned, SAMPLE_RATE);

                while (!closed.get() && rec.isReady(stream)) {
                    rec.decode(stream);
                }

                long now = SystemClock.elapsedRealtime();
                OnlineRecognizerResult res = rec.getResult(stream);
                String text = (res != null && res.getText() != null) ? res.getText().trim() : "";

                if (!text.equals(lastTranscript)) {
                    lastTranscript = text;
                    lastChangeMs = now;
                    callback.onLiveTranscript(text);

                    if (!text.isEmpty()) {
                        boolean speaking = stateProvider != null && stateProvider.isSpeakingNow();
                        boolean paused = stateProvider != null && stateProvider.isPausedNow();
                        CommandDetector.DetectionResult det = detector.evaluate(text, speaking, paused, now);
                        if (det.command != CommandDetector.Command.NONE) {
                            callback.onCommandDetected(det.command, det.matchedPhrase, text, now);
                            rec.reset(stream);
                            lastTranscript = "";
                            lastResetMs = now;
                            continue;
                        } else if (det.rejectedAsEcho) {
                            callback.onEchoRejected(text);
                        }
                    }
                }

                // Fast 1.4s stale reset prevents misheard words ("r doğru") from polluting the next "dur" attempt!
                boolean isEndpoint = rec.isEndpoint(stream);
                boolean staleWithText = !lastTranscript.isEmpty() && (now - lastChangeMs) >= 1400L;
                boolean periodicRefresh = (now - lastResetMs) >= 6500L && (now - lastChangeMs) >= 700L;
                if (isEndpoint || staleWithText || periodicRefresh) {
                    if (!lastTranscript.isEmpty()) {
                        callback.onNonCommandSettled(lastTranscript);
                    }
                    rec.reset(stream);
                    lastTranscript = "";
                    lastResetMs = now;
                    lastChangeMs = now;
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            ready = false;
            status = "Seda Hata: " + t.getClass().getSimpleName();
            Log.e(TAG, "StreamingSedaRecognizer error: " + t.getMessage(), t);
            callback.onRecognizerReady(false, status);
        } finally {
            ready = false;
            if (stream != null) {
                try { stream.release(); } catch (Throwable ignored) {}
            }
            if (rec != null) {
                try { rec.release(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Smooth soft-knee AGC conditioner designed specifically to preserve soft Turkish initial
     * consonants (/d/ in "dur", /s/ in "sus") even when Qualcomm HW-AEC lowers mic amplitude:
     * - NEVER hard-zeroes above 0.0004 RMS (avoids chopping off /d/ -> "r doğru").
     * - Gently scales soft speech toward 0.22 RMS with user-selectable boost (up to 48x).
     */
    private float[] applySoftKneeAgc(float[] in, boolean duringPlayback) {
        double sumSq = 0.0;
        float peak = 0f;
        for (float v : in) {
            sumSq += v * v;
            float a = Math.abs(v);
            if (a > peak) peak = a;
        }
        float rms = (float) Math.sqrt(sumSq / in.length);
        float[] out = new float[in.length];

        // Only attenuate ultra-quiet digital silence (< 0.0004 RMS) smoothly — never hard-chop /d/ or /s/!
        if (rms < 0.0004f && peak < 0.0010f) {
            smoothedGain = smoothedGain * 0.92f + 2.0f * 0.08f;
            for (int i = 0; i < in.length; i++) {
                out[i] = in[i] * 0.25f;
            }
            return out;
        }

        float boost = micBoostMultiplier;
        float maxGain = Math.min(55.0f, (duringPlayback ? 26.0f : 14.0f) * boost);
        float targetRms = 0.20f;
        float desiredGain = Math.min(maxGain, Math.min(0.75f / Math.max(peak, 1e-4f), targetRms / Math.max(rms, 1e-4f)));
        if (desiredGain < 1.0f) desiredGain = 1.0f;

        // Very fast attack (75%) so the very first 40ms of "dur"/"sus" gets immediate full lift!
        if (desiredGain > smoothedGain) {
            smoothedGain = smoothedGain * 0.25f + desiredGain * 0.75f;
        } else {
            smoothedGain = smoothedGain * 0.55f + desiredGain * 0.45f;
        }

        float g = smoothedGain;
        for (int i = 0; i < in.length; i++) {
            float v = in[i] * g;
            if (v > 0.95f) v = 0.95f;
            else if (v < -0.95f) v = -0.95f;
            out[i] = v;
        }
        return out;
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
