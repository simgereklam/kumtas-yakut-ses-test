package tr.com.kumtas.yakut.aectest.audio;

/**
 * Peak-safe, zero-clipping adaptive audio conditioner for post-AEC Turkish voice recognition.
 *
 * Fixes the v1.1 square-wave clipping bug where high smoothedGain carried over from a quiet
 * consonant frame into the next vowel frame, distorting "dur" into "bu"/"zor"/"top" and
 * "sus" into "tuz".
 *
 * Guarantees:
 * - Never hard-clips output samples into square waves (strict per-chunk peak ceiling <= 0.82f).
 * - Never hard-zeroes quiet onset consonants (/d/ in "dur", /s/ in "sus").
 * - Gently lifts quiet post-AEC double-talk speech toward 0.16 RMS for crisp Vosk & Seda 66M decoding.
 */
public final class AudioConditioner {
    private static final float SILENCE_RMS_FLOOR = 0.00035f;
    private static final float SILENCE_PEAK_FLOOR = 0.0010f;
    private static final float TARGET_RMS = 0.16f;
    private static final float PEAK_CEILING = 0.82f;
    private static final float ABSOLUTE_MAX_GAIN = 24.0f;

    private float smoothedGain = 3.0f;

    public void reset() {
        smoothedGain = 3.0f;
    }

    public float getSmoothedGain() {
        return smoothedGain;
    }

    /**
     * Conditions a 16 kHz mono float[-1, 1] post-AEC chunk without ever clipping peaks.
     *
     * @param in             input samples in [-1, 1]
     * @param duringPlayback true when loudspeaker playback is active (HW-AEC may lower mic level)
     * @param boostMult      user boost multiplier (1.0 = Normal, 1.5 = Yüksek, 2.2 = Maks)
     * @return newly allocated conditioned float[] chunk with |sample| <= 0.85f
     */
    public float[] process(float[] in, boolean duringPlayback, float boostMult) {
        if (in == null || in.length == 0) {
            return new float[0];
        }
        double sumSq = 0.0;
        float peak = 0f;
        for (float v : in) {
            sumSq += (double) v * (double) v;
            float a = Math.abs(v);
            if (a > peak) peak = a;
        }
        float rms = (float) Math.sqrt(sumSq / in.length);
        float[] out = new float[in.length];

        // Gentle attenuation on digital silence — never hard-zero so soft /d/ and /s/ onsets survive
        if (rms < SILENCE_RMS_FLOOR && peak < SILENCE_PEAK_FLOOR) {
            smoothedGain = smoothedGain * 0.90f + 2.0f * 0.10f;
            for (int i = 0; i < in.length; i++) {
                out[i] = in[i] * 0.35f;
            }
            return out;
        }

        float safeBoost = Math.max(0.6f, Math.min(2.5f, boostMult));
        float maxGain = Math.min(ABSOLUTE_MAX_GAIN, (duringPlayback ? 14.0f : 9.0f) * safeBoost);
        float maxSafeGainForChunk = PEAK_CEILING / Math.max(peak, 1e-4f);
        float desiredGain = Math.min(maxGain, Math.min(maxSafeGainForChunk, TARGET_RMS / Math.max(rms, 1e-4f)));
        if (desiredGain < 1.0f) {
            desiredGain = Math.min(1.0f, maxSafeGainForChunk);
        }

        // Fast attack (65%) for immediate lift on "dur"/"sus", smooth release (45%)
        if (desiredGain > smoothedGain) {
            smoothedGain = smoothedGain * 0.35f + desiredGain * 0.65f;
        } else {
            smoothedGain = smoothedGain * 0.55f + desiredGain * 0.45f;
        }

        // CRITICAL: Enforce strict per-chunk peak ceiling BEFORE multiplying!
        // Even if smoothedGain was high on the previous frame, a loud vowel frame can NEVER clip.
        float appliedGain = Math.min(smoothedGain, maxSafeGainForChunk);
        if (appliedGain < smoothedGain) {
            // Pull envelope down immediately so subsequent frames track the real speech peak
            smoothedGain = appliedGain;
        }

        for (int i = 0; i < in.length; i++) {
            float v = in[i] * appliedGain;
            if (v > 0.90f) v = 0.90f;
            else if (v < -0.90f) v = -0.90f;
            out[i] = v;
        }
        return out;
    }

    /**
     * Converts normalized float[-1, 1] audio to 16-bit signed PCM shorts (for Vosk KaldiRecognizer).
     */
    public static short[] floatToPcm16(float[] in) {
        if (in == null || in.length == 0) {
            return new short[0];
        }
        short[] out = new short[in.length];
        for (int i = 0; i < in.length; i++) {
            float s = in[i] * 32767.0f;
            if (s > 32767.0f) s = 32767.0f;
            else if (s < -32768.0f) s = -32768.0f;
            out[i] = (short) Math.round(s);
        }
        return out;
    }
}
