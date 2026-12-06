#!/usr/bin/env python3
"""
Replay a day of logged scores through the meter ladder with ANY settings, on the laptop.
Mirrors the phone logic: meter bands, caps, decay, steps that fire once and re-arm, lock escalation.

  python replay.py log.csv                          uses the defaults below
  python replay.py log.csv config.json              uses your config.json (same keys as the phone)
  python replay.py log.csv --set tLock=90 --set dTop=20 --set armed=true

It only replays what was logged (every check's score and time). It cannot know how a different
setting would have changed the CHECK RATE, so treat results as close, not exact.
"""
import argparse, csv, json, sys
from datetime import datetime

DEFAULTS = dict(
    thrClean=0.3, thrMid=0.5, thrHigh=0.7, thrTop=0.9,
    dClean=-5, dMid=5, dHigh=10, dTop=15,
    capMid=20, capHigh=50, capTop=100,
    tOverlay=50, tWarn1=65, tWarn2=80, tLock=95,
    rearmDrop=10, overlayClearAt=20, decayPerMin=2,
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


def replay(rows, c):
    meter, level, overlay_on, last_ts = 0.0, 0, False, None
    locks, events = [], []
    for ts, score in rows:
        if last_ts is not None and ts > last_ts:
            meter = max(0.0, meter - c["decayPerMin"] * (ts - last_ts) / 60000.0)
        last_ts = ts
        meter = bump(c, meter, score)
        T = [c["tOverlay"], c["tWarn1"], c["tWarn2"], c["tLock"]]
        reset = False
        while level < 4 and meter >= T[level]:
            level += 1
            if level == 1:
                overlay_on = True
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
        if overlay_on and meter <= c["overlayClearAt"]:
            overlay_on = False
            events.append((ts, "OVERLAY_OFF", meter, score))
    return events


def load_rows(path):
    rows = []
    with open(path, newline="", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            st = r.get("state", "")
            if "(sim)" in st:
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
    ev = replay(rows, c)
    fmt = lambda t: datetime.fromtimestamp(t / 1000).strftime("%Y-%m-%d %H:%M:%S")
    print(f"{len(rows)} checks from {fmt(rows[0][0])} to {fmt(rows[-1][0])}")
    for ts, name, m, s in ev:
        print(f"  {fmt(ts)}  {name:16s} meter={m:5.1f}  score={s:.2f}")
    count = lambda n: sum(1 for e in ev if e[1].startswith(n))
    print("\nsummary: overlay shown", count("OVERLAY_ON"), "times | warn1", count("WARN1"),
          "| warn2", count("WARN2"), "| locks", count("LOCK"))


if __name__ == "__main__":
    main()
