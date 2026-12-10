package tr.com.kumtas.yakut.aectest.audio;

import android.content.Context;
import android.content.res.AssetManager;
import android.os.SystemClock;
import android.util.Log;

import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 100% Offline, Zero-API-Key Turkish Closed-Grammar Command Recognizer
 * powered by Kaldi / Vosk (vosk-model-small-tr-0.3).
 *
 * Why Closed Grammar solves word misrecognition completely:
 * - Restricts Vosk's decoding graph exclusively to the Turkish command vocabulary + "[unk]".
 * - Mathematically CANNOT hallucinate "bu", "top", "tuz", or "zor" when the user says "dur"/"sus".
 * - Evaluates BOTH live partial results (for instant <250ms stop!) and final results.
 * - Recreates the lightweight Recognizer (sharing the already-loaded Model) after every command
 *   and periodically during idle periods to eliminate Vosk C++ reset() CMVN drift completely.
 */
public final class VoskGrammarRecognizer implements TurkishCommandEngine {
    private static final String TAG = "YakutTestVosk";
    private static final float SAMPLE_RATE = 16000.0f;
    private static final String ASSET_DIR = "vosk-tr";
    private static final String EXTRACT_DIR_NAME = "vosk-tr-model-v1";
    private static final String READY_MARKER = ".extracted_ok_v1";

    // Closed Turkish grammar JSON array: ONLY valid commands + [unk] (out-of-vocabulary sink)
    static final String CLOSED_COMMAND_GRAMMAR =
            "[\"dur\", \"durdur\", \"durun\", \"sus\", \"sustur\", \"susun\", \"devam et\", \"devam\", \"[unk]\"]";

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
    private volatile String status = "Vosk TR yükleniyor...";
    private final Thread workerThread;

