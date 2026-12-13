package tr.com.kumtas.yakut.aectest;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Locale;

import tr.com.kumtas.yakut.aectest.audio.AudioRoutingManager;
import tr.com.kumtas.yakut.aectest.audio.CommandDetector;
import tr.com.kumtas.yakut.aectest.audio.FullDuplexAecTestEngine;
import tr.com.kumtas.yakut.aectest.audio.TurkishCommandEngine;

/**
 * Kumtaş Yakut Ses Test — Standalone Native Android Audio / WebRTC AEC3 / Barge-In Test Bench.
 * Package: tr.com.kumtas.yakut.aectest (ZERO WebView, ZERO API keys, 100% offline Dual Turkish ASR).
 */
public class MainActivity extends Activity {
    private static final int REQ_RECORD_AUDIO = 201;

    private static final int BG_DARK = 0xFFEAF6FC;
    private static final int CARD_BG = 0xFFFFFFFF;
    private static final int BORDER = 0xFF233B5E;
    private static final int TEXT_PRIMARY = 0xFF0755A6;
    private static final int TEXT_MUTED = 0xFF94A3B8;
    private static final int ACCENT_CYAN = 0xFF38BDF8;
    private static final int COLOR_GREEN = 0xFF16A34A;
    private static final int COLOR_BLUE = 0xFF2563EB;
    private static final int COLOR_RED = 0xFFDC2626;
    private static final int COLOR_ORANGE = 0xFFEA580C;
    private static final int COLOR_SLATE = 0xFF334155;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private final Deque<String> logLines = new ArrayDeque<>(40);

    private android.widget.VideoView homeVideo;
    private YakutVisual yakutVisual;
    private boolean videoReadyToStart;
    private FullDuplexAecTestEngine engine;
    private boolean pendingStartSpeakingAfterPerm = false;

    // Live UI telemetry widgets
    private TextView stateBadgeView;
    private TextView asrStatusView;
    private TextView aecStatusView;
    private TextView hwStatusView;
    private TextView micNumbersView;
    private ProgressBar rawMicBar;
    private ProgressBar cleanMicBar;
    private TextView vadProbView;
    private ProgressBar vadProbBar;
    private TextView liveHeardView;
    private TextView lastCommandView;
    private TextView latencyView;
    private TextView counterView;
    private TextView logView;

    // Required large buttons + independent component test buttons
    private Button btnMicToggle;
    private Button btnYakutSpeak;
    private Button btnDur;
    private Button btnDevamEt;
    private Button btnReset;

    private Button btnNaturalBargeIn;
    private Button btnAsrVosk;
    private Button btnAsrSeda;
    private Button btnModeDspOnly;
    private Button btnModeDsp;
    private Button btnModeAec3;
    private Button btnModeOff;
    private Button btnCmdToggle;
    private Button btnMicBoost;
    private Button btnVolToggle;

    // Test counters (for natural barge-in + 20x dur/devam et + separate sus + echo tracking)
    private int bargeInCount = 0;
    private int durCount = 0;
    private int susCount = 0;
    private int devamCount = 0;
    private int echoRejectCount = 0;
    private long lastCutLatencyMs = -1L;
    private long bestCutLatencyMs = Long.MAX_VALUE;
    private int volPresetIdx = 1; // 0=55%, 1=80%, 2=95%
    private static final float[] VOL_PRESETS = {0.55f, 0.80f, 0.95f};
    private int boostPresetIdx = 0; // 0=Normal(1.0x), 1=Yüksek(1.5x), 2=Maks(2.2x) — peak-safe zero clipping
    private static final float[] BOOST_PRESETS = {1.0f, 1.5f, 2.2f};
    private static final String[] BOOST_LABELS = {"Normal", "Yüksek", "Maks"};

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        styleSystemBars();
        buildUi();

