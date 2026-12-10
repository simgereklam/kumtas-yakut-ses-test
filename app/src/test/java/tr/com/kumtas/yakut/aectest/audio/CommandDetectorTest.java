package tr.com.kumtas.yakut.aectest.audio;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests verifying 20x consecutive "dur" / "devam et" cycles, separate "sus" detection,
 * loudspeaker echo rejection, and WAV PCM16 parsing.
 */
public class CommandDetectorTest {

    @Test
    public void twentyConsecutiveDurAndDevamEtCyclesNeverStall() {
        CommandDetector detector = new CommandDetector();
        long t = 1000L;
        for (int cycle = 1; cycle <= 25; cycle++) {
            // While Yakut is speaking, user says "dur"
            CommandDetector.DetectionResult stop = detector.evaluate("dur", true, false, t);
            assertEquals("Cycle " + cycle + " DUR failed", CommandDetector.Command.STOP_DUR, stop.command);
            assertEquals("DUR", stop.matchedPhrase);

            // Immediately (even 100ms later!) while paused, user says "devam et"
            t += 100L;
            CommandDetector.DetectionResult resume = detector.evaluate("devam et", false, true, t);
            assertEquals("Cycle " + cycle + " DEVAM ET failed", CommandDetector.Command.RESUME_DEVAM, resume.command);
            assertEquals("DEVAM ET", resume.matchedPhrase);

            t += 400L;
        }
    }

    @Test
    public void separateSusCommandStopsPlayback() {
        CommandDetector detector = new CommandDetector();
        CommandDetector.DetectionResult r1 = detector.evaluate("sus", true, false, 1000L);
        assertEquals(CommandDetector.Command.STOP_SUS, r1.command);
        assertEquals("SUS", r1.matchedPhrase);

        CommandDetector.DetectionResult r2 = detector.evaluate("süs", true, false, 1600L);
        assertEquals(CommandDetector.Command.STOP_SUS, r2.command);

        CommandDetector.DetectionResult r3 = detector.evaluate("sustur", true, false, 2200L);
        assertEquals(CommandDetector.Command.STOP_SUS, r3.command);
    }

    @Test
    public void loudspeakerTestSpeechEchoIsRejectedAndNeverTriggersCommand() {
        CommandDetector detector = new CommandDetector();
        String[] echoSnippets = {
                "Merhaba ben Kumtaş İnşaat sesli asistanınız Yakut",
                "Şu anda mikrofon ve yankı engelleme sistemini birlikte test ediyoruz",
                "Kentsel dönüşüm projelerimizde sağlam mühendislik ilkeleri",
                "Bahçelievler Bakırköy Bağcılar Avcılar",
                "Konforlu ferah depreme dayanıklı binalar"
        };
        long t = 5000L;
        for (String s : echoSnippets) {
            CommandDetector.DetectionResult res = detector.evaluate(s, true, false, t);
            assertEquals("Echo should never fire command: " + s, CommandDetector.Command.NONE, res.command);
            assertTrue("Echo should be flagged as echo: " + s, res.rejectedAsEcho);
            t += 500L;
        }
    }

    @Test
    public void testSpeechTextContainsZeroForbiddenCommands() {
        String norm = CommandDetector.normalizeTurkish(TestSpeechLoader.TEST_SPEECH_TEXT);
        assertFalse(norm.contains("dur"));
        assertFalse(norm.contains("sus"));
        assertFalse(norm.contains("devam"));
    }

    @Test
    public void resumeIsIgnoredWhileAlreadySpeaking() {
        CommandDetector detector = new CommandDetector();
        CommandDetector.DetectionResult res = detector.evaluate("devam et", true, false, 1000L);
        assertEquals(CommandDetector.Command.NONE, res.command);
    }

    @Test
    public void parsesStandardWavPcm16HeaderCleanly() {
        byte[] wav = new byte[44 + 6];
        wav[0] = 'R'; wav[1] = 'I'; wav[2] = 'F'; wav[3] = 'F';
        wav[8] = 'W'; wav[9] = 'A'; wav[10] = 'V'; wav[11] = 'E';
        wav[12] = 'f'; wav[13] = 'm'; wav[14] = 't'; wav[15] = ' ';
        wav[16] = 16; // fmt chunk size = 16 -> ends at 36
        wav[36] = 'd'; wav[37] = 'a'; wav[38] = 't'; wav[39] = 'a';
        wav[40] = 6; // 3 samples = 6 bytes
        // Sample 0 = 1000 (0x03E8), Sample 1 = -1000 (0xFC18), Sample 2 = 0
        wav[44] = (byte) 0xE8; wav[45] = (byte) 0x03;
        wav[46] = (byte) 0x18; wav[47] = (byte) 0xFC;
        wav[48] = 0; wav[49] = 0;

        short[] pcm = TestSpeechLoader.parseWavPcm16(wav);
        assertEquals(3, pcm.length);
        assertEquals(1000, pcm[0]);
        assertEquals(-1000, pcm[1]);
        assertEquals(0, pcm[2]);
    }

