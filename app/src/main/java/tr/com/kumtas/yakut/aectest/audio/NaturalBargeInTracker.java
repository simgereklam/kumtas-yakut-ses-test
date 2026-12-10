package tr.com.kumtas.yakut.aectest.audio;

/**
 * Pure-Java deterministic state machine for Natural Voice Barge-In ("Konuşunca Anında Sus").
 *
 * Uses neural human-voice probabilities from Silero VAD (32 ms / 512-sample frames) combined with
 * post-AEC RMS gating so:
 * - Zero loudspeaker echo false-triggers (in DSP HW-AEC, echo is ~0.000 RMS and VAD ~0.00).
 * - Short clicks, taps, and coughs (1-2 frames) are rejected.
 * - Any real human speech (ANY Turkish word — no magic keyword required!) lasting ~160-192 ms
 *   immediately interrupts Yakut (~4x faster than waiting for full keyword ASR decoding!).
 * - Includes a 350 ms post-resume grace period so the tail of "devam et" never re-pauses playback.
 */
public final class NaturalBargeInTracker {
    public static final float DEFAULT_PROB_THRESHOLD = 0.55f;
    public static final float DEFAULT_MIN_CLEAN_RMS = 0.0025f;
    public static final int REQUIRED_SPEECH_FRAMES = 5;    // 5 * 32ms = 160 ms continuous speech
    public static final int WINDOW_HISTORY_SIZE = 7;       // or 6 of last 7 frames (192 ms) with 1-frame dip tolerance
    public static final int REQUIRED_IN_WINDOW = 6;
    public static final long RESUME_GRACE_MS = 380L;       // ignores tail of "devam et" right after resuming
    public static final long COOLDOWN_MS = 500L;

    public static final class Decision {
        public final boolean triggered;
        public final float vadProb;
        public final long speechOnsetMs;

        public Decision(boolean triggered, float vadProb, long speechOnsetMs) {
            this.triggered = triggered;
            this.vadProb = vadProb;
            this.speechOnsetMs = speechOnsetMs;
        }
    }

    private final float probThreshold;
    private final float minCleanRms;

    private final boolean[] history = new boolean[WINDOW_HISTORY_SIZE];
    private int historyIdx = 0;
    private int historyCount = 0;
    private int consecutiveSpeech = 0;
    private long speechStartMs = 0L;
    private long playbackStartedAtMs = 0L;
    private boolean wasSpeaking = false;
    private long lastTriggerMs = 0L;

    public NaturalBargeInTracker() {
        this(DEFAULT_PROB_THRESHOLD, DEFAULT_MIN_CLEAN_RMS);
    }

    public NaturalBargeInTracker(float probThreshold, float minCleanRms) {
        this.probThreshold = probThreshold;
        this.minCleanRms = minCleanRms;
    }

    public synchronized void reset() {
        clearSpeechWindow();
        wasSpeaking = false;
        playbackStartedAtMs = 0L;
        lastTriggerMs = 0L;
    }

    private void clearSpeechWindow() {
        for (int i = 0; i < history.length; i++) {
            history[i] = false;
        }
        historyIdx = 0;
        historyCount = 0;
        consecutiveSpeech = 0;
        speechStartMs = 0L;
    }

    /**
     * Evaluates one 32 ms Silero VAD frame.
     *
     * @param vadProb       Silero VAD human-speech probability in [0, 1]
     * @param cleanRms      post-AEC microphone RMS in [0, 1]
     * @param isSpeakingNow true if Yakut is currently playing audio
     * @param aecProtected  true if hardware/software AEC is active (disabled in AEC_OFF comparison mode)
     * @param nowMs         monotonic timestamp in ms
     */
    public synchronized Decision evaluateFrame(
            float vadProb,
            float cleanRms,
            boolean isSpeakingNow,
            boolean aecProtected,
            long nowMs
    ) {
        if (!isSpeakingNow || !aecProtected) {
            wasSpeaking = false;
            clearSpeechWindow();
            return new Decision(false, vadProb, 0L);
        }

        if (!wasSpeaking) {
            wasSpeaking = true;
            playbackStartedAtMs = nowMs;
            clearSpeechWindow();
            return new Decision(false, vadProb, 0L);
        }

        // Grace period right after Yakut starts/resumes (lets user finish saying "devam et")
        if ((nowMs - playbackStartedAtMs) < RESUME_GRACE_MS) {
            clearSpeechWindow();
            return new Decision(false, vadProb, 0L);
        }

        if ((nowMs - lastTriggerMs) < COOLDOWN_MS) {
            return new Decision(false, vadProb, 0L);
        }

        boolean isHumanVoice = (vadProb >= probThreshold) && (cleanRms >= minCleanRms);

        history[historyIdx] = isHumanVoice;
        historyIdx = (historyIdx + 1) % WINDOW_HISTORY_SIZE;
        if (historyCount < WINDOW_HISTORY_SIZE) {
            historyCount++;
        }

        if (isHumanVoice) {
            if (consecutiveSpeech == 0 && speechStartMs == 0L) {
                speechStartMs = Math.max(playbackStartedAtMs, nowMs - 32L);
            }
            consecutiveSpeech++;
        } else {
            consecutiveSpeech = 0;
        }

        int hitsInWindow = 0;
        for (int i = 0; i < historyCount; i++) {
            if (history[i]) hitsInWindow++;
        }
        if (hitsInWindow == 0) {
            speechStartMs = 0L;
        }

        boolean fire = (consecutiveSpeech >= REQUIRED_SPEECH_FRAMES)
                || (historyCount >= WINDOW_HISTORY_SIZE && hitsInWindow >= REQUIRED_IN_WINDOW && isHumanVoice);

        if (fire) {
            long onset = (speechStartMs > 0L) ? speechStartMs : Math.max(0L, nowMs - 160L);
            lastTriggerMs = nowMs;
            clearSpeechWindow();
            return new Decision(true, vadProb, onset);
        }

        return new Decision(false, vadProb, speechStartMs);
    }
}