        engine = new FullDuplexAecTestEngine(this, new FullDuplexAecTestEngine.Listener() {
            @Override
            public void onTelemetry(FullDuplexAecTestEngine.TelemetrySnapshot snap) {
                ui.post(() -> renderTelemetry(snap));
            }

            @Override
            public void onRecognizerStatus(boolean ready, String statusText) {
                ui.post(() -> {
                    asrStatusView.setText("Tanıma Motoru: " + statusText);
                    asrStatusView.setTextColor(ready ? 0xFF4ADE80 : 0xFFFBBF24);
                    appendLog("ASR: " + statusText);
                });
            }

            @Override
            public void onLiveTranscript(String partialText) {
                ui.post(() -> {
                    if (partialText == null || partialText.isEmpty()) {
                        liveHeardView.setText("Canlı Duyulan: (sessiz)");
                        liveHeardView.setTextColor(TEXT_MUTED);
                    } else {
                        liveHeardView.setText("Canlı Duyulan: " + partialText);
                        liveHeardView.setTextColor(Color.WHITE);
                    }
                });
            }

            @Override
            public void onCommandAction(
                    CommandDetector.Command command,
                    String label,
                    String heardText,
                    long acousticCutMs,
                    long execCutMs,
                    boolean affectedPlayback
            ) {
                ui.post(() -> {
                    if (command == CommandDetector.Command.STOP_DUR) {
                        durCount++;
                    } else if (command == CommandDetector.Command.STOP_SUS) {
                        susCount++;
                    } else if (command == CommandDetector.Command.RESUME_DEVAM) {
                        devamCount++;
                    }

                    lastCommandView.setText("Algılanan Komut: " + label + " (\"" + heardText + "\")");
                    lastCommandView.setTextColor(command == CommandDetector.Command.RESUME_DEVAM ? 0xFF4ADE80 : 0xFFFCA5A5);

                    if (acousticCutMs >= 0L) {
                        lastCutLatencyMs = acousticCutMs;
                        if (acousticCutMs < bestCutLatencyMs) bestCutLatencyMs = acousticCutMs;
                        latencyView.setText(String.format(
                                Locale.US,
                                "Kesme Gecikmesi: %d ms (Komut→Kesme: %d ms | En İyi: %d ms)",
                                acousticCutMs, execCutMs, bestCutLatencyMs
                        ));
                        appendLog(String.format(Locale.US,
                                "KOMUT [%s] -> Ses kesildi (%d ms, komut→kesme %d ms)",
                                label, acousticCutMs, execCutMs));
                    } else {
                        appendLog("KOMUT [" + label + "] algılandı" + (affectedPlayback ? " -> Oynatma devam etti" : " (beklemede)"));
                    }
                    refreshCounters();
                });
            }

            @Override
            public void onNaturalBargeIn(float vadProb, long acousticCutMs, long execCutMs) {
                ui.post(() -> {
                    bargeInCount++;
                    lastCutLatencyMs = acousticCutMs;
                    if (acousticCutMs < bestCutLatencyMs) bestCutLatencyMs = acousticCutMs;

                    lastCommandView.setText(String.format(
                            Locale.US,
                            "ARAYA GİRME! İnsan Sesi (Silero VAD %%%d)",
                            Math.round(vadProb * 100f)
                    ));
                    lastCommandView.setTextColor(0xFF38BDF8);

                    latencyView.setText(String.format(
                            Locale.US,
                            "Kesme Gecikmesi: %d ms (VAD→Kesme: %d ms | En İyi: %d ms)",
                            acousticCutMs, execCutMs, bestCutLatencyMs
                    ));
                    appendLog(String.format(
                            Locale.US,
                            "DOĞAL ARAYA GİRME (VAD %%%d) -> Ses anında kesildi (%d ms)",
                            Math.round(vadProb * 100f), acousticCutMs
                    ));
                    refreshCounters();
                });
            }

            @Override
            public void onEchoRejected(String rejectedText) {
                ui.post(() -> {
                    echoRejectCount++;
                    refreshCounters();
                    appendLog("Yankı reddedildi: \"" + rejectedText + "\"");
                });
            }

            @Override
            public void onLogEvent(String message) {
                ui.post(() -> appendLog(message));
            }
        });

