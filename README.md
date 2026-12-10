# DNS Monitor: meter version (standalone test build)

Plain text reminder when content looks unsafe, Home and lock only after sustained explicit content.
No device owner, no reset. Install, change, reinstall, uninstall any time.
Warn 2 (Home) and the lock only LOG what they would do (`WOULD_HOME`, `WOULD_LOCK`) until you set `armed` to true.

## 1. Build and install
1. Rename your `nsfw_2_.tflite` to `nsfw.tflite` and put it in `app/src/main/assets/`.
2. New GitHub repo, upload everything (keep `.github`). Actions > Build APK > download `dnslock-monitor-apk`.
   Optional: the four signing secrets from the v3 README let new builds install over old ones without uninstalling.
3. `adb install app-debug.apk`  (use `-r` to update when signed with the same key)
4. Phone: Settings > Apps > DNS Monitor > menu > "Allow restricted settings" (if shown), then
   Settings > Accessibility > DNS Monitor (test) > on.
5. `adb logcat -s DnsLockMon` should show "Monitor connected", "model loaded", then `score=... meter a -> b` lines.

## 2. How it works
Every check turns the screenshot score (porn + hentai + 0.5 x sexy, highest crop) into points on ONE meter:

| Score | Meter change | Can raise the meter only up to |
|---|---|---|
| 0.9 or more | +15 | 100 |
| 0.7 to 0.9 | +10 | 50 |
| 0.5 to 0.7 | +5 | 20 |
| 0.3 to 0.5 | 0 | |
| under 0.3 | -5 | |
| black or failed screenshot | 0 | |

The meter survives screen-off, lock and Home. It does NOT decay while the screen is on (only checks move it); while the screen is off or locked it loses 10 points a minute (`decayPerMinScreenOn` = 0, `decayPerMinScreenOff` = 10).

| Meter reaches or exceeds | Happens (once per climb; re-arms 10 points lower) |
|---|---|
| 50 | overlay text appears |
| 65 | warn 1: stronger text |
| 80 | warn 2: Home (only when armed), at least 10 s after warn 1 (`gapWarn2Sec`) |
| 95 | lock: Home + screen lock, re-locked on wake (only when armed), never during a call, at least 15 s after warn 2 (`gapLockSec`) |

Lock length 5 min, then 10, 20, 40 for repeats within 24 h. After a lock the meter goes to 20.

Check rate by meter: 0 = every 60 s, 1-29 = 15 s, 30 and up = 5 s. The grace time before warn 2 and the lock now comes from the minimum gaps above, not from slow checks.
**Overlay:** it hides after 3 unflagged checks in a row (score under 0.5, `overlayClearChecks` / `overlayClearBelow`) once it has been showing at least 10 s (`overlayMinShowSec`), or when the meter falls to 20. If a flagged check (0.5+) arrives while the meter is still high, it comes straight back. It no longer blinks at each check (`hideOverlayForCapture` = false).

Nothing runs while the screen is off or locked. A second failed or black screenshot in a row shows the overlay
(text `textBlank`) every check until a readable frame arrives (checks every 5 s meanwhile).

## 3. Change anything from the laptop, no rebuild
All settings live in `config.json` (created on first start; defaults in `tools/config.default.json`).

One key at a time, applies immediately:
    adb shell "content call --uri content://com.dnslock.monitor.control --method set --arg textOverlay --extra value:s:Alhamdulillah"
    adb shell "content call --uri content://com.dnslock.monitor.control --method set --arg tLock --extra value:s:90"
    adb shell "content call --uri content://com.dnslock.monitor.control --method set --arg armed --extra value:s:true"

Or edit a whole file: pull it, edit, push it back (it reloads by itself within a minute, or run `reload`):
    adb pull /sdcard/Android/data/com.dnslock.monitor/files/config.json
    adb push config.json /sdcard/Android/data/com.dnslock.monitor/files/config.json
Custom font: push a font as `font.ttf` into the same folder, then `reload`.

