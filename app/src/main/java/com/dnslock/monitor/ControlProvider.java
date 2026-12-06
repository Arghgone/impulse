package com.dnslock.monitor;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.util.Log;

/**
 * Laptop-only controls (callers other than the adb shell are rejected).
 *   status                              current state
 *   simulate --arg 0.95,0.95,0.2        feed fake scores, one per check, no screenshot (tests the ladder with no image)
 *   simulate --arg off                  clear the fake-score queue
 *   set --arg KEY --extra value:s:VAL   change one setting in config.json (see README for keys), applies at once
 *   reload                              re-read config.json after you pushed a new one
 *   reset                               meter back to 0, overlay off, lockout cleared
 *   unlock                              clear a running lockout only
 *   pause / resume                      stop or restart all checks
 * Example:
 *   adb shell "content call --uri content://com.dnslock.monitor.control --method simulate --arg 0.95,0.95,0.95,0.95"
 */
public class ControlProvider extends ContentProvider {
    private static final String TAG = "DnsLockMon";
    private static final int SHELL_UID = 2000;

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        int uid = Binder.getCallingUid();
        Bundle out = new Bundle();
        if (uid != SHELL_UID && uid != 0) {
            Log.w(TAG, "control call rejected, uid=" + uid);
            return null;
        }
        ScreenWatchService svc = ScreenWatchService.instance;
        if (svc == null) {
            out.putString("error", "service not running (is accessibility switched on?)");
            return out;
        }
        if (method == null) {
            out.putString("error", "no method");
            return out;
        }
        switch (method) {
            case "status":
                out.putString("status", svc.statusText());
                break;
            case "simulate":
                if (arg == null || arg.equals("off")) {
                    svc.clearSim();
                    out.putString("ok", "simulation cleared");
                    break;
                }
                try {
                    String[] parts = arg.split(",");
                    float[] vals = new float[parts.length];
                    for (int i = 0; i < parts.length; i++) {
                        vals[i] = Float.parseFloat(parts[i].trim());
                        if (vals[i] < 0f || vals[i] > 1f) throw new NumberFormatException("range");
                    }
                    svc.enqueueSim(vals);
                    out.putString("ok", "queued " + vals.length + " fake scores");
                } catch (Exception e) {
                    out.putString("error", "use numbers between 0 and 1, comma separated");
                }
                break;
            case "set": {
                String v = extras != null ? extras.getString("value") : null;
                if (arg == null || v == null) {
                    out.putString("error", "need --arg KEY and --extra value:s:VALUE");
                    break;
                }
                String err = Cfg.setKey(svc.configFile(), arg, v);
                if (err != null) {
                    out.putString("error", err);
                } else {
                    svc.reloadConfig();
                    out.putString("ok", arg + "=" + v);
                }
                break;
            }
            case "reload":
                svc.reloadConfig();
                out.putString("ok", "config reloaded");
                break;
            case "reset":
                svc.resetState();
                out.putString("ok", "reset");
                break;
            case "unlock":
                svc.clearLockout();
                out.putString("ok", "lockout cleared");
                break;
            case "pause":
                ScreenWatchService.paused = true;
                out.putString("ok", "paused: no checks, no overlay");
                break;
            case "resume":
                ScreenWatchService.paused = false;
                svc.afterResume();
                out.putString("ok", "resumed");
                break;
            default:
                out.putString("error", "unknown method");
        }
        return out;
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