        setVolumeControlStream(engine.getVolumeControlStream());
        updateModeButtons();
        refreshCounters();
    }

    private void styleSystemBars() {
        Window w = getWindow();
        if (w != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(BG_DARK);
            w.setNavigationBarColor(BG_DARK);
        }
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG_DARK);
        scroll.setFitsSystemWindows(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(0, 0, 0, dp(8));

        android.widget.FrameLayout hero = new android.widget.FrameLayout(this);
        hero.setBackgroundColor(Color.WHITE);
        homeVideo = new android.widget.VideoView(this);
        if (Build.VERSION.SDK_INT >= 26) homeVideo.setAudioFocusRequest(android.media.AudioManager.AUDIOFOCUS_NONE);
        hero.addView(homeVideo, new android.widget.FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        homeVideo.setVisibility(View.INVISIBLE);
        TextView brand = new TextView(this);
        brand.setText("KUMTAŞ İNŞAAT");
        brand.setTextColor(0xFF10243D);
        brand.setTextSize(20);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setPadding(dp(12), dp(8), dp(12), dp(8));
        brand.setBackground(pill(0xEEFFFFFF, dp(8)));
        android.widget.FrameLayout.LayoutParams brandLp = new android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        brandLp.topMargin = dp(12);
        brandLp.width = dp(180);
        android.view.View emblem = new android.view.View(this) {
            final android.graphics.Paint paint = new android.graphics.Paint(3);
            @Override protected void onDraw(android.graphics.Canvas c) {
                super.onDraw(c);
                c.save();
                c.scale(getWidth()/320f,getHeight()/420f);
                c.translate(-680,-60);
                paint.setColor(0xFF0755A6);
                android.graphics.Path p = new android.graphics.Path();
                p.moveTo(687,228.2f); p.lineTo(756.6f,182.6f); p.lineTo(756.6f,485); p.lineTo(687,485); p.close();
                p.moveTo(775.8f,129.8f); p.lineTo(867,65); p.lineTo(867,302.6f); p.lineTo(888.6f,285.8f); p.lineTo(888.6f,165.8f); p.lineTo(984.6f,228.2f); p.lineTo(867,326.6f); p.lineTo(867,401); p.lineTo(939,485); p.lineTo(775.8f,485); p.close();
                p.moveTo(907.8f,362.6f); p.lineTo(982.2f,302.6f); p.lineTo(982.2f,451.4f); p.close();
                c.drawPath(p,paint); c.restore();
            }
        };
        LinearLayout logoBox = new LinearLayout(this);
        logoBox.setOrientation(LinearLayout.VERTICAL);
        logoBox.setGravity(Gravity.CENTER);
        logoBox.setPadding(dp(8),dp(8),dp(8),dp(4));
        logoBox.setBackground(pill(0xDDFFFFFF,dp(8)));
        logoBox.addView(emblem,new LinearLayout.LayoutParams(dp(76),dp(100)));
        brand.setBackgroundColor(Color.TRANSPARENT);
        brand.setTextColor(0xFF0755A6);
        brand.setGravity(Gravity.CENTER);
        brand.setSingleLine(false);
        brand.setText("KUMTAŞ\nİNŞAAT".replace("\n", "\n"));
        logoBox.addView(brand, new LinearLayout.LayoutParams(-1, -2));
        hero.addView(logoBox, brandLp);
        hero.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            yakutVisual = new YakutVisual(this, () -> {
                if (isFinishing() || isDestroyed()) return;
                videoReadyToStart = true;
                homeVideo.setOnPreparedListener(mp -> {
                    mp.setVolume(0f, 0f);
                    mp.setLooping(true);
                    homeVideo.start();
                });
                homeVideo.setVisibility(View.VISIBLE);
                homeVideo.setVideoURI(android.net.Uri.parse("android.resource://" + getPackageName() + "/" + R.raw.yakut_anasayfa));
            });
            android.widget.FrameLayout.LayoutParams modelLp = new android.widget.FrameLayout.LayoutParams(-1, -1);
            modelLp.topMargin = dp(170);
            hero.addView(yakutVisual, 1, modelLp);
        });
        

        // ---- Header ----
        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("KUMTAŞ İNŞAAT\nGüvenle yükselen yaşam alanları");
        title.setTextColor(TEXT_PRIMARY);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        headerRow.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        stateBadgeView = new TextView(this);
        stateBadgeView.setText("HAZIR");
        stateBadgeView.setTextColor(Color.WHITE);
        stateBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        stateBadgeView.setTypeface(Typeface.DEFAULT_BOLD);
        stateBadgeView.setPadding(dp(10), dp(4), dp(10), dp(4));
        stateBadgeView.setBackground(pill(COLOR_SLATE, dp(8)));
        headerRow.addView(stateBadgeView);
        Button menu = createBigButton("☰ Menü", COLOR_BLUE);
        headerRow.addView(menu);
        headerRow.setPadding(dp(12),dp(8),dp(12),dp(8));
        headerRow.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,new int[]{0xFFFFFFFF,0xFFB5E5FA}));
        root.addView(headerRow);
        root.addView(hero, new LinearLayout.LayoutParams(-1, Math.max(dp(320), getResources().getDisplayMetrics().heightPixels - dp(240))));
        menu.setOnClickListener(v -> new android.app.AlertDialog.Builder(this)
            .setTitle("Kumtaş İnşaat")
            .setItems(new String[]{"Ana Sayfa", "Kurumsal", "Kentsel Dönüşüm", "Hizmetlerimiz", "Bölgelerimiz", "Projelerimiz", "Ücretsiz Keşif", "İletişim", "Ses Ayarları"}, (d, i) -> {
                if (i == 0) scroll.smoothScrollTo(0, 0);
                else if (i == 8) { for (int n = 2; n < root.getChildCount(); n++) root.getChildAt(n).setVisibility(View.VISIBLE); scroll.post(() -> scroll.smoothScrollTo(0, hero.getBottom())); }
                else new android.app.AlertDialog.Builder(this).setTitle(new String[]{"Ana Sayfa", "Kurumsal", "Kentsel Dönüşüm", "Hizmetlerimiz", "Bölgelerimiz", "Projelerimiz", "Ücretsiz Keşif", "İletişim"}[i]).setMessage("Bu sayfanın çevrimdışı içeriği henüz eklenmedi.").setPositiveButton("Kapat", null).show();
            }).show());

        TextView pkgNote = new TextView(this);
        pkgNote.setText("v1.3 · Doğal Araya Girme (Silero VAD) + Vosk TR + Seda 66M");
        pkgNote.setTextColor(TEXT_MUTED);
        pkgNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        pkgNote.setPadding(0, dp(2), 0, dp(8));
        root.addView(pkgNote);
        LinearLayout infoCard = createCard();
        infoCard.addView(sectionTitle("KUMTAŞ İNŞAAT · KENTSEL DÖNÜŞÜM"));
        TextView info = monoText("2004 yılından beri hizmetinizde.\nPeşin %20 indirim · 12 taksit\nÜcretsiz keşif · Fore kazık · Yerden ısıtma".replace("\\n", "\n"), TEXT_PRIMARY, 15f);
        infoCard.addView(info);
        root.addView(infoCard, blockLp(0, dp(10)));

        // ---- Card 1: Required Large Control Buttons ----
        LinearLayout btnCard = createCard();

        btnMicToggle = createBigButton("Mikrofonu Başlat", COLOR_GREEN);
        btnMicToggle.setOnClickListener(v -> {
            if (engine.isMicRunning()) {
                engine.stopMic();
                renderStoppedUi();
            } else {
                pendingStartSpeakingAfterPerm = false;
                ensureMicPermissionAndStart();
            }
        });
        btnCard.addView(btnMicToggle, blockLp(0, dp(6)));

        btnYakutSpeak = createBigButton("Yakut ile Konuş", COLOR_BLUE);
        btnYakutSpeak.setOnClickListener(v -> {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                engine.startSpeaking();
            } else {
                pendingStartSpeakingAfterPerm = true;
                ensureMicPermissionAndStart();
            }
        });
        btnCard.addView(btnYakutSpeak, blockLp(0, dp(6)));

        LinearLayout pairRow = new LinearLayout(this);
        pairRow.setOrientation(LinearLayout.HORIZONTAL);

        btnDur = createBigButton("DUR", COLOR_RED);
        btnDur.setOnClickListener(v -> {
            long t0 = android.os.SystemClock.elapsedRealtime();
            boolean stopped = engine.pauseSpeaking("Manuel DUR tuşu");
            if (stopped) {
                long ms = Math.max(1L, android.os.SystemClock.elapsedRealtime() - t0);
                latencyView.setText("Kesme Gecikmesi (Manuel Tuş): " + ms + " ms");
            }
        });
        pairRow.addView(btnDur, weightedLp(0, dp(4)));

        btnDevamEt = createBigButton("Devam Et", COLOR_ORANGE);
        btnDevamEt.setOnClickListener(v -> engine.resumeSpeaking("Manuel Devam Et tuşu"));
        pairRow.addView(btnDevamEt, weightedLp(dp(4), 0));
        btnCard.addView(pairRow, blockLp(0, dp(6)));

        btnReset = createBigButton("Testi Sıfırla", COLOR_SLATE);
        btnReset.setOnClickListener(v -> resetAllCountersAndEngine());
        btnCard.addView(btnReset, blockLp(0, 0));

        root.addView(btnCard, blockLp(0, dp(10)));

        // ---- Card 2: Independent Component Test Switches (Natural Barge-In, ASR Engine, AEC ON/OFF, Komut, Mic, Speaker) ----
        LinearLayout modeCard = createCard();
        TextView bargeHeader = sectionTitle("DOĞAL ARAYA GİRME (KOMUT ŞART DEĞİL — KONUŞUNCA ANINDA SUS)");
        modeCard.addView(bargeHeader, blockLp(0, dp(5)));

        btnNaturalBargeIn = createSmallToggle("Araya Gir (Konuşunca Sus): AÇIK");
        btnNaturalBargeIn.setBackground(pill(COLOR_GREEN, dp(8)));
        btnNaturalBargeIn.setOnClickListener(v -> {
            boolean next = !engine.isNaturalBargeInEnabled();
            engine.setNaturalBargeInEnabled(next);
            btnNaturalBargeIn.setText(next
                    ? "Araya Gir (Konuşunca Sus): AÇIK"
                    : "Araya Gir (Konuşunca Sus): KAPALI");
            btnNaturalBargeIn.setBackground(pill(next ? COLOR_GREEN : COLOR_SLATE, dp(8)));
        });
        modeCard.addView(btnNaturalBargeIn, blockLp(0, dp(8)));

        TextView asrHeader = sectionTitle("SES TANIMA MOTORU (DEVAM ET & KOMUTLAR)");
        modeCard.addView(asrHeader, blockLp(0, dp(5)));

        LinearLayout asrRow = new LinearLayout(this);
        asrRow.setOrientation(LinearLayout.HORIZONTAL);
        btnAsrVosk = createSmallToggle("Vosk TR (Kapalı)");
        btnAsrSeda = createSmallToggle("Seda 66M (FULL)");
        btnAsrVosk.setOnClickListener(v -> switchAsrEngine(TurkishCommandEngine.EngineType.VOSK_GRAMMAR));
        btnAsrSeda.setOnClickListener(v -> switchAsrEngine(TurkishCommandEngine.EngineType.SEDA_V02_FULL));
        asrRow.addView(btnAsrVosk, weightedLp(0, dp(3)));
        asrRow.addView(btnAsrSeda, weightedLp(dp(3), 0));
        modeCard.addView(asrRow, blockLp(0, dp(8)));

        TextView modeHeader = sectionTitle("YANKI İPTALİ & SES AYARLARI (AEC / MİKROFON / HOPARLÖR)");
        modeCard.addView(modeHeader, blockLp(0, dp(5)));

        LinearLayout aecRow1 = new LinearLayout(this);
        aecRow1.setOrientation(LinearLayout.HORIZONTAL);
        btnModeDspOnly = createSmallToggle("DSP (HW-AEC)");
        btnModeDsp = createSmallToggle("DSP + AEC3");
        btnModeDspOnly.setOnClickListener(v -> switchAecMode(AudioRoutingManager.AecMode.DSP_HW_ONLY));
        btnModeDsp.setOnClickListener(v -> switchAecMode(AudioRoutingManager.AecMode.DSP_PLUS_AEC3));
        aecRow1.addView(btnModeDspOnly, weightedLp(0, dp(3)));
        aecRow1.addView(btnModeDsp, weightedLp(dp(3), 0));
        modeCard.addView(aecRow1, blockLp(0, dp(5)));

        LinearLayout aecRow2 = new LinearLayout(this);
        aecRow2.setOrientation(LinearLayout.HORIZONTAL);
        btnModeAec3 = createSmallToggle("AEC3 (Medya)");
        btnModeOff = createSmallToggle("AEC KAPALI");
        btnModeAec3.setOnClickListener(v -> switchAecMode(AudioRoutingManager.AecMode.AEC3_MEDIA));
        btnModeOff.setOnClickListener(v -> switchAecMode(AudioRoutingManager.AecMode.AEC_OFF));
        aecRow2.addView(btnModeAec3, weightedLp(0, dp(3)));
        aecRow2.addView(btnModeOff, weightedLp(dp(3), 0));
        modeCard.addView(aecRow2, blockLp(0, dp(6)));

        LinearLayout auxRow = new LinearLayout(this);
        auxRow.setOrientation(LinearLayout.HORIZONTAL);
        btnCmdToggle = createSmallToggle("Komut: AÇIK");
        btnCmdToggle.setBackground(pill(COLOR_GREEN, dp(8)));
        btnCmdToggle.setOnClickListener(v -> {
            boolean next = !engine.isCommandRecognitionEnabled();
            engine.setCommandRecognitionEnabled(next);
            btnCmdToggle.setText(next ? "Komut: AÇIK" : "Komut: KAPALI");
            btnCmdToggle.setBackground(pill(next ? COLOR_GREEN : COLOR_SLATE, dp(8)));
        });

        btnMicBoost = createSmallToggle("Mic: Normal");
        btnMicBoost.setBackground(pill(COLOR_ORANGE, dp(8)));
        btnMicBoost.setOnClickListener(v -> {
            boostPresetIdx = (boostPresetIdx + 1) % BOOST_PRESETS.length;
            float mult = BOOST_PRESETS[boostPresetIdx];
            String lbl = BOOST_LABELS[boostPresetIdx];
            engine.setMicBoostMultiplier(mult, lbl);
            btnMicBoost.setText("Mic: " + lbl);
        });

        btnVolToggle = createSmallToggle("Ses: %80");
        btnVolToggle.setBackground(pill(COLOR_BLUE, dp(8)));
        btnVolToggle.setOnClickListener(v -> {
            volPresetIdx = (volPresetIdx + 1) % VOL_PRESETS.length;
            float g = VOL_PRESETS[volPresetIdx];
            engine.setSpeakerGain(g);
            btnVolToggle.setText("Ses: %" + Math.round(g * 100f));
        });

        auxRow.addView(btnCmdToggle, weightedLp(0, dp(3)));
        auxRow.addView(btnMicBoost, weightedLp(dp(3), dp(3)));
        auxRow.addView(btnVolToggle, weightedLp(dp(3), 0));
        modeCard.addView(auxRow);

        root.addView(modeCard, blockLp(0, dp(10)));

        // ---- Card 3: Live Telemetry (Mic Level, Silero VAD, AEC Status, Command, Latency ms, Counters) ----
        LinearLayout teleCard = createCard();
        teleCard.addView(sectionTitle("CANLI SES, VAD & AEC ÖLÇÜMLERİ"), blockLp(0, dp(6)));

        asrStatusView = monoText("Tanıma Motoru: Yükleniyor...", 0xFFFBBF24, 12f);
        teleCard.addView(asrStatusView, blockLp(0, dp(3)));

        aecStatusView = monoText("AEC Durumu: Bekleniyor...", ACCENT_CYAN, 12f);
        teleCard.addView(aecStatusView, blockLp(0, dp(3)));

        hwStatusView = monoText("Donanım DSP: Kontrol edilecek...", TEXT_MUTED, 11.5f);
        teleCard.addView(hwStatusView, blockLp(0, dp(6)));

        micNumbersView = monoText("Ham Mic: 0.000 | Post-AEC Temiz: 0.000 | Süre: 0 sn", TEXT_PRIMARY, 11.5f);
        teleCard.addView(micNumbersView, blockLp(0, dp(4)));

        rawMicBar = createLevelBar(0xFFF59E0B);
        teleCard.addView(rawMicBar, blockLp(0, dp(4)));

        cleanMicBar = createLevelBar(0xFF22C55E);
        teleCard.addView(cleanMicBar, blockLp(0, dp(6)));

        vadProbView = monoText("İnsan Sesi (Silero VAD): %0 (Doğal Araya Girme AÇIK)", ACCENT_CYAN, 11.5f);
        teleCard.addView(vadProbView, blockLp(0, dp(3)));

        vadProbBar = createLevelBar(ACCENT_CYAN);
        teleCard.addView(vadProbBar, blockLp(0, dp(8)));

        liveHeardView = monoText("Canlı Duyulan: (sessiz)", TEXT_MUTED, 13f);
        liveHeardView.setTypeface(Typeface.DEFAULT_BOLD);
        teleCard.addView(liveHeardView, blockLp(0, dp(4)));

        lastCommandView = monoText("Algılanan Komut: —", TEXT_PRIMARY, 14f);
        lastCommandView.setTypeface(Typeface.DEFAULT_BOLD);
        teleCard.addView(lastCommandView, blockLp(0, dp(4)));

        latencyView = monoText("Kesme Gecikmesi: — ms", 0xFFFDE047, 13f);
        latencyView.setTypeface(Typeface.DEFAULT_BOLD);
        teleCard.addView(latencyView, blockLp(0, dp(6)));

        counterView = monoText("ARAYA GİR: 0 · DUR: 0/20 · DEVAM: 0/20 · SUS: 0 · Yankı: 0", ACCENT_CYAN, 11.5f);
        counterView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        teleCard.addView(counterView);

        root.addView(teleCard, blockLp(0, dp(10)));

        // ---- Card 4: Live Test Log ----
        LinearLayout logCard = createCard();
        logCard.addView(sectionTitle("TEST KAYDI (CANLI)"), blockLp(0, dp(4)));
        logView = monoText("Uygulama hazır. 'Yakut Konuşsun' tuşuna basın — Yakut konuşurken herhangi bir şey söyleyin anında sussun!", TEXT_MUTED, 10.5f);
        logView.setSingleLine(false);
        logCard.addView(logView);
        root.addView(logCard);

        for (int n = 2; n < root.getChildCount(); n++) root.getChildAt(n).setVisibility(View.GONE);
        Button talk = createBigButton("Yakut ile Konuş", COLOR_BLUE);
        talk.setOnClickListener(v -> { pendingStartSpeakingAfterPerm = true; ensureMicPermissionAndStart(); });
        TextView slogan = new TextView(this);
        slogan.setText("Geç Kalmadan Riskli Binanızı Birlikte Yenileyelim");
        slogan.setTextColor(0xFF0755A6);
        slogan.setTextSize(19);
        slogan.setGravity(Gravity.CENTER);
        slogan.setTypeface(Typeface.DEFAULT_BOLD);
        slogan.setPadding(dp(12),dp(12),dp(12),dp(12));
        root.addView(slogan);
        root.addView(talk);
        scroll.addView(root);
        setContentView(scroll);
    }

    private void switchAsrEngine(TurkishCommandEngine.EngineType type) {
        engine.setAsrEngineType(type);
        updateAsrButtons(type);
        asrStatusView.setText("Tanıma Motoru: " + type.label + " yükleniyor...");
        asrStatusView.setTextColor(0xFFFBBF24);
    }

    private void updateAsrButtons(TurkishCommandEngine.EngineType active) {
        btnAsrVosk.setBackground(pill(active == TurkishCommandEngine.EngineType.VOSK_GRAMMAR ? COLOR_GREEN : COLOR_SLATE, dp(8)));
        btnAsrSeda.setBackground(pill(active == TurkishCommandEngine.EngineType.SEDA_V02_FULL ? COLOR_GREEN : COLOR_SLATE, dp(8)));
    }

    private void switchAecMode(AudioRoutingManager.AecMode mode) {
        engine.setAecMode(mode);
        setVolumeControlStream(engine.getVolumeControlStream());
        updateModeButtons();
    }

    private void updateModeButtons() {
        updateAsrButtons(engine.getAsrEngineType());
        AudioRoutingManager.AecMode m = engine.getAecMode();
        btnModeDspOnly.setBackground(pill(m == AudioRoutingManager.AecMode.DSP_HW_ONLY ? COLOR_GREEN : COLOR_SLATE, dp(8)));
        btnModeDsp.setBackground(pill(m == AudioRoutingManager.AecMode.DSP_PLUS_AEC3 ? COLOR_GREEN : COLOR_SLATE, dp(8)));
        btnModeAec3.setBackground(pill(m == AudioRoutingManager.AecMode.AEC3_MEDIA ? COLOR_GREEN : COLOR_SLATE, dp(8)));
        btnModeOff.setBackground(pill(m == AudioRoutingManager.AecMode.AEC_OFF ? COLOR_RED : COLOR_SLATE, dp(8)));
    }

    private void resetAllCountersAndEngine() {
        bargeInCount = 0;
        durCount = 0;
        susCount = 0;
        devamCount = 0;
        echoRejectCount = 0;
        lastCutLatencyMs = -1L;
        bestCutLatencyMs = Long.MAX_VALUE;
        logLines.clear();
        lastCommandView.setText("Algılanan Komut: —");
        lastCommandView.setTextColor(TEXT_PRIMARY);
        latencyView.setText("Kesme Gecikmesi: — ms");
        liveHeardView.setText("Canlı Duyulan: (sessiz)");
        liveHeardView.setTextColor(TEXT_MUTED);
        refreshCounters();
        engine.resetTest();
    }

    private void refreshCounters() {
        counterView.setText(String.format(
                Locale.US,
                "ARAYA GİR: %d · DUR: %d/20 · DEVAM: %d/20 · SUS: %d · Yankı: %d",
                bargeInCount, durCount, devamCount, susCount, echoRejectCount
        ));
    }

    private void renderTelemetry(FullDuplexAecTestEngine.TelemetrySnapshot s) {
        if (!s.micRunning) {
            renderStoppedUi();
            return;
        }
        btnMicToggle.setText("Mikrofonu Durdur");
        btnMicToggle.setBackground(pill(COLOR_RED, dp(10)));

        if (s.playing) {
            stateBadgeView.setText(String.format(Locale.US, "KONUŞUYOR %%%d", Math.round(s.speechProgress01 * 100f)));
            stateBadgeView.setBackground(pill(COLOR_BLUE, dp(8)));
        } else if (s.paused) {
            stateBadgeView.setText("DURAKLATILDI");
            stateBadgeView.setBackground(pill(COLOR_ORANGE, dp(8)));
        } else {
            stateBadgeView.setText("DİNLİYOR");
            stateBadgeView.setBackground(pill(COLOR_GREEN, dp(8)));
        }

        if (s.aecMode == AudioRoutingManager.AecMode.AEC_OFF) {
            aecStatusView.setText("AEC Durumu: KAPALI (Karşılaştırma Modu — Ham Mikrofon)");
            aecStatusView.setTextColor(0xFFFCA5A5);
        } else if (s.aecMode == AudioRoutingManager.AecMode.DSP_HW_ONLY && !s.aec3Active) {
            aecStatusView.setText("AEC Durumu: Donanımsal HW-AEC AÇIK (Çift-konuşma koruma)");
            aecStatusView.setTextColor(0xFF4ADE80);
        } else if (s.aec3Active) {
            aecStatusView.setText(String.format(
                    Locale.US,
                    "WebRTC AEC3: AÇIK | ERLE: %.1f dB | ERL: %.1f dB | Gecikme: %d ms",
                    s.erleDb, s.erlDb, s.aecDelayMs
            ));
            aecStatusView.setTextColor(0xFF4ADE80);
        } else {
            aecStatusView.setText("WebRTC AEC3: KAPALI (" + s.aec3Error + ")");
            aecStatusView.setTextColor(0xFFFCA5A5);
        }

        hwStatusView.setText(String.format(
                Locale.US,
                "Donanım DSP [%s] | HW-AEC: %s (%s) | HW-NS: %s (%s)",
                s.aecMode.label,
                s.hwAecAvailable ? "Var" : "Yok", s.hwAecEnabled ? "AÇIK" : "Kapalı",
                s.hwNsAvailable ? "Var" : "Yok", s.hwNsEnabled ? "AÇIK" : "Kapalı"
        ));

        micNumbersView.setText(String.format(
                Locale.US,
                "Ham Mic (Sarı): %.3f | Temiz Post-AEC (Yeşil): %.3f | Açık: %d sn",
                s.rawMicRms, s.cleanMicRms, s.micUptimeSec
        ));

        rawMicBar.setProgress(Math.min(100, Math.round(s.rawMicRms * 350f)));
        cleanMicBar.setProgress(Math.min(100, Math.round(s.cleanMicRms * 350f)));

        int vadPct = Math.min(100, Math.max(0, Math.round(s.vadProb * 100f)));
        vadProbBar.setProgress(vadPct);
        String vadModeNote = !s.naturalBargeInEnabled
                ? "KAPALI"
                : (s.aecMode == AudioRoutingManager.AecMode.AEC_OFF ? "AEC Bekliyor" : "AÇIK");
        vadProbView.setText(String.format(
                Locale.US,
                "İnsan Sesi (Silero VAD): %%%d (Doğal Araya Girme: %s)",
                vadPct, vadModeNote
        ));
    }

    private void renderStoppedUi() {
        btnMicToggle.setText("Mikrofonu Başlat");
        btnMicToggle.setBackground(pill(COLOR_GREEN, dp(10)));
        stateBadgeView.setText("KAPALI");
        stateBadgeView.setBackground(pill(COLOR_SLATE, dp(8)));
        rawMicBar.setProgress(0);
        cleanMicBar.setProgress(0);
        vadProbBar.setProgress(0);
    }

    private void appendLog(String msg) {
        String line = "[" + timeFmt.format(new Date()) + "] " + msg;
        logLines.addFirst(line);
        while (logLines.size() > 30) {
            logLines.removeLast();
        }
        StringBuilder sb = new StringBuilder();
        for (String l : logLines) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(l);
        }
        logView.setText(sb.toString());
    }

    private void ensureMicPermissionAndStart() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            engine.startMic();
            if (pendingStartSpeakingAfterPerm) {
                pendingStartSpeakingAfterPerm = false;
                engine.startSpeaking();
            }
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                appendLog("Mikrofon izni verildi.");
                engine.startMic();
                if (pendingStartSpeakingAfterPerm) {
                    pendingStartSpeakingAfterPerm = false;
                    engine.startSpeaking();
                }
            } else {
                pendingStartSpeakingAfterPerm = false;
                appendLog("HATA: Mikrofon izni reddedildi — ses testi çalışamaz.");
                renderStoppedUi();
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (videoReadyToStart && homeVideo != null) homeVideo.start();
        if (yakutVisual != null) yakutVisual.resumeFrames();
    }

    @Override
    protected void onStop() {
        if (homeVideo != null) homeVideo.pause();
        if (yakutVisual != null) yakutVisual.pauseFrames();
        super.onStop();
        if (engine != null && engine.isMicRunning()) {
            engine.stopMic();
            renderStoppedUi();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (homeVideo != null) homeVideo.stopPlayback();
        if (yakutVisual != null) yakutVisual.pauseFrames();
        if (engine != null) {
            engine.release();
            engine = null;
        }
    }

    // ---- UI Helpers ----

    private LinearLayout createCard() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD_BG);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), BORDER);
        box.setBackground(bg);
        return box;
    }

    private TextView sectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(ACCENT_CYAN);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private TextView monoText(String text, int color, float sp) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        return tv;
    }

    private Button createBigButton(String text, int bgColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(pill(bgColor, dp(10)));
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        b.setMinimumHeight(dp(50));
        return b;
    }

    private Button createSmallToggle(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(pill(COLOR_SLATE, dp(8)));
        b.setPadding(dp(6), dp(8), dp(6), dp(8));
        b.setMinimumHeight(dp(38));
        b.setMinimumWidth(0);
        return b;
    }

    private ProgressBar createLevelBar(int tintColor) {
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setProgress(0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            pb.setProgressTintList(ColorStateList.valueOf(tintColor));
            pb.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF0B1626));
        }
        return pb;
    }

    private GradientDrawable pill(int color, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    private LinearLayout.LayoutParams blockLp(int topPx, int bottomPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, topPx, 0, bottomPx);
        return lp;
    }

    private LinearLayout.LayoutParams weightedLp(int leftPx, int rightPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(leftPx, 0, rightPx, 0);
        return lp;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
