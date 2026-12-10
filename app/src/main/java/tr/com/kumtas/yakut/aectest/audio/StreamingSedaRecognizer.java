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

    private final ArrayBlockingQueue<AudioChunk> queue = new ArrayBlockingQueue<>(24);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean enabled = new AtomicBoolean(true);
    private final AtomicBoolean pendingReset = new AtomicBoolean(false);

    private volatile boolean ready = false;
    private volatile String status = "Yükleniyor...";
    private final Thread workerThread;

    // Soft-AGC envelope state (only touched on workerThread)
    private float smoothedGain = 2.0f;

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

    public void resetState() {
        detector.reset();
        queue.clear();
        pendingReset.set(true);
    }

    /**
     * Non-blocking enqueue of an 80ms (1280-sample) 16 kHz float[-1, 1] post-AEC audio chunk.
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
            config.setDecodingMethod("greedy_search");

            rec = new OnlineRecognizer(appContext.getAssets(), config);
            stream = rec.createStream("");

            if (closed.get()) return;
            ready = true;
            status = "Seda TR Hazır (Çevrimdışı)";
            callback.onRecognizerReady(true, status);
            Log.i(TAG, "Streaming Seda v0.2-tiny (c16) initialized cleanly.");

            String lastTranscript = "";
            long lastChangeMs = SystemClock.elapsedRealtime();
            long lastResetMs = lastChangeMs;

            while (!closed.get()) {
                if (pendingReset.compareAndSet(true, false)) {
                    rec.reset(stream);
                    lastTranscript = "";
                    smoothedGain = 2.0f;
                    lastChangeMs = SystemClock.elapsedRealtime();
                    lastResetMs = lastChangeMs;
                    callback.onLiveTranscript("");
                }

                AudioChunk item = queue.poll(60, TimeUnit.MILLISECONDS);
                if (item == null) continue;
                if (!enabled.get()) continue;

                float[] conditioned = applySoftAgc(item.samples, item.duringPlayback);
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

                // Clean automatic stream reset prevents drift & ensures 100+ consecutive commands never stall
                boolean isEndpoint = rec.isEndpoint(stream);
                boolean staleWithText = !lastTranscript.isEmpty() && (now - lastChangeMs) >= 2800L;
                boolean periodicRefresh = (now - lastResetMs) >= 8500L && (now - lastChangeMs) >= 900L;
                if (isEndpoint || staleWithText || periodicRefresh) {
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
     * Smooth soft-AGC conditioner for continuous streaming:
     * - Gates very quiet post-AEC hiss (< 0.0022 RMS) to clean zeros so echo floor doesn't hallucinate.
     * - Gently amplifies double-talk speech toward 0.16 RMS (max 22x during playback, 10x when quiet).
     */
    private float[] applySoftAgc(float[] in, boolean duringPlayback) {
        double sumSq = 0.0;
        float peak = 0f;
        for (float v : in) {
            sumSq += v * v;
            float a = Math.abs(v);
            if (a > peak) peak = a;
        }
        float rms = (float) Math.sqrt(sumSq / in.length);
        float gate = duringPlayback ? 0.0028f : 0.0020f;

        float[] out = new float[in.length];
        if (rms < gate || peak < gate * 1.4f) {
            smoothedGain = smoothedGain * 0.90f + 1.5f * 0.10f;
            return out; // clean zeros
        }

        float maxGain = duringPlayback ? 22.0f : 10.0f;
        float desiredGain = Math.min(maxGain, Math.min(0.65f / Math.max(peak, 1e-4f), 0.16f / Math.max(rms, 1e-4f)));
        if (desiredGain < 1.0f) desiredGain = 1.0f;

        // Fast attack so first syllable of "dur"/"sus" is never lost, gentle release
        if (desiredGain > smoothedGain) {
            smoothedGain = smoothedGain * 0.35f + desiredGain * 0.65f;
        } else {
            smoothedGain = smoothedGain * 0.60f + desiredGain * 0.40f;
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