Keys (JSON key = name):
- Texts: textOverlay, textWarn1, textWarn2, textBlank   (in the file use \n for a new line)
- Look: opacity (0-1), sizeOverlay / sizeWarn1 / sizeWarn2 (sp), textColor, bgColor, shadowColor / shadowRadiusDp / shadowPasses / shadowDxDp / shadowDyDp, cornerDp, paddingDp, strokeDp (border width, 0 = none),
  colOverlay / colWarn1 / colWarn2 / colBlank (border colours, only used when strokeDp > 0). Colours are "#RRGGBB" or "#AARRGGBB".
- Placement: edge (right | left | top | bottom), insetDp (distance in from the edge), posYdp (position along a left/right edge, from the top),
  posXdp (along a top/bottom edge, from the left), textRotation (auto | 0 | 90 | -90), maxLengthDp (longer text is cut with ...),
  landscapeEdge (same | right | left | top | bottom) and landscapePosDp (-1 = same) for when the phone is sideways
- Dots (the "blip"): dotDp (size), dotOverlay / dotWarn1 / dotWarn2 / dotBlank (true/false), dotColOverlay / dotColWarn1 / dotColWarn2 / dotColBlank,
  blipCount (pulses when it appears or changes, 0 = none), blipMs, breatheMs (slow swell of the dot while warn 1 / warn 2 shows, 0 = off), breatheAmount (0 to 0.4)
- Empty text: use the value @empty, e.g. `--arg textWarn1 --extra value:s:@empty` (a dot with no text)
- Score bands: thrClean thrMid thrHigh thrTop, dClean dMid dHigh dTop, capMid capHigh capTop
- Ladder: tOverlay tWarn1 tWarn2 tLock, rearmDrop, overlayClearAt, gapWarn2Sec, gapLockSec
- Decay: decayPerMinScreenOn, decayPerMinScreenOff
- Overlay clearing: overlayClearChecks, overlayClearBelow, overlayMinShowSec, hideOverlayForCapture
- Rates (seconds): rateCalm rateLow rateMid rateTop, zoneLowMax, zoneMidMax, minIntervalSec
- Lock: armed, lockMinutes (list), lockWindowHours, postLockMeter
- failChecksForOverlay (default 2)

Other commands (`--method`): status, reload, reset (meter 0, overlay off, running lockout cleared AND the 24 h lock history forgotten, so the next lock is 5 min again), unlock (clear a running lockout only),
pause, resume, simulate.

## 3b. Overlay on top of the side strip
The overlay is one small view on a screen edge. Text is drawn rotated along the edge (not stacked letters), measured after
rotation so nothing is clipped. Warnings add a dot BESIDE the same text (the text does not change), and the dot pulses ("blip")
when it appears or changes. White text with a black shadow stays readable on the light strip and on dark or bright apps.
Settings (one `set` command each, applies at once):
    set textOverlay Mustafa        the text that stays visible; warn 1 and warn 2 keep it and add a dot (warnKeepsText = true)
    set edge right                 right | left | top | bottom
    set posYdp 250                 position along a left/right edge (dp from the top); posXdp along a top/bottom edge
    set textRotation 90            auto | 0 | 90 | -90
    set paddingDp 0
    set insetDp -3                 NEGATIVE slides the drawing toward the edge inside the view (the window itself cannot pass the edge),
                                   so the text can sit flush. Positive moves it in from the edge.
    set landscapePosDp 50          position when the phone is sideways (landscapeEdge to change the edge, default same)
    set textColor #FFFFFFFF
    set shadowRadiusDp 2.5         0 = no shadow; shadowPasses 1-4 = stronger halo; shadowColor, shadowDxDp, shadowDyDp
    set dotDp 5                    dot size; dotReserveSpace true = the dot's space is always kept, so the text never moves when a warning appears; dotWarn1 / dotWarn2 true/false; dotColWarn1 / dotColWarn2; blipCount 0 = no pulse
    set warnKeepsText false        warn 1 / warn 2 use textWarn1 / textWarn2 instead (use `@empty` for a dot only)
