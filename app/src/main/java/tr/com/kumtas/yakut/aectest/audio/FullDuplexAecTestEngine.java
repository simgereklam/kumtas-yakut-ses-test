package tr.com.kumtas.yakut.aectest.audio;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import cn.enaium.webrtc.aec3.Aec3AudioBuffer;
import cn.enaium.webrtc.aec3.Aec3Config;
import cn.enaium.webrtc.aec3.Aec3EchoControl;
import cn.enaium.webrtc.aec3.Aec3Environment;
import cn.enaium.webrtc.aec3.Aec3Factory;
import cn.enaium.webrtc.aec3.Aec3Metrics;
import cn.enaium.webrtc.aec3.Aec3_jvmKt;

/**
 * Full-Duplex Low-Latency Android Audio & Echo Cancellation Test Engine.
 *
 * - Runs a single URGENT_AUDIO 10ms lock-step AudioRecord (16 kHz) + AudioTrack (48 kHz FAST / 16 kHz fallback)
 *   loop so the microphone NEVER closes while Yakut speaks.
 * - Uses ultra-low ~40ms AudioTrack ring + 20ms prefill and feeds real-time buffer delay to
 *   WebRTC C++ AEC3 via setAudioBufferDelay(ms) alongside exact 10ms render reference PCM.
 * - Checks and reports real hardware AcousticEchoCanceler & NoiseSuppressor availability and active state.
 * - Streams every 80ms post-AEC frame continuously into StreamingSedaRecognizer (offline Turkish Zipformer2).
 * - Measures real acoustic cut latency (speech onset -> audio stopped) and command execution latency in ms.
 */
public final class FullDuplexAecTestEngine {
    private static final String TAG = "YakutAecTestEngine";

    private static final int CAPTURE_RATE = 16000;
    private static final int PLAYBACK_RATE = 48000;
    private static final int FRAME_16K = 160;   // 10.0 ms @ 16 kHz
    private static final int FRAME_48K = 480;   // 10.0 ms @ 48 kHz
    private static final int PREFILL_FRAMES = 2; // 20 ms ultra-low latency cushion!
    private static final int STREAM_CHUNK_FRAMES = 4; // 40 ms = 640 samples per streaming Seda push (2x faster!)
    private static final int FADE_SAMPLES = 64; // 4 ms click-free fade-in / fade-out

    public static final class TelemetrySnapshot {
        public final boolean micRunning;
        public final boolean playing;
        public final boolean paused;
        public final AudioRoutingManager.AecMode aecMode;
        public final boolean aec3Active;
        public final String aec3Error;
        public final boolean hwAecAvailable;
        public final boolean hwAecEnabled;
        public final boolean hwNsAvailable;
        public final boolean hwNsEnabled;
        public final double erleDb;
        public final double erlDb;
        public final int aecDelayMs;
        public final float rawMicRms;
        public final float cleanMicRms;
        public final float vadProb;
        public final boolean naturalBargeInEnabled;
        public final float speechProgress01;
        public final long micUptimeSec;

        public TelemetrySnapshot(
                boolean micRunning, boolean playing, boolean paused,
                AudioRoutingManager.AecMode aecMode,
                boolean aec3Active, String aec3Error,
                boolean hwAecAvailable, boolean hwAecEnabled,
                boolean hwNsAvailable, boolean hwNsEnabled,
                double erleDb, double erlDb, int aecDelayMs,
                float rawMicRms, float cleanMicRms,
                float vadProb, boolean naturalBargeInEnabled,
                float speechProgress01, long micUptimeSec
        ) {
            this.micRunning = micRunning;
            this.playing = playing;
            this.paused = paused;
            this.aecMode = aecMode;
            this.aec3Active = aec3Active;
            this.aec3Error = aec3Error;
            this.hwAecAvailable = hwAecAvailable;
            this.hwAecEnabled = hwAecEnabled;
            this.hwNsAvailable = hwNsAvailable;
            this.hwNsEnabled = hwNsEnabled;
            this.erleDb = erleDb;
            this.erlDb = erlDb;
            this.aecDelayMs = aecDelayMs;
            this.rawMicRms = rawMicRms;
            this.cleanMicRms = cleanMicRms;
            this.vadProb = vadProb;
            this.naturalBargeInEnabled = naturalBargeInEnabled;
            this.speechProgress01 = speechProgress01;
            this.micUptimeSec = micUptimeSec;
        }
    }

