#!/usr/bin/env python3
"""
Replay logged scores through the meter ladder with ANY settings, on the laptop. Mirrors the phone logic:
score bands and caps, separate decay for screen on/off (a long gap between checks counts as screen off),
steps that fire once and re-arm, minimum time between warn 1 -> warn 2 -> lock, the overlay hiding after a run
of unflagged checks and returning at the next flagged one, and lock escalation.

  python replay.py log.csv                                   defaults below
  python replay.py log.csv config.json                       your config.json (same keys as the phone)
  python replay.py log.csv --set tLock=90 --set dTop=20      overrides
  python replay.py log.csv --start-meter 53                  start from a known meter value

It replays only what was logged (every check's score and time). It cannot know how a different setting would
change the CHECK RATE or the content you would have looked at, so treat results as close, not exact.
"""
import argparse, csv, json, sys
from datetime import datetime

DEFAULTS = dict(
    thrClean=0.3, thrMid=0.5, thrHigh=0.7, thrTop=0.9,
    dClean=-5, dMid=5, dHigh=10, dTop=15,
    capMid=20, capHigh=50, capTop=100,
    tOverlay=50, tWarn1=65, tWarn2=80, tLock=95,
    rearmDrop=10, overlayClearAt=20,
    decayPerMinScreenOn=0, decayPerMinScreenOff=10,
    overlayClearChecks=3, overlayClearBelow=0.5, overlayMinShowSec=10,
    gapWarn2Sec=10, gapLockSec=15,
    lockMinutes=[5, 10, 20, 40], lockWindowHours=24, postLockMeter=20,
)


def bump(c, m, s):
    if s >= c["thrTop"]:
        return min(c["capTop"], m + c["dTop"])
    if s >= c["thrHigh"]:
        return min(c["capHigh"], m + c["dHigh"]) if m < c["capHigh"] else m
    if s >= c["thrMid"]:
        return min(c["capMid"], m + c["dMid"]) if m < c["capMid"] else m
    if s < c["thrClean"]:
        return max(0.0, m + c["dClean"])
    return m


def replay(rows, c, start_meter=0.0):
    T = [c["tOverlay"], c["tWarn1"], c["tWarn2"], c["tLock"]]
    meter = float(start_meter)
    level = sum(1 for t in T if meter >= t)
    overlay_on = level >= 1
    shown_at, last_ts, clean_run = 0, None, 0
    fired = {}
    locks, events = [], []
    for ts, score in rows:
        if last_ts is not None and ts > last_ts:
            gap = ts - last_ts
            off = max(0, gap - 60000) if gap > 120000 else 0
            on = gap - off
            meter = max(0.0, meter - c["decayPerMinScreenOff"] * off / 60000.0
                        - c["decayPerMinScreenOn"] * on / 60000.0)
        last_ts = ts
        clean_run = clean_run + 1 if score < c["overlayClearBelow"] else 0
        meter = bump(c, meter, score)
        reset = False
        while level < 4 and meter >= T[level]:
            nxt = level + 1
            if nxt == 3 and ts - fired.get(2, -10**12) < c["gapWarn2Sec"] * 1000:
                break
            if nxt == 4 and ts - fired.get(3, -10**12) < c["gapLockSec"] * 1000:
                break
            level = nxt
            fired[level] = ts
            if level == 1:
                overlay_on, shown_at = True, ts
                events.append((ts, "OVERLAY_ON", meter, score))
            elif level == 2:
                events.append((ts, "WARN1", meter, score))
            elif level == 3:
                events.append((ts, "WARN2 (home)", meter, score))
            else:
                recent = [t for t in locks if ts - t < c["lockWindowHours"] * 3600000]
                mins = c["lockMinutes"][min(len(recent), len(c["lockMinutes"]) - 1)]
                locks.append(ts)
                events.append((ts, f"LOCK {mins} min", meter, score))
                meter, level, overlay_on, reset = c["postLockMeter"], 0, False, True
                break
        if reset:
            continue
        while level > 0 and meter <= T[level - 1] - c["rearmDrop"]:
            level -= 1
        if overlay_on:
            run_done = clean_run >= c["overlayClearChecks"] and ts - shown_at >= c["overlayMinShowSec"] * 1000
            if meter <= c["overlayClearAt"] or run_done:
                overlay_on = False
                events.append((ts, "OVERLAY_OFF", meter, score))
        elif level >= 1 and score >= c["thrMid"]:
            overlay_on, shown_at = True, ts
            events.append((ts, "OVERLAY_ON (again)", meter, score))
    return events


def load_rows(path):
    rows = []
    with open(path, newline="", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            if "(sim)" in r.get("state", ""):
                continue
            try:
                rows.append((int(r["ts_ms"]), float(r["score"])))
            except (KeyError, ValueError):
                continue
    rows.sort()
    return rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("log")
    ap.add_argument("config", nargs="?")
    ap.add_argument("--set", action="append", default=[], help="key=value override")
    ap.add_argument("--start-meter", type=float, default=0.0)
    a = ap.parse_args()
    c = dict(DEFAULTS)
    if a.config:
        c.update(json.load(open(a.config, encoding="utf-8")))
    for kv in a.set:
        k, v = kv.split("=", 1)
        try:
            c[k] = json.loads(v)
        except ValueError:
            c[k] = v
    rows = load_rows(a.log)
    if not rows:
        sys.exit("no score rows found in " + a.log)
    ev = replay(rows, c, a.start_meter)
    fmt = lambda t: datetime.fromtimestamp(t / 1000).strftime("%Y-%m-%d %H:%M:%S")
    print(f"{len(rows)} checks from {fmt(rows[0][0])} to {fmt(rows[-1][0])}")
    for ts, name, m, s in ev:
        print(f"  {fmt(ts)}  {name:18s} meter={m:5.1f}  score={s:.2f}")
    count = lambda n: sum(1 for e in ev if e[1].startswith(n))
    print("\nsummary: overlay shown", count("OVERLAY_ON"), "times | warn1", count("WARN1"),
          "| warn2", count("WARN2"), "| locks", count("LOCK"))


if __name__ == "__main__":
    main()
