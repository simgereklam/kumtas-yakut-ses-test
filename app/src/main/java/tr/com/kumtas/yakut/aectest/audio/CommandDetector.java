package tr.com.kumtas.yakut.aectest.audio;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Deterministic Turkish voice command detector for continuous streaming ASR ("dur", "sus", "devam et").
 *
 * Designed for 20+ consecutive barge-in cycles:
 * - Separates STOP_DUR, STOP_SUS, and RESUME_DEVAM cleanly for independent test tracking.
 * - Debounces duplicate fires of the same action (450ms) while allowing 0ms turnaround between
 *   alternating STOP <-> RESUME commands.
 * - Filters out accidental self-echo transcripts matching the bundled Turkish test speech.
 */
public final class CommandDetector {
    private static final Locale TR = new Locale("tr", "TR");

    public enum Command {
        NONE,
        STOP_DUR,
        STOP_SUS,
        RESUME_DEVAM
    }

    public static final class DetectionResult {
        public final Command command;
        public final String matchedPhrase;
        public final boolean rejectedAsEcho;

        public DetectionResult(Command command, String matchedPhrase, boolean rejectedAsEcho) {
            this.command = command;
            this.matchedPhrase = matchedPhrase;
            this.rejectedAsEcho = rejectedAsEcho;
        }
    }

    private static final Set<String> DUR_TOKENS = new HashSet<>(Arrays.asList(
            "dur", "durdur", "durun", "durur", "durdu", "dursun", "duru", "bekle"
    ));

    private static final Set<String> SUS_TOKENS = new HashSet<>(Arrays.asList(
            "sus", "süs", "sustur", "susun", "sussun", "sessiz"
    ));

    private static final Set<String> DEVAM_SINGLE = new HashSet<>(Arrays.asList(
            "devam", "devamet", "sürdür"
    ));

    private static final Set<String> ECHO_VOCAB = buildVocab(TestSpeechLoader.TEST_SPEECH_TEXT);

    private static final long SAME_ACTION_DEBOUNCE_MS = 450L;

    private Command lastCommand = Command.NONE;
    private long lastCommandMs = 0L;

    public synchronized void reset() {
        lastCommand = Command.NONE;
        lastCommandMs = 0L;
    }

    public static String normalizeTurkish(String raw) {
        if (raw == null) return "";
        String s = raw.toLowerCase(TR).trim();
        s = s.replaceAll("[^a-zçğıöşü0-9\\s]", " ");
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }

    /**
     * Evaluates a live streaming transcript chunk and returns any triggered command.
     *
     * @param rawTranscript live transcript from Seda streaming recognizer
     * @param isSpeakingNow true if Yakut AudioTrack is currently speaking
     * @param isPausedNow   true if Yakut playback is paused waiting for "devam et"
     * @param nowMs         monotonic timestamp in ms
     */
    public synchronized DetectionResult evaluate(
            String rawTranscript,
            boolean isSpeakingNow,
            boolean isPausedNow,
            long nowMs
    ) {
        String norm = normalizeTurkish(rawTranscript);
        if (norm.isEmpty()) {
            return new DetectionResult(Command.NONE, "", false);
        }

        String[] tokens = norm.split(" ");
        if (tokens.length == 0) {
            return new DetectionResult(Command.NONE, "", false);
        }

        // Check tail tokens (last 1-3 words of live streaming buffer) for instant command match
        Command candidate = matchTailCommand(tokens);
        if (candidate == Command.NONE) {
            // Check whether this non-command text looks like leaked loudspeaker echo (useful telemetry!)
            boolean echoLike = isSpeakingNow && looksLikeTestSpeechEcho(tokens);
            return new DetectionResult(Command.NONE, "", echoLike);
        }

        // While speaking: ONLY allow STOP_DUR / STOP_SUS (never let stray noise fire RESUME while already playing!)
        if (isSpeakingNow && candidate == Command.RESUME_DEVAM) {
            return new DetectionResult(Command.NONE, "", false);
        }

        // Reject if long echo sentence merely happened to produce a noisy fragment
        if (isSpeakingNow && tokens.length >= 4 && looksLikeTestSpeechEcho(tokens)) {
            return new DetectionResult(Command.NONE, "", true);
        }

        // Debounce repeated same action within 450ms, while allowing instant STOP <-> RESUME alternation!
        if (candidate == lastCommand && (nowMs - lastCommandMs) < SAME_ACTION_DEBOUNCE_MS) {
            return new DetectionResult(Command.NONE, "", false);
        }

        lastCommand = candidate;
        lastCommandMs = nowMs;

        String label;
        switch (candidate) {
            case STOP_DUR:
                label = "DUR";
                break;
            case STOP_SUS:
                label = "SUS";
                break;
            case RESUME_DEVAM:
                label = "DEVAM ET";
                break;
            default:
                label = "";
                break;
        }
        return new DetectionResult(candidate, label, false);
    }

    private static Command matchTailCommand(String[] tokens) {
        int n = tokens.length;
        String last = tokens[n - 1];
        String prev = (n >= 2) ? tokens[n - 2] : "";

        // 2-word exact "devam et" / "devam ed"
        if (prev.equals("devam") && (last.equals("et") || last.equals("ed") || last.equals("edi") || last.equals("edelim"))) {
            return Command.RESUME_DEVAM;
        }
        if (DEVAM_SINGLE.contains(last)) {
            return Command.RESUME_DEVAM;
        }
        if (SUS_TOKENS.contains(last)) {
            return Command.STOP_SUS;
        }
        if (DUR_TOKENS.contains(last)) {
            return Command.STOP_DUR;
        }
        // Also catch immediate 2-word tail like "dur yakut" or "sus artık"
        if (n >= 2) {
            if (SUS_TOKENS.contains(prev) && !ECHO_VOCAB.contains(last)) {
                return Command.STOP_SUS;
            }
            if (DUR_TOKENS.contains(prev) && !ECHO_VOCAB.contains(last)) {
                return Command.STOP_DUR;
            }
        }
        return Command.NONE;
    }

    public static boolean looksLikeTestSpeechEcho(String[] tokens) {
        if (tokens == null || tokens.length == 0) return false;
        int hits = 0;
        for (String t : tokens) {
            if (t.length() >= 3 && ECHO_VOCAB.contains(t)) {
                hits++;
            }
        }
        return hits >= 2 || (tokens.length == 1 && hits == 1 && tokens[0].length() >= 5);
    }

    private static Set<String> buildVocab(String text) {
        Set<String> set = new HashSet<>();
        String norm = normalizeTurkish(text);
        if (!norm.isEmpty()) {
            set.addAll(Arrays.asList(norm.split(" ")));
        }
        return set;
    }
}
