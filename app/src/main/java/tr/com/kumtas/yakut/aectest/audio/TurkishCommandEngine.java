package tr.com.kumtas.yakut.aectest.audio;

/**
 * Common interface for selectable 100% offline Turkish streaming command recognition engines.
 */
public interface TurkishCommandEngine extends AutoCloseable {

    enum EngineType {
        VOSK_GRAMMAR("Vosk TR (Kapalı)"),
        SEDA_V02_FULL("Seda 66M (FULL)");

        public final String label;

        EngineType(String label) {
            this.label = label;
        }
    }

    interface Callback {
        void onRecognizerReady(boolean ready, String statusText);
        void onLiveTranscript(String partialText);
        void onCommandDetected(CommandDetector.Command command, String label, String fullText, long detectedMs);
        void onEchoRejected(String rejectedText);
        void onNonCommandSettled(String heardText);
    }

    interface PlaybackStateProvider {
        boolean isSpeakingNow();
        boolean isPausedNow();
    }

    EngineType getEngineType();
    boolean isReady();
    String getStatus();
    boolean isEnabled();
    void setEnabled(boolean enabled);
    float getMicBoostMultiplier();
    void setMicBoostMultiplier(float mult);
    void resetState();
    void offerChunk(float[] samples16k, boolean duringPlayback);

    @Override
    void close();
}
