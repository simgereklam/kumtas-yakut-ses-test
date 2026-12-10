package tr.com.kumtas.yakut.aectest.audio;

import android.content.Context;

/**
 * Manages live 1-tap switching between offline Turkish command recognition engines:
 * - Vosk TR (Closed Grammar: "dur", "sus", "devam et", "[unk]")
 * - Seda v0.2 FULL (66M Zipformer2 streaming, telephone-grade accuracy)
 *
 * Only ONE native engine is loaded in memory at a time so startup stays fast and RAM usage stays low.
 */
public final class DualAsrCommandManager implements AutoCloseable {
    private final Context appContext;
    private final TurkishCommandEngine.Callback callback;
    private final TurkishCommandEngine.PlaybackStateProvider stateProvider;

    private final Object lock = new Object();
    private volatile TurkishCommandEngine activeEngine;
    private volatile TurkishCommandEngine.EngineType activeType;
    private volatile boolean enabled = true;
    private volatile float micBoostMultiplier = 1.0f;
    private volatile boolean closed = false;

    public DualAsrCommandManager(
            Context context,
            TurkishCommandEngine.EngineType initialType,
            TurkishCommandEngine.Callback callback,
            TurkishCommandEngine.PlaybackStateProvider stateProvider
    ) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
        this.stateProvider = stateProvider;
        this.activeType = (initialType != null) ? initialType : TurkishCommandEngine.EngineType.VOSK_GRAMMAR;
        this.activeEngine = createEngine(this.activeType);
    }

    public TurkishCommandEngine.EngineType getEngineType() {
        return activeType;
    }

    public boolean isReady() {
        TurkishCommandEngine eng = activeEngine;
        return eng != null && eng.isReady();
    }

    public String getStatus() {
        TurkishCommandEngine eng = activeEngine;
        return (eng != null) ? eng.getStatus() : "Kapalı";
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean isEnabled) {
        this.enabled = isEnabled;
        TurkishCommandEngine eng = activeEngine;
        if (eng != null) {
            eng.setEnabled(isEnabled);
        }
    }

    public float getMicBoostMultiplier() {
        return micBoostMultiplier;
    }

    public void setMicBoostMultiplier(float mult) {
        this.micBoostMultiplier = Math.max(0.6f, Math.min(2.5f, mult));
        TurkishCommandEngine eng = activeEngine;
        if (eng != null) {
            eng.setMicBoostMultiplier(this.micBoostMultiplier);
        }
    }

    public void resetState() {
        TurkishCommandEngine eng = activeEngine;
        if (eng != null) {
            eng.resetState();
        }
    }

    public void offerChunk(float[] samples16k, boolean duringPlayback) {
        TurkishCommandEngine eng = activeEngine;
        if (eng != null && !closed) {
            eng.offerChunk(samples16k, duringPlayback);
        }
    }

    public void switchEngine(TurkishCommandEngine.EngineType newType) {
        if (newType == null || closed) return;
        TurkishCommandEngine oldEngine;
        synchronized (lock) {
            if (closed || newType == activeType) return;
            oldEngine = activeEngine;
            activeEngine = null;
            activeType = newType;
        }
        if (oldEngine != null) {
            try { oldEngine.close(); } catch (Throwable ignored) {}
        }
        synchronized (lock) {
            if (closed) return;
            TurkishCommandEngine fresh = createEngine(newType);
            fresh.setEnabled(enabled);
            fresh.setMicBoostMultiplier(micBoostMultiplier);
            activeEngine = fresh;
        }
    }

    private TurkishCommandEngine createEngine(TurkishCommandEngine.EngineType type) {
        if (type == TurkishCommandEngine.EngineType.SEDA_V02_FULL) {
            return new StreamingSedaRecognizer(appContext, callback, stateProvider, micBoostMultiplier);
        }
        return new VoskGrammarRecognizer(appContext, callback, stateProvider, micBoostMultiplier);
    }

    @Override
    public void close() {
        TurkishCommandEngine oldEngine;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            oldEngine = activeEngine;
            activeEngine = null;
        }
        if (oldEngine != null) {
            try { oldEngine.close(); } catch (Throwable ignored) {}
        }
    }
}