If the phone draws the strip above the overlay, the text hides behind it: tell me and we will try another window type.

## 3c. Control panel (no terminal needed)
`tools/control_ui.py` is a small local web page that runs all these adb commands for you. Needs Python 3.8+ and adb.
Windows: double-click `tools/start_control.bat`. Elsewhere: `python tools/control_ui.py` (`--adb C:\path\adb.exe` if adb is not on PATH).
It opens a page in your browser with:
- phone connection check, Install / update APK (`adb install -r`), buttons that open the Accessibility settings and the app-info page on the phone,
  and "Switch accessibility ON/OFF (adb)"
- Status, Reload, Unlock, Pause, Resume, Reset and Simulate (with presets)
- toggles, sliders, text boxes, colour picker and dropdowns for the look and placement. Every change goes to the phone as you move it
  and values are read back from the phone's config.json ("Reload values from phone")
- Back up / restore config, and copy the logs and captures to your laptop
It listens only on 127.0.0.1, every request needs a random token created at start, and only the commands above can be run.
Arming the lock asks for confirmation.

## 4. Test with no adult content
Fake scores, one per check, no screenshot. Keep the phone unlocked with the screen on:
    adb shell "content call --uri content://com.dnslock.monitor.control --method simulate --arg 0.95,0.95,0.95,0.95,0.95,0.95,0.95"
Walks the whole ladder (overlay, warn 1, warn 2, lock). Cancel with `--arg off`, then `--method reset`.
`--arg 0.8,0.8,0.8,0.8,0.8,0.8,0.8` shows suggestive content stopping at the overlay.
Real images: DNS only blocks the web, so open pictures from the phone gallery.
Fake-score rows are marked "(sim)" in log.csv and ignored by replay.py.

## 5. Logs and files (phone folder /sdcard/Android/data/com.dnslock.monitor/files, laptop needed)
- `log.csv` every check: time, app, score, five class outputs, state
- `meter.csv` every check: score, meter before and after, level
- `events.csv` OVERLAY_ON/OFF, WARN1, WARN2, WOULD_HOME/HOME, WOULD_LOCK/LOCK, SCREENSHOT_BLOCKED, FAIL_OVERLAY_ON, ...
- `captures/` small JPEGs of frames scoring 0.35+ and about 1 in 20 others; `parity/` model inputs for parity_check
Live: `adb logcat -s DnsLockMon`. Copy: `adb pull /sdcard/Android/data/com.dnslock.monitor/files D:\monitor-data`
PRIVACY: baseline frames can show anything. Pull and delete regularly. Clear: Settings > Apps > DNS Monitor > Storage > Clear data.

## 6. Replay a day with other settings (laptop)
    python tools/replay.py log.csv
    python tools/replay.py log.csv config.json --set tLock=90 --set dTop=20
Prints when the overlay, warnings and locks would have happened, so you can compare settings in minutes.
It uses the logged scores and times, so it cannot know how a different setting would change the check rate.

## 7. Turn off / remove
Settings > Accessibility > off, or `--method pause`, or `adb uninstall com.dnslock.monitor` (pull your files first).

## 8. Updating a phone that already has a config.json
New keys fall back to their defaults automatically, but values already stored in your config.json win over new defaults.
After installing this build, run once (or delete config.json to regenerate every default):
    adb shell "content call --uri content://com.dnslock.monitor.control --method set --arg rateTop --extra value:s:5"
    adb shell "rm /sdcard/Android/data/com.dnslock.monitor/files/config.json"      (alternative: regenerates all defaults, loses your edits)
The old `decayPerMin` key is ignored.

Things you can try without any rebuild, on the old build too:
    set thrClean 0.5      frames under 0.5 all drain the meter (no dead band at 0.3 to 0.5)
    set overlayClearAt 40 overlay clears sooner by meter alone
    set decayPerMin 6     (old build only) gentler clock decay while the screen is on
