package tr.com.kumtas.yakut.aectest.audio;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * Loads the bundled 16 kHz mono 16-bit PCM Turkish test speech WAV directly from APK assets.
 * Zero internet, zero API key, sample-exact pause/resume cursor.
 */
public final class TestSpeechLoader {
    private static final String TAG = "YakutTestSpeech";
    private static final String ASSET_PATH = "speech/yakut_test_tr.wav";

    public static final String TEST_SPEECH_TEXT =
            "Merhaba, ben Kumtaş İnşaat sesli asistanınız Yakut. "
                    + "Şu anda mikrofon ve yankı engelleme sistemini birlikte test ediyoruz. "
                    + "İstanbul genelinde güvenli, modern ve yüksek kaliteli yaşam alanları inşa ediyoruz. "
                    + "Kentsel dönüşüm projelerimizde sağlam mühendislik ilkeleri ve güncel yapı teknolojileri önceliğimizdir. "
                    + "Bahçelievler, Bakırköy, Bağcılar, Avcılar ve çevre ilçelerde yüzlerce aileye yeni yuvalar kazandırdık. "
                    + "Bu test konuşması boyunca hoparlör açık kalacak, mikrofon sizi kesintisiz dinleyecek ve sesli komutlarınız anında algılanacaktır. "
                    + "Mühendislik ekibimiz her projede zemin etüdü, statik hesaplama, ısı yalıtımı ve estetik mimariyi titizlikle planlar. "
                    + "Konforlu, ferah, depreme dayanıklı binalar üretmek temel hedefimizdir.";

    private TestSpeechLoader() {}

    public static short[] load16kMonoPcm(Context context) {
        try (InputStream is = context.getAssets().open(ASSET_PATH)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(1024 * 1024);
            byte[] buf = new byte[16384];
            int r;
            while ((r = is.read(buf)) > 0) {
                bos.write(buf, 0, r);
            }
            byte[] raw = bos.toByteArray();
            return parseWavPcm16(raw);
        } catch (Exception e) {
            Log.e(TAG, "Failed to load bundled Turkish WAV: " + e.getMessage(), e);
            return new short[0];
        }
    }

    /**
     * Parses a standard little-endian 16-bit PCM WAV container (handles arbitrary metadata chunks before 'data').
     */
    public static short[] parseWavPcm16(byte[] wav) {
        if (wav == null || wav.length < 44) return new short[0];
        int dataOffset = 44;
        int dataLength = wav.length - 44;

        // Walk RIFF sub-chunks to locate exact 'data' chunk
        if (wav[0] == 'R' && wav[1] == 'I' && wav[2] == 'F' && wav[3] == 'F') {
            int pos = 12;
            while (pos + 8 <= wav.length) {
                int chunkSize = (wav[pos + 4] & 0xFF)
                        | ((wav[pos + 5] & 0xFF) << 8)
                        | ((wav[pos + 6] & 0xFF) << 16)
                        | ((wav[pos + 7] & 0xFF) << 24);
                if (wav[pos] == 'd' && wav[pos + 1] == 'a' && wav[pos + 2] == 't' && wav[pos + 3] == 'a') {
                    dataOffset = pos + 8;
                    dataLength = Math.min(Math.max(0, chunkSize), wav.length - dataOffset);
                    break;
                }
                if (chunkSize < 0) break;
                pos += 8 + chunkSize + (chunkSize & 1);
            }
        }

        int sampleCount = dataLength / 2;
        short[] pcm = new short[sampleCount];
        for (int i = 0; i < sampleCount; i++) {
            int bIdx = dataOffset + i * 2;
            int lo = wav[bIdx] & 0xFF;
            int hi = wav[bIdx + 1];
            pcm[i] = (short) ((hi << 8) | lo);
        }
        return pcm;
    }
}
