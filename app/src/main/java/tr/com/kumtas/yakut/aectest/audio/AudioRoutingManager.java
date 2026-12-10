package tr.com.kumtas.yakut.aectest.audio;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.util.Log;

import java.util.List;

/**
 * Manages Android AudioManager routing for A/B echo cancellation testing:
 * - AEC3_MEDIA: MODE_NORMAL + USAGE_MEDIA (linear speaker, low-latency software WebRTC AEC3)
 * - DSP_PLUS_AEC3: MODE_IN_COMMUNICATION + speakerphone/headset + USAGE_VOICE_COMMUNICATION
 *                  (activates Qualcomm/OEM hardware AcousticEchoCanceler & NoiseSuppressor + WebRTC AEC3)
 * - AEC_OFF: MODE_NORMAL + USAGE_MEDIA with all AEC disabled (baseline comparison)
 */
public final class AudioRoutingManager {
    private static final String TAG = "YakutTestRouting";

    public enum AecMode {
        DSP_HW_ONLY("DSP (HW-AEC)"),
        DSP_PLUS_AEC3("DSP + AEC3"),
        AEC3_MEDIA("AEC3 (Medya)"),
        AEC_OFF("AEC KAPALI");

        public final String label;

        AecMode(String label) {
            this.label = label;
        }

        public boolean usesHardwareDsp() {
            return this == DSP_HW_ONLY || this == DSP_PLUS_AEC3;
        }

        public boolean usesWebRtcAec3() {
            return this == DSP_PLUS_AEC3 || this == AEC3_MEDIA;
        }
    }

    private final AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private AecMode activeMode = AecMode.DSP_HW_ONLY;
    private boolean focused = false;

    public AudioRoutingManager(Context context) {
        this.audioManager = (AudioManager) context.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
    }

    public synchronized void applyMode(AecMode mode) {
        if (mode != null) {
            this.activeMode = mode;
        }
        if (audioManager == null) return;

        abandonFocus();
        boolean useComm = this.activeMode.usesHardwareDsp();
        requestFocus(useComm);

        if (useComm) {
            configureCommunicationSpeakerphone();
        } else {
            restoreNormalRouting();
            ensureStreamVolume(AudioManager.STREAM_MUSIC, 0.55f, 0.78f);
        }
        focused = true;
    }

    public synchronized void release() {
        if (!focused || audioManager == null) return;
        focused = false;
        restoreNormalRouting();
        abandonFocus();
    }

    public int getVolumeControlStream(AecMode mode) {
        return (mode != null && mode.usesHardwareDsp())
                ? AudioManager.STREAM_VOICE_CALL
                : AudioManager.STREAM_MUSIC;
    }

    private void configureCommunicationSpeakerphone() {
        try {
            audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            boolean routed = false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                List<AudioDeviceInfo> devices = audioManager.getAvailableCommunicationDevices();
                AudioDeviceInfo headset = findExternalHeadset(devices);
                AudioDeviceInfo speaker = findBuiltinSpeaker(devices);
                if (headset != null) {
                    routed = audioManager.setCommunicationDevice(headset);
                } else if (speaker != null) {
                    routed = audioManager.setCommunicationDevice(speaker);
                }
            }
            if (!routed && !hasHeadsetLegacy()) {
                audioManager.setSpeakerphoneOn(true);
            }
        } catch (Exception e) {
            Log.w(TAG, "Communication routing warning: " + e.getMessage());
        }
        ensureStreamVolume(AudioManager.STREAM_VOICE_CALL, 0.60f, 0.85f);
    }

    private void restoreNormalRouting() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice();
            }
            if (audioManager.isSpeakerphoneOn()) {
                audioManager.setSpeakerphoneOn(false);
            }
            if (audioManager.getMode() != AudioManager.MODE_NORMAL) {
                audioManager.setMode(AudioManager.MODE_NORMAL);
            }
        } catch (Exception e) {
            Log.w(TAG, "Restore normal routing warning: " + e.getMessage());
        }
    }

    private static AudioDeviceInfo findExternalHeadset(List<AudioDeviceInfo> devices) {
        if (devices == null) return null;
        for (AudioDeviceInfo d : devices) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) {
                return d;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && t == AudioDeviceInfo.TYPE_USB_HEADSET) {
                return d;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                return d;
            }
        }
        return null;
    }

    private static AudioDeviceInfo findBuiltinSpeaker(List<AudioDeviceInfo> devices) {
        if (devices == null) return null;
        for (AudioDeviceInfo d : devices) {
            if (d.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                return d;
            }
        }
        return null;
    }

    private boolean hasHeadsetLegacy() {
        try {
            AudioDeviceInfo[] outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            if (outputs == null) return false;
            for (AudioDeviceInfo d : outputs) {
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                    return true;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && t == AudioDeviceInfo.TYPE_USB_HEADSET) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void ensureStreamVolume(int streamType, float minRatio, float targetRatio) {
        try {
            int max = audioManager.getStreamMaxVolume(streamType);
            int cur = audioManager.getStreamVolume(streamType);
            if (max > 0 && cur < Math.round(max * minRatio)) {
                int target = Math.max(1, Math.min(max, Math.round(max * targetRatio)));
                audioManager.setStreamVolume(streamType, target, 0);
            }
        } catch (Exception ignored) {}
    }

    private void requestFocus(boolean useComm) {
        try {
            int usage = useComm ? AudioAttributes.USAGE_VOICE_COMMUNICATION : AudioAttributes.USAGE_MEDIA;
            int legacy = useComm ? AudioManager.STREAM_VOICE_CALL : AudioManager.STREAM_MUSIC;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setAcceptsDelayedFocusGain(false)
                        .setOnAudioFocusChangeListener(change -> {})
                        .build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(null, legacy, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {}
    }

    private void abandonFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
                focusRequest = null;
            } else {
                audioManager.abandonAudioFocus(null);
            }
        } catch (Exception ignored) {}
    }
}
