package com.dnslock.monitor;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.HardwareBuffer;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.TextView;

import org.tensorflow.lite.Interpreter;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Meter design. Every check turns the screenshot score into points on one meter (see Cfg for every number):
 *   score >= 0.9: +15 (up to 100)   0.7-0.9: +10 (up to 50)   0.5-0.7: +5 (up to 20)   0.3-0.5: 0   below 0.3: -5
 * The meter also decays 2 points a minute on the clock and survives screen-off, lock and Home.
 * Steps (reached or exceeded): 50 overlay, 65 warn 1, 80 warn 2 (Home), 95 lock (Home + screen lock).
 * Each step fires once and re-arms when the meter falls 10 below it. The overlay clears at 20 or below.
 * Check rate follows the meter: 0 = 60 s, up to 29 = 15 s, above = 5 s (all in config.json).
 * Decay: separate rates for screen on and screen off/locked. Warn 2 and lock also need a minimum time since the previous step.
 * The overlay hides after a run of unflagged checks (it does not wait for the meter), and comes back at the next flagged check.
 * A second failed or black screenshot in a row shows the overlay until a readable frame arrives.
 * Warn 2 and lock only act when "armed" is true in config.json; otherwise they are logged as WOULD_HOME / WOULD_LOCK.
 */
public class ScreenWatchService extends AccessibilityService {
    private static final String TAG = "DnsLockMon";
    private static final String MODEL_FILE = "nsfw.tflite";
    private static final int SIZE = 224;
    // Output order of the model: drawings, hentai, neutral, porn, sexy
    private static final int HENTAI = 1, PORN = 3, SEXY = 4;
    private static final float WEIGHT = 0.5f;

    // Review capture settings.
    private static final float SAVE_AT_OR_ABOVE = 0.35f; // always keep frames at or above this score
    private static final int RANDOM_SAVE_ONE_IN = 20;    // also keep 1 in N lower-scoring frames (0 = never)
    private static final int MAX_FILES = 800;
    private static final long MAX_AGE_MS = 14L * 24 * 3600 * 1000;
    private static final int MAX_SIDE = 480;
    private static final int PARITY_MAX = 20;

    static volatile ScreenWatchService instance;
    static volatile boolean paused = false;

    private Cfg cfg = new Cfg();
    private File cfgFile;
    private long cfgStamp;
    private Typeface typeface = Typeface.DEFAULT;

    private Handler main;
    private ExecutorService exec;
    private PowerManager pm;
    private KeyguardManager km;
    private AudioManager am;
    private BroadcastReceiver screenReceiver;
    private SharedPreferences sp;

    private Interpreter interp;
    private ByteBuffer input;
    private boolean modelErrorLogged;

    // meter state (main thread only)
    private float meter;
    private long lastTs;
    private int level;                 // 0..3 = highest step currently fired (1 overlay, 2 warn1, 3 warn2)
    private boolean overlayOn;
    private long lockUntil;
    private String lockTimes = "";
    private int failStreak;
    private boolean failOverlay;
    private long offStart, offAccumMs;     // screen off/locked time since the last check
    private int cleanRun;                  // unflagged checks in a row
    private long overlayShownAt;
    private final long[] firedAt = new long[5];
    private String lastStyleKey = "";
    private volatile String stateTag = "M0/L0";
    private final ConcurrentLinkedQueue<Float> simQueue = new ConcurrentLinkedQueue<>();

    // overlay: small text, never takes touches
    private WindowManager wm;
    private BlipView overlay;
    private WindowManager.LayoutParams overlayLp;
    private boolean overlayWanted;
    private final Runnable hideRunnable = () -> {
        overlayWanted = false;
        lastStyleKey = "";
        if (overlay != null) overlay.setVisibility(View.GONE);
    };

    private volatile String lastPkg = "";
    private File baseDir;
    private File capDir;
    private File parityDir;
    private int parityCount;
    private final Random rnd = new Random();
    private int sampleCount;
    private long lastBlockedLogMs;
    private String lastBlockedPkg = "";

    private final Runnable tickRunnable = this::tick;

    private static final String LOG_HEADER =
            "ts_ms,iso_time,filename,pkg,score,crops,p_drawings,p_hentai,p_neutral,p_porn,p_sexy,state";

    private static final class Result {
        float score;
        final float[] probs = new float[5];
        int crops;
        boolean blank; // frame was (almost) completely black
        Bitmap input;  // the exact 224x224 image fed to the model for the best crop (parity check)
    }

