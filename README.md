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

The meter also loses 2 points a minute on the clock, screen on or off, and survives screen-off, lock and Home.

| Meter reaches or exceeds | Happens (once per climb; re-arms 10 points lower) |
|---|---|
| 50 | overlay text appears (clears at 20 or below) |
| 65 | warn 1: stronger text |
| 80 | warn 2: Home (only when armed) |
| 95 | lock: Home + screen lock, re-locked on wake (only when armed), never during a call |

Lock length 5 min, then 10, 20, 40 for repeats within 24 h. After a lock the meter goes to 20.

Check rate by meter: 0 = every 60 s, 1-29 = 15 s, 30-64 = 5 s, 65 and up = 30 s (the grace period between warnings).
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
- Look: opacity (0-1), sizeOverlay / sizeWarn1 / sizeWarn2 (sp), textColor, bgColor, colOverlay / colWarn1 / colWarn2 / colBlank
  (border colours, "#RRGGBB" or "#AARRGGBB"), cornerDp, paddingDp, posYdp, gravity (top | center | bottom)
- Score bands: thrClean thrMid thrHigh thrTop, dClean dMid dHigh dTop, capMid capHigh capTop
- Ladder: tOverlay tWarn1 tWarn2 tLock, rearmDrop, overlayClearAt, decayPerMin
- Rates (seconds): rateCalm rateLow rateMid rateTop, zoneLowMax, zoneMidMax, minIntervalSec
- Lock: armed, lockMinutes (list), lockWindowHours, postLockMeter
- failChecksForOverlay (default 2)

Other commands (`--method`): status, reload, reset (meter 0, lockout cleared), unlock (clear a running lockout),
pause, resume, simulate.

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
