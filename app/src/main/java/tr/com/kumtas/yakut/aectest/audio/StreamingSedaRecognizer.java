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
 * powered by sherpa-onnx + atasoglu/seda-v0.2 FULL (66M params, c16 streaming Zipformer2).
 *
 * Improvements over v1.1 (seda-v0.2-tiny 4.5M):
 * - 15x larger acoustic model (66M vs 4.5M) rated at 7.44% WER on Turkish telephone audio (300-3400 Hz)
 *   and 8.57% WER on overlapping speech (outperforming Whisper Medium).
 * - Uses peak-safe zero-clipping AudioConditioner (fixes v1.1 square-wave distortion).
 * - Uses greedy_search + 3 CPU threads for fast real-time decoding on Snapdragon 732G.
 */
public final class StreamingSedaRecognizer implements TurkishCommandEngine {
    private static final String TAG = "YakutTestSeda";
    private static final int SAMPLE_RATE = 16000;
    private static final String ASSET_DIR = "seda-tr";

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
    private final AudioConditioner conditioner = new AudioConditioner();

    private final ArrayBlockingQueue<AudioChunk> queue = new ArrayBlockingQueue<>(36);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean enabled = new AtomicBoolean(true);
    private final AtomicBoolean pendingReset = new AtomicBoolean(false);

    private volatile float micBoostMultiplier = 1.0f;
    private volatile boolean ready = false;
    private volatile String status = "Seda 66M yükleniyor...";
    private final Thread workerThread;

    public StreamingSedaRecognizer(Context context, Callback callback, PlaybackStateProvider stateProvider, float initialBoost) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
        this.stateProvider = stateProvider;
        this.micBoostMultiplier = Math.max(0.6f, Math.min(2.5f, initialBoost));
        this.workerThread = new Thread(this::runWorker, "YakutTest-SedaFull66M");
        this.workerThread.setPriority(Thread.NORM_PRIORITY + 1);
        this.workerThread.start();
    }

    @Override
    public EngineType getEngineType() {
        return EngineType.SEDA_V02_FULL;
    }

    @Override
    public boolean isReady() {
        return ready && !closed.get();
    }

    @Override
    public String getStatus() {
        return status;
    }

    @Override
    public boolean isEnabled() {
        return enabled.get();
    }

    @Override
    public void setEnabled(boolean isEnabled) {
        enabled.set(isEnabled);
        if (!isEnabled) {
            queue.clear();
            pendingReset.set(true);
        }
    }

    @Override
    public float getMicBoostMultiplier() {
        return micBoostMultiplier;
    }

    @Override
    public void setMicBoostMultiplier(float mult) {
        this.micBoostMultiplier = Math.max(0.6f, Math.min(2.5f, mult));
    }

    @Override
    public void resetState() {
        detector.reset();
        queue.clear();
        pendingReset.set(true);
    }

    @Override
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
            status = "Seda v0.2 FULL (66M) yükleniyor...";
            callback.onRecognizerReady(false, status);

            OnlineTransducerModelConfig transducer = new OnlineTransducerModelConfig();
            transducer.setEncoder(ASSET_DIR + "/encoder.int8.onnx");
            transducer.setDecoder(ASSET_DIR + "/decoder.onnx");
            transducer.setJoiner(ASSET_DIR + "/joiner.int8.onnx");

            OnlineModelConfig modelConfig = new OnlineModelConfig();
            modelConfig.setTransducer(transducer);
            modelConfig.setTokens(ASSET_DIR + "/tokens.txt");
            modelConfig.setNumThreads(3);
            modelConfig.setProvider("cpu");
            modelConfig.setDebug(false);

            OnlineRecognizerConfig config = new OnlineRecognizerConfig();
            config.setModelConfig(modelConfig);
            config.setEnableEndpoint(true);
            // Greedy search keeps 66M model blazing fast (<0.4x RTF) on Snapdragon 732G
            config.setDecodingMethod("greedy_search");

            rec = new OnlineRecognizer(appContext.getAssets(), config);
            stream = rec.createStream("");

            if (closed.get()) return;
            ready = true;
            status = "Seda v0.2 FULL (66M) Hazır (Çevrimdışı)";
            callback.onRecognizerReady(true, status);
            Log.i(TAG, "Streaming Seda v0.2 FULL 66M (c16, greedy, 3 threads) initialized cleanly.");

            String lastTranscript = "";
            long lastChangeMs = SystemClock.elapsedRealtime();
            long lastResetMs = lastChangeMs;

            while (!closed.get()) {
                if (pendingReset.compareAndSet(true, false)) {
                    rec.reset(stream);
                    conditioner.reset();
                    lastTranscript = "";
                    lastChangeMs = SystemClock.elapsedRealtime();
                    lastResetMs = lastChangeMs;
                    callback.onLiveTranscript("");
                }

                AudioChunk item = queue.poll(35, TimeUnit.MILLISECONDS);
                if (item == null) continue;
                if (!enabled.get()) continue;

                float[] conditioned = conditioner.process(item.samples, item.duringPlayback, micBoostMultiplier);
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
            status = "Seda 66M Hata: " + t.getClass().getSimpleName();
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

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        queue.clear();
        workerThread.interrupt();
        try {
            workerThread.join(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
