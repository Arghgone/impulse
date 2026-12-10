package com.dnslock.monitor;

import android.graphics.Color;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;

/**
 * Every tunable number and look setting. Lives in config.json in the app's data folder:
 * change it with `adb push`, or one key at a time with the control command. No rebuild needed.
 * JSON key = field name below. Colours are "#RRGGBB" or "#AARRGGBB".
 */
final class Cfg {
    // ---- lock behaviour ----
    boolean armed = false;            // false: warn2 (Home) and lock are only logged as WOULD_HOME / WOULD_LOCK

    // ---- texts ----
    String textOverlay = "Astagfirullah";
    boolean warnKeepsText = true;     // true: warn 1 / warn 2 keep textOverlay and add their dot beside it
    String textWarn1 = "";            // used only when warnKeepsText is false (empty = dot only)
    String textWarn2 = "";
    String textBlank = "";

    // ---- look ----
    float opacity = 0.8f;
    float sizeOverlay = 6.5f, sizeWarn1 = 6.5f, sizeWarn2 = 6.5f;   // sp
    int textColor = 0xFFFFFFFF, bgColor = 0x00000000;   // white text, no background box
    int shadowColor = 0xFF000000;     // black shadow keeps the text readable on light and dark backgrounds
    float shadowRadiusDp = 2.5f;      // 0 = no shadow
    int shadowPasses = 2;             // more passes = stronger halo
    float shadowDxDp = 0f, shadowDyDp = 0f;
    int colOverlay = 0xFFFFAA00, colWarn1 = 0xFFFF6A00, colWarn2 = 0xFFE64646, colBlank = 0xFF888888;   // border colours
    float cornerDp = 0f, paddingDp = 0f;
    // placement: the overlay sits on one screen edge, e.g. on top of the quick sidebar strip
    String edge = "right";            // right | left | top | bottom
    float insetDp = -5f;              // distance in from that edge. NEGATIVE = slide the drawing toward the edge inside the view
                                      // (the window itself cannot go past the edge), e.g. -2 or -3 to sit flush
    float posYdp = 250f;              // position along a left/right edge, measured from the top
    float posXdp = 0f;                // position along a top/bottom edge, measured from the left
    String textRotation = "90";       // auto | 0 | 90 | -90 (auto: -90 on left/right edges, flat on top/bottom)
    String landscapeEdge = "same";    // when the phone is sideways: same | right | left | top | bottom
    float landscapePosDp = 50f;       // when sideways: position along the edge, -1 = same as portrait
    float maxLengthDp = 140f;         // longer text is cut with ...
    float strokeDp = 0f;              // border width, 0 = none (border colour = colOverlay / colWarn1 / ...)
    // dot ("blip") instead of or next to the text
    float dotDp = 5f;
    boolean dotReserveSpace = true;   // keep the dot's space even when no dot shows, so the text never moves when a warning appears
    boolean dotOverlay = false, dotWarn1 = true, dotWarn2 = true, dotBlank = true;
    int dotColOverlay = 0xFFFFAA00, dotColWarn1 = 0xFFFF8C00, dotColWarn2 = 0xFFE53935, dotColBlank = 0xFF9E9E9E;
    int breatheMs = 1800;             // slow pulse of the dot while warn 1 / warn 2 is showing (0 = off)
    float breatheAmount = 0.25f;      // how much the dot swells and fades (0 to 0.4)
    int blipCount = 2, blipMs = 300;  // pulses when the overlay appears or changes (0 = no pulse)

    // ---- score bands ----
    float thrClean = 0.3f, thrMid = 0.5f, thrHigh = 0.7f, thrTop = 0.9f;
    float dClean = -5f, dMid = 5f, dHigh = 10f, dTop = 15f;       // meter change per check
    float capMid = 20f, capHigh = 50f, capTop = 100f;             // a band can only raise the meter up to this

    // ---- ladder ----
    float tOverlay = 50f, tWarn1 = 65f, tWarn2 = 80f, tLock = 95f;   // reached or exceeded
    float rearmDrop = 10f;            // a step re-arms when the meter falls this far below it
    float overlayClearAt = 20f;       // overlay disappears at or below this
    float decayPerMinScreenOn = 0f;   // meter loss per minute while the screen is on and unlocked
    float decayPerMinScreenOff = 10f; // meter loss per minute while the screen is off or locked
    int overlayClearChecks = 3;       // overlay hides after this many unflagged checks in a row ...
    float overlayClearBelow = 0.5f;   // ... where unflagged means score below this
    int overlayMinShowSec = 10;       // ... and it has been showing at least this long
    boolean hideOverlayForCapture = false;   // true = overlay blinks off for a moment at every check (not recommended)
    int gapWarn2Sec = 10;             // warn 2 fires at least this long after warn 1
    int gapLockSec = 15;              // lock fires at least this long after warn 2 (your time to step away)