    @Test
    public void audioConditionerNeverClipsQuietToLoudTransition() {
        AudioConditioner cond = new AudioConditioner();
        // 1. Feed quiet onset consonant frame (/d/ at 0.005 amplitude) -> raises smoothedGain
        float[] quietFrame = new float[640];
        for (int i = 0; i < quietFrame.length; i++) {
            quietFrame[i] = (i % 2 == 0) ? 0.005f : -0.005f;
        }
        float[] outQuiet = cond.process(quietFrame, true, 2.2f);
        float maxQuiet = 0f;
        for (float v : outQuiet) maxQuiet = Math.max(maxQuiet, Math.abs(v));
        assertTrue("Quiet consonant should be lifted cleanly", maxQuiet > 0.03f && maxQuiet <= 0.85f);

        // 2. Immediately follow with strong vowel frame (/u/ at 0.25 amplitude) -> MUST NOT CLIP!
        float[] loudVowel = new float[640];
        for (int i = 0; i < loudVowel.length; i++) {
            loudVowel[i] = (float) (0.25 * Math.sin(2.0 * Math.PI * i / 32.0));
        }
        float[] outLoud = cond.process(loudVowel, true, 2.2f);
        float maxLoud = 0f;
        for (float v : outLoud) maxLoud = Math.max(maxLoud, Math.abs(v));
        assertTrue("Loud vowel after quiet consonant must NEVER clip (got " + maxLoud + ")", maxLoud <= 0.85f);

        // 3. Verify PCM16 conversion bounds
        short[] pcm16 = AudioConditioner.floatToPcm16(outLoud);
        assertEquals(640, pcm16.length);
        int maxAbsPcm = 0;
        for (short s : pcm16) maxAbsPcm = Math.max(maxAbsPcm, Math.abs((int) s));
        assertTrue("PCM16 peak should stay below full-scale clipping", maxAbsPcm <= 28500 && maxAbsPcm > 5000);
    }

    @Test
    public void voskJsonExtractorAndUnkSanitizerWorkForTurkishCommands() {
        assertEquals("dur", VoskGrammarRecognizer.sanitizeVoskText(
                VoskGrammarRecognizer.extractJsonField("{\n  \"partial\" : \"dur\"\n}", "partial")));
        assertEquals("devam et", VoskGrammarRecognizer.sanitizeVoskText(
                VoskGrammarRecognizer.extractJsonField("{\n  \"text\" : \"[unk] devam et [unk]\"\n}", "text")));
        assertEquals("", VoskGrammarRecognizer.sanitizeVoskText(
                VoskGrammarRecognizer.extractJsonField("{\"partial\": \"[unk]\"}", "partial")));
        assertEquals("süs", VoskGrammarRecognizer.sanitizeVoskText(
                VoskGrammarRecognizer.extractJsonField("{\"text\": \"s\\u00fcs\"}", "text")));
    }

    @Test
    public void naturalBargeInRejectsSilenceClicksAndGraceWindowThenTriggers20Cycles() {
        NaturalBargeInTracker tracker = new NaturalBargeInTracker();
        long t = 1000L;

        // Start speaking at t=1000
        assertFalse(tracker.evaluateFrame(0.0f, 0.0f, true, true, t).triggered);

        // During 380ms post-resume grace window, even strong voice ("devam et" tail) must NOT interrupt
        for (int i = 1; i <= 10; i++) {
            t += 32L;
            assertFalse("Grace window must ignore speech tail",
                    tracker.evaluateFrame(0.95f, 0.08f, true, true, t).triggered);
        }

        // Advance past grace window (t > 1380)
        t = 1500L;
        // 100 frames of 0.000 HW-AEC echo -> ZERO false triggers!
        for (int i = 0; i < 100; i++) {
            assertFalse(tracker.evaluateFrame(0.02f, 0.0004f, true, true, t).triggered);
            t += 32L;
        }

        // Short 2-frame click/cough -> rejected!
        assertFalse(tracker.evaluateFrame(0.85f, 0.05f, true, true, t).triggered); t += 32L;
        assertFalse(tracker.evaluateFrame(0.85f, 0.05f, true, true, t).triggered); t += 32L;
        assertFalse(tracker.evaluateFrame(0.05f, 0.001f, true, true, t).triggered); t += 32L;

        // Disarmed when AEC is OFF (AEC_OFF comparison mode)
        for (int i = 0; i < 8; i++) {
            assertFalse(tracker.evaluateFrame(0.95f, 0.12f, true, false, t).triggered);
            t += 32L;
        }

        // 20 consecutive natural barge-in cycles (any human speech cuts in 5 frames = 160 ms!)
        for (int cycle = 1; cycle <= 20; cycle++) {
            // Start speaking, pass 380ms grace
            tracker.evaluateFrame(0f, 0f, false, true, t); t += 100L;
            tracker.evaluateFrame(0f, 0f, true, true, t); t += 420L;

            boolean fired = false;
            for (int f = 1; f <= 5; f++) {
                NaturalBargeInTracker.Decision d = tracker.evaluateFrame(0.88f, 0.04f, true, true, t);
                if (f < 5) assertFalse("Should wait for 5 frames on cycle " + cycle, d.triggered);
                else fired = d.triggered;
                t += 32L;
            }
            assertTrue("Cycle " + cycle + " natural barge-in must fire on frame 5", fired);
        }
    }
}