    // ------------------------------------------------------------ lifecycle

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        main = new Handler(Looper.getMainLooper());
        exec = Executors.newSingleThreadExecutor();
        pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        sp = getSharedPreferences("state", Context.MODE_PRIVATE);

        baseDir = getExternalFilesDir(null);
        if (baseDir == null) {
            baseDir = getFilesDir();
            Log.w(TAG, "External storage unavailable, using internal storage (adb pull will not work)");
        }
        capDir = new File(baseDir, "captures");
        capDir.mkdirs();
        parityDir = new File(baseDir, "parity");
        parityDir.mkdirs();
        String[] existing = parityDir.list((d, n) -> n.endsWith("_in.png"));
        parityCount = existing == null ? 0 : existing.length;
        try {
            new File(capDir, ".nomedia").createNewFile();
        } catch (IOException ignored) {}

        cfgFile = new File(baseDir, "config.json");
        if (!cfgFile.exists()) Cfg.writeDefaults(cfgFile);
        loadStateFromPrefs();
        setupOverlay();
        reloadConfigNow();

        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String a = intent.getAction();
                if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                    main.removeCallbacks(tickRunnable);
                    if (offStart == 0) offStart = System.currentTimeMillis();
                    exec.execute(() -> closeModel());
                } else if (Intent.ACTION_SCREEN_ON.equals(a) || Intent.ACTION_USER_PRESENT.equals(a)) {
                    if (Intent.ACTION_USER_PRESENT.equals(a) || !km.isKeyguardLocked()) endOffInterval();
                    restoreOverlay();
                    if (cfg.armed && inLockout()) {
                        main.postDelayed(() -> lockNow(), 300);
                    } else {
                        main.removeCallbacks(tickRunnable);
                        main.postDelayed(tickRunnable, 3000);
                    }
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(screenReceiver, f);
        }

        Log.i(TAG, "Monitor connected. armed=" + cfg.armed + " meter=" + Math.round(meter)
                + " data folder: " + baseDir.getAbsolutePath());
        exec.execute(this::prune);
        main.postDelayed(tickRunnable, 5000);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getPackageName() == null) return;
        String p = event.getPackageName().toString();
        if (p.startsWith("com.android.systemui") || p.equals(getPackageName())) return;
        lastPkg = p;
    }

    @Override
    public void onInterrupt() {}

    @Override
    public void onDestroy() {
        instance = null;
        saveState();
        try {
            if (screenReceiver != null) unregisterReceiver(screenReceiver);
        } catch (Exception ignored) {}
        try {
            if (wm != null && overlay != null) wm.removeView(overlay);
        } catch (Exception ignored) {}
        if (main != null) main.removeCallbacksAndMessages(null);
        if (exec != null) {
            exec.execute(() -> closeModel());
            exec.shutdown();
        }
        super.onDestroy();
    }

    // ----------------------------------------------------------- config + state

    private void reloadConfigNow() {
        cfg = Cfg.load(cfgFile);
        cfgStamp = cfgFile.lastModified();
        File ff = new File(baseDir, "font.ttf");
        typeface = Typeface.DEFAULT;
        if (ff.exists()) {
            try {
                typeface = Typeface.createFromFile(ff);
            } catch (Exception e) {
                Log.w(TAG, "font.ttf could not be loaded: " + e.getMessage());
            }
        }
        Log.i(TAG, "config loaded, armed=" + cfg.armed);
        refreshOverlay();
    }

    private void loadStateFromPrefs() {
        meter = sp.getFloat("meter", 0f);
        lastTs = sp.getLong("ts", 0L);
        level = sp.getInt("level", 0);
        overlayOn = sp.getBoolean("overlayOn", false);
        lockUntil = sp.getLong("lockUntil", 0L);
        lockTimes = sp.getString("lockTimes", "");
        stateTag = "M" + Math.round(meter) + "/L" + level;
    }

    private void saveState() {
        if (sp == null) return;
        stateTag = "M" + Math.round(meter) + "/L" + level;
        sp.edit().putFloat("meter", meter).putLong("ts", lastTs).putInt("level", level)
                .putBoolean("overlayOn", overlayOn).putLong("lockUntil", lockUntil)
                .putString("lockTimes", lockTimes).apply();
    }

    // -------------------------------------------------------------- overlay

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private void setupOverlay() {
        try {
            wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            overlay = new BlipView(this);
            overlay.setVisibility(View.GONE);
            overlayLp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            overlayLp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            overlayLp.gravity = Gravity.TOP | Gravity.RIGHT;
            wm.addView(overlay, overlayLp);
        } catch (Exception e) {
            Log.e(TAG, "overlay setup failed", e);
            overlay = null;
        }
    }

    private static boolean isHorizontalEdge(String edge) {
        return "top".equals(edge) || "bottom".equals(edge);
    }

    /** Draws the overlay in its configured place. Does nothing if it already looks exactly like this. */
    private void showStyled(String text, float sizeSp, int border, boolean dot, int dotColor, boolean breathe) {
        if (overlay == null) return;
        overlayWanted = true;
        main.removeCallbacks(hideRunnable);
        String t = text == null ? "" : text.replace("\n", " ");
        if (t.isEmpty() && !dot) dot = true;   // never leave it invisible
        boolean land = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        String key = t + "|" + sizeSp + "|" + border + "|" + dot + "|" + dotColor + "|" + breathe + "|" + land + "|" + cfgStamp;
        if (key.equals(lastStyleKey) && overlay.getVisibility() == View.VISIBLE) return; // already showing, no redraw
        boolean changed = !key.equals(lastStyleKey);
        lastStyleKey = key;

        String edge = cfg.edge == null ? "right" : cfg.edge;
        float along = isHorizontalEdge(edge) ? cfg.posXdp : cfg.posYdp;
        if (land) {
            if (!"same".equals(cfg.landscapeEdge)) {
                edge = cfg.landscapeEdge;
                along = isHorizontalEdge(edge) ? cfg.posXdp : cfg.posYdp;
            }
            if (cfg.landscapePosDp >= 0f) along = cfg.landscapePosDp;
        }
        int rot;
        if ("auto".equals(cfg.textRotation)) {
            rot = isHorizontalEdge(edge) ? 0 : -90;
        } else {
            try {
                rot = Integer.parseInt(cfg.textRotation.trim());
            } catch (Exception e) {
                rot = 0;
            }
        }
        if (rot != 0 && rot != 90 && rot != -90) rot = 0;

        int inset = dp(Math.max(0f, cfg.insetDp));      // window position: cannot go past the edge
        int nudge = dp(Math.max(0f, -cfg.insetDp));     // negative inset: slide the drawing toward the edge instead
        float nudgeX = 0f, nudgeY = 0f;
        if ("left".equals(edge)) nudgeX = -nudge;
        else if ("top".equals(edge)) nudgeY = -nudge;
        else if ("bottom".equals(edge)) nudgeY = nudge;
        else nudgeX = nudge;
        int a = dp(along);
        int g, x, y;
        switch (edge) {
            case "left":
                g = Gravity.TOP | Gravity.LEFT; x = inset; y = a; break;
            case "top":
                g = Gravity.TOP | Gravity.LEFT; x = a; y = inset; break;
            case "bottom":
                g = Gravity.BOTTOM | Gravity.LEFT; x = a; y = inset; break;
            default:
                g = Gravity.TOP | Gravity.RIGHT; x = inset; y = a; break;
        }

        float sizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, getResources().getDisplayMetrics());
        overlay.configure(t, sizePx, cfg.textColor, typeface, dot, dotColor, dp(cfg.dotDp) / 2f, rot,
                dp(cfg.paddingDp), cfg.bgColor, dp(cfg.cornerDp), border, dp(cfg.strokeDp), dp(cfg.maxLengthDp),
                nudgeX, nudgeY, cfg.shadowColor, dp(cfg.shadowRadiusDp), dp(cfg.shadowDxDp), dp(cfg.shadowDyDp),
                cfg.shadowPasses, cfg.dotReserveSpace);
        overlay.setAlpha(cfg.opacity);
        overlay.setBreathing(breathe && dot, cfg.breatheMs, cfg.breatheAmount);
        if (overlayLp.gravity != g || overlayLp.x != x || overlayLp.y != y) {
            overlayLp.gravity = g;
            overlayLp.x = x;
            overlayLp.y = y;
            try {
                wm.updateViewLayout(overlay, overlayLp);
            } catch (Exception ignored) {}
        }
        overlay.setVisibility(View.VISIBLE);
        if (changed && dot && cfg.blipCount > 0) overlay.blip(cfg.blipCount, cfg.blipMs);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);   // phone rotated: place the overlay again
        lastStyleKey = "";
        if (main != null) main.post(this::refreshOverlay);
    }

    /** Decides what the overlay shows right now. */
    private void refreshOverlay() {
        if (overlay == null) return;
        if (overlayOn) {
            String t2 = cfg.warnKeepsText || cfg.textWarn2.isEmpty() ? cfg.textOverlay : cfg.textWarn2;
            String t1 = cfg.warnKeepsText || cfg.textWarn1.isEmpty() ? cfg.textOverlay : cfg.textWarn1;
            if (level >= 3) showStyled(t2, cfg.sizeWarn2, cfg.colWarn2, cfg.dotWarn2, cfg.dotColWarn2, true);
            else if (level == 2) showStyled(t1, cfg.sizeWarn1, cfg.colWarn1, cfg.dotWarn1, cfg.dotColWarn1, true);
            else showStyled(cfg.textOverlay, cfg.sizeOverlay, cfg.colOverlay, cfg.dotOverlay, cfg.dotColOverlay, false);
        } else if (failOverlay) {
            showStyled(cfg.textBlank, cfg.sizeOverlay, cfg.colBlank, cfg.dotBlank, cfg.dotColBlank, false);
        } else {
            hideRunnable.run();
        }
    }

    /** Hidden only for the instant a screenshot is taken, so it never ends up in the scored frame. */
    private void overlayInvisibleForCapture() {
        if (overlay != null && overlayWanted) overlay.setVisibility(View.INVISIBLE);
    }

    private void restoreOverlay() {
        if (overlay != null && overlayWanted) overlay.setVisibility(View.VISIBLE);
    }

    // ------------------------------------------------------------ laptop hooks

    File configFile() {
        return cfgFile;
    }

    /** Fake scores, one per check, no screenshot taken. Lets you test the whole ladder without any image. */
    void enqueueSim(float[] values) {
        for (float v : values) simQueue.add(v);
        main.post(() -> {
            main.removeCallbacks(tickRunnable);
            main.post(tickRunnable);
        });
    }

    void clearSim() {
        simQueue.clear();
    }

    void reloadConfig() {
        main.post(this::reloadConfigNow);
    }

    void clearLockout() {
        main.post(() -> {
            lockUntil = 0;
            saveState();
            logEvent("UNLOCK", "from laptop");
        });
    }

    void afterResume() {
        main.post(() -> {
            refreshOverlay();
            main.removeCallbacks(tickRunnable);
            main.postDelayed(tickRunnable, 2000);
        });
    }

    void resetState() {
        main.post(() -> {
            meter = 0;
            level = 0;
            overlayOn = false;
            failStreak = 0;
            failOverlay = false;
            lockUntil = 0;
            lockTimes = "";                      // forget earlier locks: the next lock is the first step again
            cleanRun = 0;
            Arrays.fill(firedAt, 0L);
            lastTs = System.currentTimeMillis();
            simQueue.clear();
            saveState();
            logEvent("RESET", "from laptop");
            refreshOverlay();
            main.removeCallbacks(tickRunnable);
            main.postDelayed(tickRunnable, 2000);
        });
    }

    String statusText() {
        long lockLeft = Math.max(0, (lockUntil - System.currentTimeMillis()) / 1000);
        return "armed=" + cfg.armed + " paused=" + paused + " meter=" + Math.round(meter) + " level=" + level
                + " overlayOn=" + overlayOn + " failStreak=" + failStreak + " lockLeftSec=" + lockLeft
                + " simQueue=" + simQueue.size();
    }

    // ---------------------------------------------------------------- loop

    private void tick() {
        main.removeCallbacks(tickRunnable);
        if (cfgFile != null && cfgFile.lastModified() != cfgStamp) reloadConfigNow();
        if (paused) {
            hideRunnable.run();
            main.postDelayed(tickRunnable, 15_000);
            return;
        }
        Float fake = simQueue.poll();
        if (fake != null) {
            appendLogSim(fake);
            onScore(fake);
            return;
        }
        if (!pm.isInteractive()) {
            return; // the screen-on receiver restarts the loop
        }
        if (km.isKeyguardLocked()) {
            main.postDelayed(tickRunnable, 10_000); // state is kept; checks resume after unlock
            return;
        }
        if (cfg.armed && inLockout()) {
            lockNow();
            main.postDelayed(tickRunnable, 5_000);
            return;
        }
        endOffInterval();
        main.postDelayed(tickRunnable, 45_000); // fallback if a capture never returns
        if (cfg.hideOverlayForCapture) {
            overlayInvisibleForCapture();
            main.postDelayed(this::capture, 150);
        } else {
            capture();
        }
    }

    private void endOffInterval() {
        if (offStart > 0) {
            offAccumMs += System.currentTimeMillis() - offStart;
            offStart = 0;
        }
    }

    private void scheduleNext() {
        main.removeCallbacks(tickRunnable);
        if (!pm.isInteractive()) return;
        long sec;
        if (failStreak > 0) sec = 5;
        else if (meter <= 0.01f) sec = cfg.rateCalm;
        else if (meter <= cfg.zoneLowMax) sec = cfg.rateLow;
        else if (meter <= cfg.zoneMidMax) sec = cfg.rateMid;
        else sec = cfg.rateTop;
        main.postDelayed(tickRunnable, Math.max(sec, cfg.minIntervalSec) * 1000L);
    }

    private void capture() {
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, exec, new AccessibilityService.TakeScreenshotCallback() {
                @Override
                public void onSuccess(AccessibilityService.ScreenshotResult result) {
                    handleShot(result);
                }

                @Override
                public void onFailure(int errorCode) {
                    Log.w(TAG, "screenshot failed, code=" + errorCode);
                    // code 3 = screenshots requested too fast: not a real failure, retry shortly
                    main.post(() -> onCheckFailed("error code " + errorCode, errorCode == 3));
                }
            });
        } catch (Exception e) {
            Log.e(TAG, "capture failed", e);
            main.post(() -> onCheckFailed("capture exception", true));
        }
    }

    /** Runs on the worker thread. */
    private void handleShot(AccessibilityService.ScreenshotResult result) {
        Result res = null;
        Bitmap sw = null;
        try {
            HardwareBuffer hb = result.getHardwareBuffer();
            Bitmap hw = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
            if (hw != null) {
                sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                hw.recycle();
            }
            hb.close();
            if (sw != null) {
                res = score(sw);
                if (res != null) keepAndLog(sw, res);
            }
        } catch (Throwable t) {
            Log.e(TAG, "scoring failed", t);
        } finally {
            if (sw != null) sw.recycle();
        }
        if (res == null) {
            main.post(this::restoreOverlay); // no model or no frame: change nothing, the fallback tick retries
        } else if (res.blank) {
            main.post(() -> onCheckFailed("blank/black frame", false));
        } else {
            final float fs = res.score;
            main.post(() -> onScore(fs));
        }
    }

    // ------------------------------------------------------------ the meter

    private String f2(float v) {
        return String.format(Locale.US, "%.2f", v);
    }

    private float bump(float m, float s) {
        if (s >= cfg.thrTop) return Math.min(cfg.capTop, m + cfg.dTop);
        if (s >= cfg.thrHigh) return m < cfg.capHigh ? Math.min(cfg.capHigh, m + cfg.dHigh) : m;
        if (s >= cfg.thrMid) return m < cfg.capMid ? Math.min(cfg.capMid, m + cfg.dMid) : m;
        if (s < cfg.thrClean) return Math.max(0f, m + cfg.dClean);
        return m;
    }

    private void onScore(float s) {
        restoreOverlay();
        long now = System.currentTimeMillis();
        if (lastTs > 0 && now > lastTs) {
            long gap = now - lastTs;
            long offMs = offAccumMs + (offStart > 0 ? now - offStart : 0);
            if (gap > 120_000L) offMs = Math.max(offMs, gap - 60_000L); // long gap with no record (restart): count it as off
            offMs = Math.min(offMs, gap);
            long onMs = gap - offMs;
            meter = Math.max(0f, meter - cfg.decayPerMinScreenOff * (offMs / 60000f)
                    - cfg.decayPerMinScreenOn * (onMs / 60000f));
        }
        offAccumMs = 0;
        if (offStart > 0) offStart = now;
        lastTs = now;
        failStreak = 0;
        failOverlay = false;

        cleanRun = s < cfg.overlayClearBelow ? cleanRun + 1 : 0;
        float before = meter;
        meter = bump(meter, s);
        Log.i(TAG, "score=" + f2(s) + " meter " + Math.round(before) + " -> " + Math.round(meter));
        appendMeter(now, s, before, meter);

        evaluate(now, s);
        saveState();
        refreshOverlay();
        scheduleNext();
    }

    private void onCheckFailed(String why, boolean transientFail) {
        restoreOverlay();
        if (!pm.isInteractive()) return;
        main.removeCallbacks(tickRunnable);
        if (transientFail) {
            main.postDelayed(tickRunnable, 2000);
            return;
        }
        failStreak++;
        noteBlocked(why);
        if (failStreak >= cfg.failChecksForOverlay && !failOverlay) {
            failOverlay = true;
            logEvent("FAIL_OVERLAY_ON", why);
        }
        refreshOverlay();
        scheduleNext();
    }

    /** Moves the level up or down and fires each step once per climb. */
    private void evaluate(long now, float s) {
        float[] t = {cfg.tOverlay, cfg.tWarn1, cfg.tWarn2, cfg.tLock};
        while (level < 4 && meter >= t[level]) {
            int next = level + 1;
            // time between steps does not depend on how fast checks run
            if (next == 3 && now - firedAt[2] < cfg.gapWarn2Sec * 1000L) break;
            if (next == 4 && now - firedAt[3] < cfg.gapLockSec * 1000L) break;
            level = next;
            firedAt[level] = now;
            if (fire(level, now)) return;
        }
        while (level > 0 && meter <= t[level - 1] - cfg.rearmDrop) level--;

        if (overlayOn) {
            boolean runDone = cleanRun >= cfg.overlayClearChecks
                    && now - overlayShownAt >= cfg.overlayMinShowSec * 1000L;
            if (meter <= cfg.overlayClearAt || runDone) {
                overlayOn = false;
                logEvent("OVERLAY_OFF", runDone ? "unflagged run" : "meter " + Math.round(meter));
            }
        } else if (level >= 1 && s >= cfg.thrMid) {
            overlayOn = true;                 // flagged again while the meter is still high: show at once
            overlayShownAt = now;
            logEvent("OVERLAY_ON", "again, meter " + Math.round(meter));
        }
    }

    /** Returns true when the lock reset the state. */
    private boolean fire(int lv, long now) {
        switch (lv) {
            case 1:
                overlayOn = true;
                overlayShownAt = now;
                logEvent("OVERLAY_ON", "meter " + Math.round(meter));
                return false;
            case 2:
                logEvent("WARN1", "meter " + Math.round(meter));
                return false;
            case 3:
                logEvent("WARN2", "meter " + Math.round(meter));
                if (!cfg.armed) {
                    logEvent("WOULD_HOME", "not armed");
                } else if (inCall()) {
                    logEvent("HOME_SKIPPED", "call in progress");
                } else {
                    performGlobalAction(GLOBAL_ACTION_HOME);
                    logEvent("HOME", "sent home");
                }
                return false;
            default:
                int minutes = nextLockMinutes(now);
                recordLock(now);
                if (!cfg.armed) {
                    logEvent("WOULD_LOCK", minutes + " min (not armed)");
                } else if (inCall()) {
                    logEvent("LOCK_SKIPPED", "call in progress");
                } else {
                    lockUntil = now + minutes * 60_000L;
                    logEvent("LOCK", minutes + " min");
                    lockNow();
                }
                meter = cfg.postLockMeter;
                level = 0;
                overlayOn = false;
                lastTs = now;
                return true;
        }
    }

    // ------------------------------------------------------------ lock helpers

    private boolean inCall() {
        int m = am.getMode();
        return m == AudioManager.MODE_RINGTONE || m == AudioManager.MODE_IN_CALL
                || m == AudioManager.MODE_IN_COMMUNICATION;
    }

    private boolean inLockout() {
        return System.currentTimeMillis() < lockUntil;
    }

    private void lockNow() {
        if (inCall()) {
            logEvent("LOCK_SKIPPED", "call in progress");
            return;
        }
        performGlobalAction(GLOBAL_ACTION_HOME);
        main.postDelayed(() -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN), 400);
    }

    private ArrayList<Long> recentLocks(long now) {
        ArrayList<Long> keep = new ArrayList<>();
        long window = cfg.lockWindowHours * 3_600_000L;
        if (!lockTimes.isEmpty()) {
            for (String s : lockTimes.split(",")) {
                try {
                    long v = Long.parseLong(s);
                    if (now - v < window) keep.add(v);
                } catch (Exception ignored) {}
            }
        }
        return keep;
    }

    private int nextLockMinutes(long now) {
        int n = recentLocks(now).size();
        int[] mins = cfg.lockMinutes;
        return mins[Math.min(n, mins.length - 1)];
    }

    private void recordLock(long now) {
        ArrayList<Long> keep = recentLocks(now);
        keep.add(now);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < keep.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(keep.get(i));
        }
        lockTimes = sb.toString();
    }

    // ------------------------------------------------------------------ logging

    /** Screenshot refused or blank: logged once per app per 5 minutes so you can see which apps hide their screen. */
    private void noteBlocked(String why) {
        long now = System.currentTimeMillis();
        String pkg = lastPkg;
        if (!pkg.equals(lastBlockedPkg) || now - lastBlockedLogMs > 300_000L) {
            lastBlockedPkg = pkg;
            lastBlockedLogMs = now;
            logEvent("SCREENSHOT_BLOCKED", why + " in " + pkg + " (no score for this check)");
        }
    }

    private void logEvent(String event, String detail) {
        Log.w(TAG, "EVENT " + event + " " + detail);
        final long now = System.currentTimeMillis();
        final String line = now + "," + iso(now) + "," + event + "," + level + "," + Math.round(meter) + ",\""
                + detail.replace("\"", "'") + "\"," + lastPkg;
        if (exec != null && !exec.isShutdown()) {
            exec.execute(() -> appendCsv(new File(baseDir, "events.csv"),
                    "ts_ms,iso_time,event,level,meter,detail,pkg", line));
        }
    }

    private void appendMeter(long now, float score, float before, float after) {
        final String line = now + "," + iso(now) + "," + String.format(Locale.US, "%.4f", score) + ","
                + String.format(Locale.US, "%.1f", before) + "," + String.format(Locale.US, "%.1f", after) + "," + level;
        if (exec != null && !exec.isShutdown()) {
            exec.execute(() -> appendCsv(new File(baseDir, "meter.csv"),
                    "ts_ms,iso_time,score,meter_before,meter_after,level", line));
        }
    }

    private void appendLogSim(float score) {
        final long now = System.currentTimeMillis();
        final String line = now + "," + iso(now) + ",," + lastPkg + "," + String.format(Locale.US, "%.4f", score)
                + ",0,0,0,0,0,0," + stateTag + "(sim)";
        exec.execute(() -> appendCsv(new File(baseDir, "log.csv"), LOG_HEADER, line));
    }

    // ------------------------------------------------------- review capture

    /** Worker thread. */
    private void keepAndLog(Bitmap sw, Result res) {
        long now = System.currentTimeMillis();
        String fname = "";
        boolean keep = res.score >= SAVE_AT_OR_ABOVE
                || (RANDOM_SAVE_ONE_IN > 0 && rnd.nextInt(RANDOM_SAVE_ONE_IN) == 0);
        if (keep) {
            fname = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date(now))
                    + "_s" + Math.round(res.score * 100) + ".jpg";
            if (!saveJpeg(sw, new File(capDir, fname))) fname = "";
        }
        if (res.input != null && !fname.isEmpty() && parityCount < PARITY_MAX) {
            File pf = new File(parityDir, fname.replace(".jpg", "_in.png"));
            try (FileOutputStream po = new FileOutputStream(pf)) {
                res.input.compress(Bitmap.CompressFormat.PNG, 100, po);
                parityCount++;
            } catch (Exception e) {
                Log.e(TAG, "could not save parity input", e);
            }
        }
        if (res.input != null) {
            res.input.recycle();
            res.input = null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(now).append(',').append(iso(now)).append(',').append(fname).append(',')
          .append(lastPkg).append(',').append(String.format(Locale.US, "%.4f", res.score)).append(',')
          .append(res.crops);
        for (float p : res.probs) sb.append(',').append(String.format(Locale.US, "%.4f", p));
        sb.append(',').append(stateTag);
        appendCsv(new File(baseDir, "log.csv"), LOG_HEADER, sb.toString());
        if ((++sampleCount % 50) == 0) prune();
    }

    private boolean saveJpeg(Bitmap sw, File f) {
        Bitmap small = null;
        try {
            float scale = (float) MAX_SIDE / Math.max(sw.getWidth(), sw.getHeight());
            int nw = Math.max(1, Math.round(sw.getWidth() * scale));
            int nh = Math.max(1, Math.round(sw.getHeight() * scale));
            small = Bitmap.createScaledBitmap(sw, nw, nh, true);
            try (FileOutputStream out = new FileOutputStream(f)) {
                small.compress(Bitmap.CompressFormat.JPEG, 70, out);
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "could not save capture", e);
            return false;
        } finally {
            if (small != null && small != sw) small.recycle();
        }
    }

    private void appendCsv(File f, String header, String line) {
        try {
            boolean isNew = !f.exists() || f.length() == 0;
            try (FileWriter w = new FileWriter(f, true)) {
                if (isNew) w.write(header + "\n");
                w.write(line + "\n");
            }
        } catch (Exception e) {
            Log.e(TAG, "log write failed", e);
        }
    }

    /** Keeps the capture folder small: drops old files, then the oldest beyond MAX_FILES. */
    private void prune() {
        try {
            File[] all = capDir.listFiles((d, n) -> n.endsWith(".jpg"));
            if (all == null) return;
            ArrayList<File> list = new ArrayList<>(Arrays.asList(all));
            Collections.sort(list, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            long cutoff = System.currentTimeMillis() - MAX_AGE_MS;
            int i = 0;
            while (i < list.size() && (list.get(i).lastModified() < cutoff || list.size() - i > MAX_FILES)) {
                list.get(i).delete();
                i++;
            }
        } catch (Exception e) {
            Log.e(TAG, "prune failed", e);
        }
    }

    private static String iso(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(ms));
    }

    // ---------------------------------------------------------------- model

    private Interpreter getInterp() {
        if (interp != null) return interp;
        try {
            Interpreter.Options o = new Interpreter.Options();
            o.setNumThreads(2);
            interp = new Interpreter(loadModel(), o);
            if (input == null) {
                input = ByteBuffer.allocateDirect(SIZE * SIZE * 3 * 4).order(ByteOrder.nativeOrder());
            }
            Log.i(TAG, "model loaded, input shape="
                    + Arrays.toString(interp.getInputTensor(0).shape())
                    + " output shape=" + Arrays.toString(interp.getOutputTensor(0).shape()));
        } catch (Exception e) {
            if (!modelErrorLogged) {
                Log.e(TAG, "model could not be loaded (is " + MODEL_FILE + " in assets?)", e);
                modelErrorLogged = true;
            }
            interp = null;
        }
        return interp;
    }

    private MappedByteBuffer loadModel() throws IOException {
        AssetFileDescriptor fd = getAssets().openFd(MODEL_FILE);
        FileInputStream in = new FileInputStream(fd.getFileDescriptor());
        FileChannel ch = in.getChannel();
        return ch.map(FileChannel.MapMode.READ_ONLY, fd.getStartOffset(), fd.getDeclaredLength());
    }

    private void closeModel() {
        if (interp != null) {
            interp.close();
            interp = null;
        }
    }

    private float lastMean;

    private float[] runOne(Interpreter in, Bitmap scaled) {
        int[] px = new int[SIZE * SIZE];
        scaled.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE);
        long sum = 0;
        for (int p : px) sum += ((p >> 16) & 0xFF) + ((p >> 8) & 0xFF) + (p & 0xFF);
        lastMean = sum / (3f * px.length);
        input.rewind();
        for (int p : px) {
            input.putFloat(((p >> 16) & 0xFF) / 255f);
            input.putFloat(((p >> 8) & 0xFF) / 255f);
            input.putFloat((p & 0xFF) / 255f);
        }
        input.rewind();
        float[][] out = new float[1][5];
        in.run(input, out);
        return out[0];
    }

    /**
     * Tall phone screenshots: three overlapping square crops, keep the highest unsafe score.
     * Other frames (including landscape video): the whole frame squashed to the model size.
     */
    private Result score(Bitmap full) {
        Interpreter in = getInterp();
        if (in == null) return null;
        int w = full.getWidth();
        int h = full.getHeight();
        ArrayList<Bitmap> inputs = new ArrayList<>();
        if (h > w * 1.3f) {
            int[] tops = {0, (h - w) / 2, h - w};
            for (int top : tops) {
                Bitmap crop = Bitmap.createBitmap(full, 0, top, w, w);
                Bitmap sc = downscale(crop, SIZE);
                if (crop != full && crop != sc) crop.recycle();
                inputs.add(sc);
            }
        } else {
            inputs.add(downscale(full, SIZE));
        }
        Result best = new Result();
        best.crops = inputs.size();
        best.score = -1f;
        float maxMean = 0f;
        for (Bitmap b : inputs) {
            float[] p = runOne(in, b);
            maxMean = Math.max(maxMean, lastMean);
            float unsafe = p[PORN] + p[HENTAI] + WEIGHT * p[SEXY];
            if (unsafe > 1f) unsafe = 1f;
            if (unsafe > best.score) {
                best.score = unsafe;
                System.arraycopy(p, 0, best.probs, 0, 5);
                if (parityCount < PARITY_MAX) {
                    if (best.input != null) best.input.recycle();
                    best.input = b.copy(Bitmap.Config.ARGB_8888, false);
                }
            }
            if (b != full) b.recycle();
        }
        best.blank = maxMean < 6f;
        return best;
    }

    /** Halves step by step, then makes the final jump. Avoids the jagged aliasing of one big bilinear resize. */
    private static Bitmap downscale(Bitmap src, int target) {
        Bitmap cur = src;
        while (cur.getWidth() >= target * 2 && cur.getHeight() >= target * 2) {
            Bitmap next = Bitmap.createScaledBitmap(cur, cur.getWidth() / 2, cur.getHeight() / 2, true);
            if (cur != src) cur.recycle();
            cur = next;
        }
        Bitmap out = Bitmap.createScaledBitmap(cur, target, target, true);
        if (cur != src && cur != out) cur.recycle();
        return out;
    }
}