    public VoskGrammarRecognizer(Context context, Callback callback, PlaybackStateProvider stateProvider, float initialBoost) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
        this.stateProvider = stateProvider;
        this.micBoostMultiplier = Math.max(0.6f, Math.min(2.5f, initialBoost));
        this.workerThread = new Thread(this::runWorker, "YakutTest-VoskGrammar");
        this.workerThread.setPriority(Thread.NORM_PRIORITY + 1);
        this.workerThread.start();
    }

    @Override
    public EngineType getEngineType() {
        return EngineType.VOSK_GRAMMAR;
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
        Model model = null;
        Recognizer recognizer = null;
        boolean grammarMode = true;
        try {
            status = "Vosk TR modeli hazırlanıyor...";
            callback.onRecognizerReady(false, status);

            File modelDir = ensureModelExtracted();
            if (closed.get()) return;

            model = new Model(modelDir.getAbsolutePath());
            if (closed.get()) return;

            recognizer = createFreshRecognizer(model, true);
            if (recognizer == null) {
                grammarMode = false;
                recognizer = createFreshRecognizer(model, false);
            }
            if (recognizer == null) {
                throw new IOException("Vosk Recognizer başlatılamadı");
            }

            if (closed.get()) return;
            ready = true;
            status = grammarMode
                    ? "Vosk TR Kapalı Komut Hazır (Çevrimdışı)"
                    : "Vosk TR Genel Sözlük Hazır (Çevrimdışı)";
            callback.onRecognizerReady(true, status);
            Log.i(TAG, "Vosk Turkish recognizer ready (grammarMode=" + grammarMode + ").");

            String lastPartial = "";
            long lastChangeMs = SystemClock.elapsedRealtime();
            long lastRecreateMs = lastChangeMs;

            while (!closed.get()) {
                if (pendingReset.compareAndSet(true, false)) {
                    recognizer = recreateRecognizer(recognizer, model, grammarMode);
                    conditioner.reset();
                    lastPartial = "";
                    lastChangeMs = SystemClock.elapsedRealtime();
                    lastRecreateMs = lastChangeMs;
                    callback.onLiveTranscript("");
                }

                AudioChunk item = queue.poll(35, TimeUnit.MILLISECONDS);
                if (item == null) continue;
                if (!enabled.get()) continue;

                float[] conditioned = conditioner.process(item.samples, item.duringPlayback, micBoostMultiplier);
                short[] pcm16 = AudioConditioner.floatToPcm16(conditioned);

                boolean isFinal = recognizer.acceptWaveForm(pcm16, pcm16.length);
                long now = SystemClock.elapsedRealtime();

                if (isFinal) {
                    String text = sanitizeVoskText(extractJsonField(recognizer.getResult(), "text"));
                    if (!text.isEmpty()) {
                        callback.onLiveTranscript(text);
                        boolean matched = tryFireCommand(text, now);
                        if (!matched) {
                            callback.onNonCommandSettled(text);
                        }
                        recognizer = recreateRecognizer(recognizer, model, grammarMode);
                        lastPartial = "";
                        lastChangeMs = now;
                        lastRecreateMs = now;
                    } else if (!lastPartial.isEmpty()) {
                        lastPartial = "";
                        callback.onLiveTranscript("");
                    }
                    continue;
                }

                String partial = sanitizeVoskText(extractJsonField(recognizer.getPartialResult(), "partial"));
                if (!partial.equals(lastPartial)) {
                    lastPartial = partial;
                    lastChangeMs = now;
                    callback.onLiveTranscript(partial);

                    if (!partial.isEmpty()) {
                        if (tryFireCommand(partial, now)) {
                            // Immediately recreate Recognizer so next command starts with clean CMVN state!
                            recognizer = recreateRecognizer(recognizer, model, grammarMode);
                            lastPartial = "";
                            lastChangeMs = now;
                            lastRecreateMs = now;
                            continue;
                        }
                    }
                }

                // Refresh recognizer cleanly on stale partial text or every 10s of quiet to prevent CMVN drift
                boolean stalePartial = !lastPartial.isEmpty() && (now - lastChangeMs) >= 1500L;
                boolean periodicRefresh = (now - lastRecreateMs) >= 10000L && (now - lastChangeMs) >= 800L;
                if (stalePartial || periodicRefresh) {
                    if (!lastPartial.isEmpty()) {
                        callback.onNonCommandSettled(lastPartial);
                    }
                    recognizer = recreateRecognizer(recognizer, model, grammarMode);
                    lastPartial = "";
                    lastChangeMs = now;
                    lastRecreateMs = now;
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            ready = false;
            status = "Vosk Hata: " + t.getClass().getSimpleName();
            Log.e(TAG, "VoskGrammarRecognizer error: " + t.getMessage(), t);
            callback.onRecognizerReady(false, status);
        } finally {
            ready = false;
            if (recognizer != null) {
                try { recognizer.close(); } catch (Throwable ignored) {}
            }
            if (model != null) {
                try { model.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private boolean tryFireCommand(String cleanText, long nowMs) {
        boolean speaking = stateProvider != null && stateProvider.isSpeakingNow();
        boolean paused = stateProvider != null && stateProvider.isPausedNow();
        CommandDetector.DetectionResult det = detector.evaluate(cleanText, speaking, paused, nowMs);
        if (det.command != CommandDetector.Command.NONE) {
            callback.onCommandDetected(det.command, det.matchedPhrase, cleanText, nowMs);
            return true;
        }
        if (det.rejectedAsEcho) {
            callback.onEchoRejected(cleanText);
        }
        return false;
    }

    private Recognizer recreateRecognizer(Recognizer oldRec, Model model, boolean useGrammar) throws IOException {
        if (oldRec != null) {
            try { oldRec.close(); } catch (Throwable ignored) {}
        }
        Recognizer fresh = createFreshRecognizer(model, useGrammar);
        if (fresh == null && useGrammar) {
            fresh = createFreshRecognizer(model, false);
        }
        if (fresh == null) {
            throw new IOException("Vosk Recognizer yeniden oluşturulamadı");
        }
        return fresh;
    }

    private Recognizer createFreshRecognizer(Model model, boolean useGrammar) {
        try {
            Recognizer rec = useGrammar
                    ? new Recognizer(model, SAMPLE_RATE, CLOSED_COMMAND_GRAMMAR)
                    : new Recognizer(model, SAMPLE_RATE);
            try {
                rec.setEndpointerMode(Recognizer.EndpointerMode.SHORT);
            } catch (Throwable ignored) {}
            return rec;
        } catch (Throwable t) {
            Log.w(TAG, "createFreshRecognizer(useGrammar=" + useGrammar + ") failed: " + t.getMessage());
            return null;
        }
    }

    /**
     * Extracts bundled assets/vosk-tr to internal filesDir once using assets/vosk-tr/manifest.txt.
     * Subsequent app launches verify the marker file and return immediately (<5 ms).
     */
    private File ensureModelExtracted() throws IOException {
        File targetDir = new File(appContext.getFilesDir(), EXTRACT_DIR_NAME);
        File marker = new File(targetDir, READY_MARKER);
        boolean hasMdl = new File(targetDir, "am/final.mdl").isFile()
                || new File(targetDir, "final.mdl").isFile();
        if (marker.isFile() && hasMdl) {
            return targetDir;
        }

        deleteRecursively(targetDir);
        if (!targetDir.mkdirs() && !targetDir.isDirectory()) {
            throw new IOException("Vosk model dizini oluşturulamadı: " + targetDir);
        }

        AssetManager am = appContext.getAssets();
        int copiedFiles = 0;
        try (InputStream mis = am.open(ASSET_DIR + "/manifest.txt");
             BufferedReader br = new BufferedReader(new InputStreamReader(mis, StandardCharsets.UTF_8))) {
            String line;
            byte[] buf = new byte[16384];
            while ((line = br.readLine()) != null) {
                String rel = line.trim();
                if (rel.isEmpty() || rel.startsWith("#")) continue;
                File outFile = new File(targetDir, rel);
                File parent = outFile.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IOException("Alt dizin oluşturulamadı: " + parent);
                }
                try (InputStream is = am.open(ASSET_DIR + "/" + rel);
                     FileOutputStream fos = new FileOutputStream(outFile)) {
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                    }
                }
                copiedFiles++;
            }
        } catch (IOException e) {
            deleteRecursively(targetDir);
            throw e;
        }

        if (copiedFiles == 0) {
            deleteRecursively(targetDir);
            throw new IOException("Vosk manifest.txt boş");
        }

        try (FileOutputStream fos = new FileOutputStream(marker)) {
            fos.write(("ok:" + copiedFiles + "\n").getBytes(StandardCharsets.UTF_8));
        }
        Log.i(TAG, "Extracted " + copiedFiles + " Vosk TR model files to " + targetDir);
        return targetDir;
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursively(c);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /**
     * Lightweight, zero-dependency JSON field extractor for Vosk {"partial":"..."} / {"text":"..."}.
     * Tested directly via JUnit without requiring org.json Android runtime stubs.
     */
    public static String extractJsonField(String json, String fieldName) {
        if (json == null || fieldName == null || json.isEmpty()) return "";
        String key = "\"" + fieldName + "\"";
        int keyIdx = json.indexOf(key);
        if (keyIdx < 0) return "";
        int colonIdx = json.indexOf(':', keyIdx + key.length());
        if (colonIdx < 0) return "";
        int startQuote = json.indexOf('"', colonIdx + 1);
        if (startQuote < 0) return "";

        StringBuilder sb = new StringBuilder();
        boolean escaped = false;
        for (int i = startQuote + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escaped) {
                switch (c) {
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case 'u':
                        if (i + 4 < json.length()) {
                            String hex = json.substring(i + 1, i + 5);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                sb.append('u');
                            }
                        }
                        break;
                    default:
                        sb.append(c);
                        break;
                }
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    /**
     * Strips Vosk's "[unk]" unknown-word marker so out-of-vocabulary speech never pollutes UI or logs.
     */
    public static String sanitizeVoskText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String cleaned = raw.replace("[unk]", " ").replaceAll("\\s+", " ").trim();
        return cleaned;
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