    // ---- check rate (seconds) by meter zone ----
    int rateCalm = 60, rateLow = 15, rateMid = 5, rateTop = 5;
    float zoneLowMax = 29f, zoneMidMax = 64f;     // meter 0 = calm, up to zoneLowMax = low, up to zoneMidMax = mid, above = top
    int minIntervalSec = 4;

    // ---- lock ----
    int[] lockMinutes = {5, 10, 20, 40};          // 1st, 2nd, 3rd, 4th+ lock inside the window
    int lockWindowHours = 24;
    float postLockMeter = 20f;

    // ---- failed or black screenshots ----
    int failChecksForOverlay = 2;

    private static final String TAG = "DnsLockMon";

    static boolean isColor(String name) {
        return name.equals("textColor") || name.equals("bgColor") || name.equals("shadowColor") || name.startsWith("col") || name.startsWith("dotCol");
    }

    static Cfg load(File f) {
        Cfg c = new Cfg();
        if (f == null || !f.exists()) return c;
        try {
            JSONObject j = new JSONObject(read(f));
            for (Field fld : Cfg.class.getDeclaredFields()) {
                if (Modifier.isStatic(fld.getModifiers())) continue;
                String k = fld.getName();
                if (!j.has(k)) continue;
                try {
                    Class<?> t = fld.getType();
                    if (t == boolean.class) {
                        fld.setBoolean(c, j.getBoolean(k));
                    } else if (t == float.class) {
                        fld.setFloat(c, (float) j.getDouble(k));
                    } else if (t == int.class) {
                        fld.setInt(c, isColor(k) ? Color.parseColor(j.getString(k)) : j.getInt(k));
                    } else if (t == String.class) {
                        fld.set(c, j.getString(k));
                    } else if (t == int[].class) {
                        JSONArray a = j.getJSONArray(k);
                        int[] r = new int[a.length()];
                        for (int i = 0; i < r.length; i++) r[i] = a.getInt(i);
                        if (r.length > 0) fld.set(c, r);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "config: ignoring bad value for " + k + ": " + e.getMessage());
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "config.json unreadable, using defaults: " + e.getMessage());
        }
        return c;
    }

    JSONObject toJson() throws Exception {
        JSONObject j = new JSONObject();
        for (Field fld : Cfg.class.getDeclaredFields()) {
            if (Modifier.isStatic(fld.getModifiers())) continue;
            String k = fld.getName();
            Class<?> t = fld.getType();
            if (t == boolean.class) {
                j.put(k, fld.getBoolean(this));
            } else if (t == float.class) {
                j.put(k, Double.parseDouble(Float.toString(fld.getFloat(this))));
            } else if (t == int.class) {
                if (isColor(k)) j.put(k, String.format("#%08X", fld.getInt(this)));
                else j.put(k, fld.getInt(this));
            } else if (t == String.class) {
                j.put(k, (String) fld.get(this));
            } else if (t == int[].class) {
                JSONArray a = new JSONArray();
                for (int v : (int[]) fld.get(this)) a.put(v);
                j.put(k, a);
            }
        }
        return j;
    }

    static void writeDefaults(File f) {
        try {
            write(f, new Cfg().toJson().toString(2));
        } catch (Exception e) {
            Log.e(TAG, "could not write default config", e);
        }
    }

    /** Sets one key in config.json. Returns null on success, or an error text. */
    static String setKey(File f, String key, String raw) {
        try {
            Field fld = null;
            for (Field x : Cfg.class.getDeclaredFields()) {
                if (x.getName().equals(key) && !Modifier.isStatic(x.getModifiers())) fld = x;
            }
            if (fld == null) return "unknown key: " + key;
            JSONObject j = f.exists() ? new JSONObject(read(f)) : new Cfg().toJson();
            Class<?> t = fld.getType();
            if (t == boolean.class) {
                j.put(key, Boolean.parseBoolean(raw));
            } else if (t == float.class) {
                j.put(key, Double.parseDouble(raw));
            } else if (t == int.class) {
                if (isColor(key)) {
                    Color.parseColor(raw);
                    j.put(key, raw);
                } else {
                    j.put(key, Integer.parseInt(raw));
                }
            } else if (t == int[].class) {
                j.put(key, new JSONArray(raw));
            } else {
                j.put(key, raw.equals("@empty") ? "" : raw.replace("\\n", "\n"));
            }
            write(f, j.toString(2));
            return null;
        } catch (Exception e) {
            return "bad value: " + e.getMessage();
        }
    }

    private static String read(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }

    private static void write(File f, String s) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }
}