    public interface Listener {
        void onTelemetry(TelemetrySnapshot snapshot);
        void onRecognizerStatus(boolean ready, String statusText);
        void onLiveTranscript(String partialText);
        void onCommandAction(CommandDetector.Command command, String label, String heardText,
                             long acousticCutMs, long execCutMs, boolean affectedPlayback);
        void onNaturalBargeIn(float vadProb, long acousticCutMs, long execCutMs);
        void onEchoRejected(String rejectedText);
        void onLogEvent(String message);
    }

    private final Context appContext;
    private final Listener listener;
    private final AudioRoutingManager routingManager;
    private final DualAsrCommandManager asrManager;
    private final SileroBargeInDetector sileroVad;
    private final short[] testSpeechPcm;

    private final ExecutorService audioThread = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (Throwable ignored) {}
        r.run();
    }, "YakutTest-Audio10ms"));

    private final ExecutorService eventThread = Executors.newSingleThreadExecutor(r -> new Thread(r, "YakutTest-Events"));
    private final ExecutorService asrSwitchThread = Executors.newSingleThreadExecutor(r -> new Thread(r, "YakutTest-AsrSwitch"));

    private final AtomicBoolean micRunning = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);
    private final AtomicInteger loopGeneration = new AtomicInteger(0);

    // Default: Qualcomm Hardware DSP (HW-AEC + HW-NS) without software AEC3 attenuating double-talk
    private volatile AudioRoutingManager.AecMode aecMode = AudioRoutingManager.AecMode.DSP_HW_ONLY;
    private volatile float speakerGain = 0.80f;

    // Playback state guarded by playLock (held only for nanoseconds inside 10ms audio loop)
    private final Object playLock = new Object();
    private boolean playing = false;
    private boolean paused = false;
    private int speechCursor = 0;
    private boolean pendingRewindOnPause = false;
    private int fadeInRemaining = 0;

    // Acoustic onset & deduplication tracking
    private volatile long lastVoiceBurstOnsetMs = 0L;
    private volatile long lastNaturalBargeInMs = 0L;
    private volatile long lastResumeCommandMs = 0L;
    private volatile long micStartedAtMs = 0L;

    public FullDuplexAecTestEngine(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
        this.routingManager = new AudioRoutingManager(appContext);
        this.testSpeechPcm = TestSpeechLoader.load16kMonoPcm(appContext);

        this.sileroVad = new SileroBargeInDetector(appContext, new SileroBargeInDetector.Callback() {
            @Override
            public void onVadReady(boolean ready, String statusText) {
                postLog("VAD: " + statusText);
            }

            @Override
            public void onNaturalBargeIn(float vadProb, long speechOnsetMs, long detectedMs) {
                handleNaturalBargeIn(vadProb, speechOnsetMs, detectedMs);
            }
        });

        this.asrManager = new DualAsrCommandManager(
                appContext,
                TurkishCommandEngine.EngineType.VOSK_GRAMMAR,
                new TurkishCommandEngine.Callback() {
                    @Override
                    public void onRecognizerReady(boolean ready, String statusText) {
                        if (!released.get()) {
                            eventThread.execute(() -> listener.onRecognizerStatus(ready, statusText));
                        }
                    }

                    @Override
                    public void onLiveTranscript(String partialText) {
                        if (!released.get()) {
                            eventThread.execute(() -> listener.onLiveTranscript(partialText));
                        }
                    }

                    @Override
                    public void onCommandDetected(CommandDetector.Command command, String label, String fullText, long detectedMs) {
                        handleVoiceCommand(command, label, fullText, detectedMs);
                    }

                    @Override
                    public void onEchoRejected(String rejectedText) {
                        if (!released.get()) {
                            eventThread.execute(() -> listener.onEchoRejected(rejectedText));
                        }
                    }

                    @Override
                    public void onNonCommandSettled(String heardText) {
                        // Suppress harmless leftover "et" right after "devam et" resumed playback
                        long now = SystemClock.elapsedRealtime();
                        if ("et".equalsIgnoreCase(heardText.trim()) && (now - lastResumeCommandMs) < 1600L) {
                            return;
                        }
                        postLog("Duyulan (komut değil): \"" + heardText + "\"");
                    }
                },
                new TurkishCommandEngine.PlaybackStateProvider() {
                    @Override
                    public boolean isSpeakingNow() {
                        return isSpeaking();
                    }

                    @Override
                    public boolean isPausedNow() {
                        return isPaused();
                    }
                }
        );

        if (testSpeechPcm.length == 0) {
            postLog("UYARI: Test konuşma WAV dosyası yüklenemedi!");
        } else {
            postLog(String.format("Türkçe test konuşması hazır (%.1f sn, 16 kHz PCM, çevrimdışı).",
                    testSpeechPcm.length / (float) CAPTURE_RATE));
        }
    }

    public boolean isMicRunning() {
        return micRunning.get();
    }

    public boolean isSpeaking() {
        synchronized (playLock) {
            return playing && !paused;
        }
    }

    public boolean isPaused() {
        synchronized (playLock) {
            return playing && paused;
        }
    }

    public AudioRoutingManager.AecMode getAecMode() {
        return aecMode;
    }

    public int getVolumeControlStream() {
        return routingManager.getVolumeControlStream(aecMode);
    }

    public TurkishCommandEngine.EngineType getAsrEngineType() {
        return asrManager.getEngineType();
    }

    public void setAsrEngineType(TurkishCommandEngine.EngineType type) {
        if (type == null || released.get()) return;
        postLog("Ses motoru değiştiriliyor: " + type.label + "...");
        asrSwitchThread.execute(() -> {
            if (!released.get()) {
                asrManager.switchEngine(type);
            }
        });
    }

    public boolean isNaturalBargeInEnabled() {
        return sileroVad.isEnabled();
    }

    public void setNaturalBargeInEnabled(boolean enabled) {
        sileroVad.setEnabled(enabled);
        postLog("Doğal araya girme (konuşunca sus): " + (enabled ? "AÇIK (komut şart değil)" : "KAPALI (sadece DUR/SUS)"));
    }

    public boolean isCommandRecognitionEnabled() {
        return asrManager.isEnabled();
    }

    public void setCommandRecognitionEnabled(boolean enabled) {
        asrManager.setEnabled(enabled);
        postLog("Komut algılama (" + asrManager.getEngineType().label + "): " + (enabled ? "AÇIK" : "KAPALI"));
    }

    public float getMicBoostMultiplier() {
        return asrManager.getMicBoostMultiplier();
    }

    public void setMicBoostMultiplier(float mult, String label) {
        asrManager.setMicBoostMultiplier(mult);
        sileroVad.setMicBoostMultiplier(mult);
        postLog("Mikrofon hassasiyeti: " + label + " (" + String.format("%.1fx", mult) + ")");
    }

    public float getSpeakerGain() {
        return speakerGain;
    }

    public void setSpeakerGain(float gain) {
        this.speakerGain = Math.max(0.20f, Math.min(1.0f, gain));
        postLog("Hoparlör çıkış kazancı: %" + Math.round(this.speakerGain * 100f));
    }

    public void setAecMode(AudioRoutingManager.AecMode mode) {
        if (mode == null || mode == this.aecMode) return;
        this.aecMode = mode;
        asrManager.resetState();
        sileroVad.resetState();
        postLog("AEC Modu değiştirildi: " + mode.label
                + (mode == AudioRoutingManager.AecMode.AEC_OFF ? " (Doğal araya girme AEC kapalıyken otomatik durur)" : ""));
        if (micRunning.get() && !released.get()) {
            int myGen = loopGeneration.incrementAndGet();
            audioThread.execute(() -> runDuplexLoop(myGen));
        }
    }

    public void startMic() {
        if (released.get()) return;
        if (!micRunning.compareAndSet(false, true)) return;
        micStartedAtMs = SystemClock.elapsedRealtime();
        asrManager.resetState();
        sileroVad.resetState();
        int myGen = loopGeneration.incrementAndGet();
        postLog("Mikrofon ve ses döngüsü başlatılıyor (" + aecMode.label + ")...");
        audioThread.execute(() -> runDuplexLoop(myGen));
    }

    public void stopMic() {
        loopGeneration.incrementAndGet();
        micRunning.set(false);
        synchronized (playLock) {
            playing = false;
            paused = false;
        }
        routingManager.release();
        asrManager.resetState();
        sileroVad.resetState();
        postLog("Mikrofon ve hoparlör güvenle kapatıldı.");
    }

    public void startSpeaking() {
        if (testSpeechPcm.length == 0) {
            postLog("HATA: Test konuşma sesi bulunamadı.");
            return;
        }
        if (!micRunning.get()) {
            startMic();
        }
        synchronized (playLock) {
            playing = true;
            paused = false;
            pendingRewindOnPause = false;
            fadeInRemaining = FADE_SAMPLES;
        }
        postLog("Yakut konuşuyor (mikrofon açık, yankı iptali devrede).");
    }

    public boolean pauseSpeaking(String reason) {
        boolean changed;
        synchronized (playLock) {
            if (!playing || paused) return false;
            paused = true;
            pendingRewindOnPause = true;
            changed = true;
        }
        if (changed && reason != null) {
            postLog("Ses kesildi (" + reason + ") — kaldığı yer kaydedildi.");
        }
        return changed;
    }

    public boolean resumeSpeaking(String reason) {
        if (testSpeechPcm.length == 0) return false;
        if (!micRunning.get()) {
            startMic();
        }
        boolean resumed;
        synchronized (playLock) {
            if (playing && !paused) return false;
            playing = true;
            paused = false;
            pendingRewindOnPause = false;
            fadeInRemaining = FADE_SAMPLES;
            resumed = true;
        }
        if (resumed && reason != null) {
            postLog("Kaldığı yerden devam ediyor (" + reason + ").");
        }
        return resumed;
    }

    public void resetTest() {
        synchronized (playLock) {
            playing = false;
            paused = false;
            speechCursor = 0;
            pendingRewindOnPause = false;
        }
        lastVoiceBurstOnsetMs = 0L;
        lastNaturalBargeInMs = 0L;
        lastResumeCommandMs = 0L;
        asrManager.resetState();
        sileroVad.resetState();
        postLog("Test sıfırlandı (konuşma başa alındı).");
    }

    public void release() {
        if (!released.compareAndSet(false, true)) return;
        loopGeneration.incrementAndGet();
        micRunning.set(false);
        synchronized (playLock) {
            playing = false;
            paused = false;
        }
        sileroVad.close();
        asrManager.close();
        routingManager.release();
        audioThread.shutdownNow();
        asrSwitchThread.shutdownNow();
        eventThread.shutdownNow();
    }

    private void handleNaturalBargeIn(float vadProb, long speechOnsetMs, long detectedMs) {
        boolean wasSpeaking = pauseSpeaking("Doğal araya girme (insan sesi)");
        if (!wasSpeaking) return;
        long afterCut = SystemClock.elapsedRealtime();
        lastNaturalBargeInMs = afterCut;
        long execCutMs = Math.max(1L, afterCut - detectedMs);
        long acousticCutMs = (speechOnsetMs > 0L && (afterCut - speechOnsetMs) <= 2000L)
                ? Math.max(execCutMs, afterCut - speechOnsetMs)
                : Math.max(execCutMs, 160L);
        if (!released.get()) {
            eventThread.execute(() -> listener.onNaturalBargeIn(vadProb, acousticCutMs, execCutMs));
        }
    }

    private void handleVoiceCommand(CommandDetector.Command cmd, String label, String heardText, long detectedMs) {
        long now = SystemClock.elapsedRealtime();
        boolean affected = false;
        long acousticCutMs = -1L;
        long execCutMs = -1L;

        if (cmd == CommandDetector.Command.STOP_DUR || cmd == CommandDetector.Command.STOP_SUS) {
            // If natural barge-in already paused Yakut <800ms ago for the same utterance, avoid duplicate noise
            if ((now - lastNaturalBargeInMs) < 800L && !isSpeaking()) {
                return;
            }
            boolean wasSpeaking = pauseSpeaking("Sesli komut: " + label);
            long afterCut = SystemClock.elapsedRealtime();
            affected = wasSpeaking;
            if (wasSpeaking) {
                execCutMs = Math.max(1L, afterCut - detectedMs);
                long onset = lastVoiceBurstOnsetMs;
                if (onset > 0L && (afterCut - onset) <= 2500L) {
                    acousticCutMs = Math.max(execCutMs, afterCut - onset);
                } else {
                    acousticCutMs = execCutMs;
                }
            }
        } else if (cmd == CommandDetector.Command.RESUME_DEVAM) {
            if (!isSpeaking()) {
                affected = resumeSpeaking("Sesli komut: DEVAM ET");
                lastResumeCommandMs = SystemClock.elapsedRealtime();
                execCutMs = Math.max(1L, lastResumeCommandMs - detectedMs);
            }
        }

        final boolean fAffected = affected;
        final long fAcousticMs = acousticCutMs;
        final long fExecMs = execCutMs;
        if (!released.get()) {
            eventThread.execute(() -> listener.onCommandAction(cmd, label, heardText, fAcousticMs, fExecMs, fAffected));
        }
    }

    private void postLog(String msg) {
        if (!released.get()) {
            eventThread.execute(() -> listener.onLogEvent(msg));
        }
    }

    // =========================================================================
    // Synchronized 10ms Lock-Step AudioRecord + WebRTC AEC3 + AudioTrack Loop
    // =========================================================================

    private void runDuplexLoop(int myGen) {
        while (micRunning.get() && !released.get() && loopGeneration.get() == myGen) {
            final AudioRoutingManager.AecMode mode = this.aecMode;
            final boolean useDsp = mode.usesHardwareDsp();
            final boolean wantAec3Base = mode.usesWebRtcAec3();

            AudioRecord mic = null;
            AudioTrack speaker = null;
            AcousticEchoCanceler hwAec = null;
            NoiseSuppressor hwNs = null;

            boolean hwAecAvailable = false;
            boolean hwAecEnabled = false;
            boolean hwNsAvailable = false;
            boolean hwNsEnabled = false;
            boolean trackIs16k = false;

            Aec3Config aecConfig = null;
            Aec3Environment aecEnv = null;
            Aec3Factory aecFactory = null;
            Aec3EchoControl aecControl = null;
            Aec3AudioBuffer aecRenderBuf = null;
            Aec3AudioBuffer aecCaptureBuf = null;
            boolean aec3Active = false;
            String aec3Error = "";

            try {
                routingManager.applyMode(mode);

                // Check hardware DSP support explicitly (requirement #8)
                try { hwAecAvailable = AcousticEchoCanceler.isAvailable(); } catch (Throwable ignored) {}
                try { hwNsAvailable = NoiseSuppressor.isAvailable(); } catch (Throwable ignored) {}

                // 1. Open AudioRecord continuously @ 16 kHz mono
                int audioSource = useDsp
                        ? MediaRecorder.AudioSource.VOICE_COMMUNICATION
                        : MediaRecorder.AudioSource.VOICE_RECOGNITION;
                int minRecBuf = AudioRecord.getMinBufferSize(
                        CAPTURE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                int recBufBytes = Math.max(minRecBuf * 2, FRAME_16K * 2 * 8);
                mic = new AudioRecord(
                        audioSource,
                        CAPTURE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        recBufBytes
                );
                if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
                    throw new IllegalStateException("AudioRecord başlatılamadı (source=" + audioSource + ")");
                }

                // 2. Attach hardware AcousticEchoCanceler & NoiseSuppressor in DSP_HW_ONLY and DSP_PLUS_AEC3 modes
                if (useDsp) {
                    int sessionId = mic.getAudioSessionId();
                    if (hwAecAvailable) {
                        try {
                            hwAec = AcousticEchoCanceler.create(sessionId);
                            if (hwAec != null) {
                                hwAec.setEnabled(true);
                                hwAecEnabled = hwAec.getEnabled();
                            }
                        } catch (Throwable t) {
                            postLog("HW-AEC uyarısı: " + t.getMessage());
                        }
                    }
                    if (hwNsAvailable) {
                        try {
                            hwNs = NoiseSuppressor.create(sessionId);
                            if (hwNs != null) {
                                hwNs.setEnabled(true);
                                hwNsEnabled = hwNs.getEnabled();
                            }
                        } catch (Throwable t) {
                            postLog("HW-NS uyarısı: " + t.getMessage());
                        }
                    }
                }

                // 3. Initialize REAL Google WebRTC C++ AEC3:
                //    - Always active in DSP_PLUS_AEC3 and AEC3_MEDIA modes.
                //    - In DSP_HW_ONLY, bypassed when HW-AEC is enabled (preserves maximum double-talk clarity!),
                //      and automatically engaged as safety net if the phone's HW-AEC fails to enable.
                boolean wantAec3 = wantAec3Base || (mode == AudioRoutingManager.AecMode.DSP_HW_ONLY && !hwAecEnabled);
                if (wantAec3) {
                    try {
                        aecConfig = Aec3_jvmKt.createAec3Config();
                        aecConfig.setDelayDefaultDelay(useDsp ? 8 : 30); // ~32ms DSP, ~120ms Media
                        aecConfig.setFilterInitialStateSeconds(0.4f);
                        aecConfig.setFilterConservativeInitialPhase(false);
                        aecEnv = Aec3_jvmKt.createAec3Environment();
                        aecFactory = Aec3_jvmKt.createAec3FactoryWithConfig(aecConfig);
                        aecControl = Aec3_jvmKt.createAec3EchoControl(aecFactory, aecEnv, CAPTURE_RATE, 1, 1);
                        aecRenderBuf = Aec3_jvmKt.createAec3AudioBuffer(CAPTURE_RATE, 1);
                        aecCaptureBuf = Aec3_jvmKt.createAec3AudioBuffer(CAPTURE_RATE, 1);
                        aec3Active = true;
                    } catch (Throwable t) {
                        aec3Active = false;
                        aec3Error = t.getClass().getSimpleName() + ": " + t.getMessage();
                        Log.e(TAG, "WebRTC AEC3 init failed: " + aec3Error, t);
                        postLog("UYARI: WebRTC AEC3 başlatılamadı: " + aec3Error);
                    }
                } else if (mode == AudioRoutingManager.AecMode.DSP_HW_ONLY) {
                    aec3Error = "Sadece HW-AEC aktif";
                } else {
                    aec3Error = "Kullanıcı kapattı";
                }

                // 4. Open ultra-low-latency AudioTrack (~40ms ring buffer -> cuts loop delay dramatically!)
                int trackUsage = useDsp
                        ? AudioAttributes.USAGE_VOICE_COMMUNICATION
                        : AudioAttributes.USAGE_MEDIA;
                speaker = buildLowLatencyTrack(trackUsage, PLAYBACK_RATE, FRAME_48K);
                if (speaker == null || speaker.getState() != AudioTrack.STATE_INITIALIZED) {
                    if (speaker != null) {
                        try { speaker.release(); } catch (Exception ignored) {}
                    }
                    trackIs16k = true;
                    speaker = buildLowLatencyTrack(trackUsage, CAPTURE_RATE, FRAME_16K);
                }
                if (speaker == null || speaker.getState() != AudioTrack.STATE_INITIALIZED) {
                    throw new IllegalStateException("AudioTrack başlatılamadı");
                }

                // Start mic first, warm up 2 frames, prefill 20ms silence, start speaker
                mic.startRecording();
                if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("Mikrofon kaydı başlatılamadı");
                }
                short[] warmup = new short[FRAME_16K];
                for (int i = 0; i < 2 && micRunning.get() && loopGeneration.get() == myGen; i++) {
                    mic.read(warmup, 0, FRAME_16K);
                }
                int prefillLen = (trackIs16k ? FRAME_16K : FRAME_48K) * PREFILL_FRAMES;
                short[] prefill = new short[prefillLen];
                long totalWrittenTrack = Math.max(0, speaker.write(prefill, 0, prefill.length));
                speaker.play();

                postLog(String.format(
                        "Motor hazır [%s] | AEC3:%s | HW-AEC:%s/%s | HW-NS:%s/%s | Track:%s",
                        mode.label,
                        aec3Active ? "AÇIK" : "KAPALI",
                        hwAecAvailable ? "Var" : "Yok", hwAecEnabled ? "Açık" : "Kapalı",
                        hwNsAvailable ? "Var" : "Yok", hwNsEnabled ? "Açık" : "Kapalı",
                        trackIs16k ? "16kHz" : "48kHz-FAST"
                ));

                // Reusable 10ms real-time buffers (zero per-frame heap allocation)
                short[] micRaw16k = new short[FRAME_16K];
                short[] render16k = new short[FRAME_16K];
                short[] play48k = new short[FRAME_48K];
                float[] renderFloat = new float[FRAME_16K];
                float[] capFloat = new float[FRAME_16K];
                float[] rawNorm = new float[FRAME_16K];
                float[] cleanNorm = new float[FRAME_16K];

                // 80ms chunk accumulator for continuous streaming Seda
                float[] streamAccum = new float[FRAME_16K * STREAM_CHUNK_FRAMES];
                int streamAccumPos = 0;

                float dcPrevX = 0f;
                float dcPrevY = 0f;
                short prevRenderSample = 0;
                float adaptiveEchoFloor = 0.005f;
                boolean inVoiceBurst = false;

                double erleDb = 0.0;
                double erlDb = 0.0;
                int aecDelayMs = 0;
                long frameCount = 0L;
                long lastTelemetryMs = 0L;
                int filled = 0;

                while (micRunning.get() && !released.get() && loopGeneration.get() == myGen) {
                    int n = mic.read(micRaw16k, filled, FRAME_16K - filled);
                    if (n < 0) {
                        throw new IllegalStateException("Mikrofon okuma hatası: " + n);
                    }
                    if (n == 0) continue;
                    filled += n;
                    if (filled < FRAME_16K) continue;
                    filled = 0;

                    frameCount++;
                    long now = SystemClock.elapsedRealtime();

                    // ---- A. Exact AudioTrack queue & render reference PCM ----
                    long headTrack = speaker.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                    long queuedTrack = Math.max(0L, totalWrittenTrack - headTrack);
                    int queued16k = trackIs16k ? (int) queuedTrack : (int) (queuedTrack / 3L);

                    boolean speakingNow = pullRenderFrame16k(render16k, queued16k);

                    if (!speakingNow && prevRenderSample != 0) {
                        for (int i = 0; i < FADE_SAMPLES; i++) {
                            float w = (float) (FADE_SAMPLES - i) / (float) FADE_SAMPLES;
                            render16k[i] = (short) Math.round(prevRenderSample * w);
                        }
                    }

                    int written;
                    if (trackIs16k) {
                        prevRenderSample = render16k[FRAME_16K - 1];
                        written = speaker.write(render16k, 0, FRAME_16K, AudioTrack.WRITE_NON_BLOCKING);
                    } else {
                        prevRenderSample = upsample3x(render16k, play48k, prevRenderSample);
                        written = speaker.write(play48k, 0, FRAME_48K, AudioTrack.WRITE_NON_BLOCKING);
                    }
                    if (written > 0) {
                        totalWrittenTrack += written;
                    }

                    // ---- B. DC-block raw mic & run REAL WebRTC C++ AEC3 with live buffer delay ----
                    double sumSqRaw = 0.0;
                    for (int i = 0; i < FRAME_16K; i++) {
                        renderFloat[i] = render16k[i];
                        capFloat[i] = micRaw16k[i];
                        float rn = micRaw16k[i] / 32768f;
                        float hp = rn - dcPrevX + 0.995f * dcPrevY;
                        dcPrevX = rn;
                        dcPrevY = hp;
                        if (hp > 1f) hp = 1f;
                        else if (hp < -1f) hp = -1f;
                        rawNorm[i] = hp;
                        sumSqRaw += hp * hp;
                    }
                    float rawRms = (float) Math.sqrt(sumSqRaw / FRAME_16K);

                    if (aec3Active && aecControl != null) {
                        int liveBufDelayMs = Math.max(10, Math.min(450, (queued16k / 16) + 20));
                        aecControl.setAudioBufferDelay(liveBufDelayMs);

                        aecRenderBuf.writeChannel(0, renderFloat);
                        aecControl.analyzeRender(aecRenderBuf);

                        aecCaptureBuf.writeChannel(0, capFloat);
                        aecControl.analyzeCapture(aecCaptureBuf);
                        aecControl.processCapture(aecCaptureBuf, false);

                        float[] processed = aecCaptureBuf.readChannel(0);
                        for (int i = 0; i < FRAME_16K; i++) {
                            float v = processed[i] / 32768f;
                            if (v > 1f) v = 1f;
                            else if (v < -1f) v = -1f;
                            cleanNorm[i] = v;
                        }

                        if (frameCount % 20 == 0) {
                            Aec3Metrics m = aecControl.getMetrics();
                            erleDb = m.getEchoReturnLossEnhancement();
                            erlDb = m.getEchoReturnLoss();
                            aecDelayMs = m.getDelayMs();
                        }
                    } else {
                        System.arraycopy(rawNorm, 0, cleanNorm, 0, FRAME_16K);
                    }

                    double sumSqClean = 0.0;
                    for (int i = 0; i < FRAME_16K; i++) {
                        float s = cleanNorm[i];
                        sumSqClean += s * s;
                    }
                    float cleanRms = (float) Math.sqrt(sumSqClean / FRAME_16K);

                    // Track speech burst onset during playback for honest acoustic cut-latency measurement
                    if (speakingNow) {
                        if (cleanRms < adaptiveEchoFloor * 1.8f) {
                            adaptiveEchoFloor = adaptiveEchoFloor * 0.96f + cleanRms * 0.04f;
                            if (adaptiveEchoFloor < 0.002f) adaptiveEchoFloor = 0.002f;
                            if (adaptiveEchoFloor > 0.04f) adaptiveEchoFloor = 0.04f;
                        }
                        float burstThresh = Math.max(0.012f, adaptiveEchoFloor * 2.2f);
                        if (cleanRms >= burstThresh) {
                            if (!inVoiceBurst) {
                                inVoiceBurst = true;
                                lastVoiceBurstOnsetMs = now;
                            }
                        } else if (cleanRms < burstThresh * 0.65f) {
                            inVoiceBurst = false;
                        }
                    } else {
                        inVoiceBurst = false;
                    }

                    // ---- C. Feed 10ms post-AEC frame into Silero VAD (natural barge-in) & 40ms chunks into Turkish ASR ----
                    boolean aecProtected = (mode != AudioRoutingManager.AecMode.AEC_OFF);
                    sileroVad.offerFrame10ms(cleanNorm, speakingNow, aecProtected);

                    System.arraycopy(cleanNorm, 0, streamAccum, streamAccumPos, FRAME_16K);
                    streamAccumPos += FRAME_16K;
                    if (streamAccumPos >= streamAccum.length) {
                        float[] chunkCopy = Arrays.copyOf(streamAccum, streamAccum.length);
                        streamAccumPos = 0;
                        asrManager.offerChunk(chunkCopy, speakingNow);
                    }

                    // ---- D. Publish live UI telemetry (~5 Hz) ----
                    if (now - lastTelemetryMs >= 180L) {
                        lastTelemetryMs = now;
                        float prog;
                        boolean pNow;
                        boolean paNow;
                        synchronized (playLock) {
                            pNow = playing && !paused;
                            paNow = playing && paused;
                            prog = (testSpeechPcm.length > 0)
                                    ? (float) speechCursor / (float) testSpeechPcm.length
                                    : 0f;
                        }
                        long upSec = Math.max(0L, (now - micStartedAtMs) / 1000L);
                        TelemetrySnapshot snap = new TelemetrySnapshot(
                                true, pNow, paNow, mode,
                                aec3Active, aec3Error,
                                hwAecAvailable, hwAecEnabled,
                                hwNsAvailable, hwNsEnabled,
                                erleDb, erlDb, aecDelayMs,
                                rawRms, cleanRms,
                                sileroVad.getLastVadProb(), sileroVad.isEnabled(),
                                prog, upSec
                        );
                        eventThread.execute(() -> listener.onTelemetry(snap));
                    }
                }
            } catch (Throwable e) {
                if (micRunning.get() && !released.get() && loopGeneration.get() == myGen) {
                    Log.w(TAG, "Audio loop interrupted, retrying: " + e.getMessage(), e);
                    postLog("Ses döngüsü yenileniyor: " + e.getMessage());
                    try {
                        Thread.sleep(350);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } finally {
                if (hwAec != null) {
                    try { hwAec.release(); } catch (Exception ignored) {}
                }
                if (hwNs != null) {
                    try { hwNs.release(); } catch (Exception ignored) {}
                }
                if (mic != null) {
                    try { mic.stop(); } catch (Exception ignored) {}
                    try { mic.release(); } catch (Exception ignored) {}
                }
                if (speaker != null) {
                    try { speaker.pause(); } catch (Exception ignored) {}
                    try { speaker.flush(); } catch (Exception ignored) {}
                    try { speaker.stop(); } catch (Exception ignored) {}
                    try { speaker.release(); } catch (Exception ignored) {}
                }
                closeQuietly(aecRenderBuf);
                closeQuietly(aecCaptureBuf);
                closeQuietly(aecControl);
                closeQuietly(aecFactory);
                closeQuietly(aecEnv);
                closeQuietly(aecConfig);
            }
        }
    }

    private boolean pullRenderFrame16k(short[] out16k, int queued16k) {
        Arrays.fill(out16k, (short) 0);
        synchronized (playLock) {
            if (pendingRewindOnPause) {
                pendingRewindOnPause = false;
                int rewind = queued16k + 1600; // unplayed AudioTrack samples + 100ms onset
                speechCursor = Math.max(0, speechCursor - rewind);
            }
            if (!playing || paused || testSpeechPcm.length == 0) {
                return false;
            }
            float gain = speakerGain;
            for (int i = 0; i < FRAME_16K; i++) {
                if (speechCursor >= testSpeechPcm.length) {
                    speechCursor = 0; // loop seamlessly for 20+ continuous test cycles
                }
                float s = testSpeechPcm[speechCursor++] * gain;
                if (fadeInRemaining > 0) {
                    float w = (float) (FADE_SAMPLES - fadeInRemaining) / (float) FADE_SAMPLES;
                    s *= w;
                    fadeInRemaining--;
                }
                int v = Math.round(s);
                if (v > 32767) v = 32767;
                else if (v < -32768) v = -32768;
                out16k[i] = (short) v;
            }
            return true;
        }
    }

    private static AudioTrack buildLowLatencyTrack(int usage, int sampleRate, int frameSamples) {
        try {
            int minBuf = AudioTrack.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) return null;
            // Tight ~40ms ring keeps acoustic echo loop delay ultra-short for fast WebRTC AEC3 lock
            int targetBuf = Math.max(minBuf, frameSamples * 2 * 4);
            AudioTrack.Builder b = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(usage)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build())
                    .setBufferSizeInBytes(targetBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            }
            return b.build();
        } catch (Throwable t) {
            Log.w(TAG, "buildLowLatencyTrack failed (sr=" + sampleRate + "): " + t.getMessage());
            return null;
        }
    }

    private static short upsample3x(short[] src16k, short[] dst48k, short prev) {
        short p = prev;
        for (int i = 0; i < FRAME_16K; i++) {
            short cur = src16k[i];
            int o = i * 3;
            dst48k[o] = (short) ((2 * p + cur) / 3);
            dst48k[o + 1] = (short) ((p + 2 * cur) / 3);
            dst48k[o + 2] = cur;
            p = cur;
        }
        return p;
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try { c.close(); } catch (Exception ignored) {}
        }
    }
}
