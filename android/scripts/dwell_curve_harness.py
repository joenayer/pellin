#!/usr/bin/env python3
"""A2 (Round 15) — dwell-curve harness for the floating bubble.

STATUS: BUILT, NOT RUN. There is no emulator or device in Round 15;
the live run is owed to ship verification. Do not treat any output
shape described here as a measured result.

What it measures (ledger A2): scripted probes of overlay presence at
+2/+5/+10/+20/+30/+60 s after focusing a field, 20 repetitions each,
over two field shapes:

  * chat-shaped  — a composer present in the tree before it takes
                   input focus (the F-03 shape), and
  * standard     — a plain editable field that takes focus on tap.

Baseline from the hand-run live test (F-03): at +8 s the chat composer
held the bubble in 19 of 58 probes (19 present / 39 absent); standard
fields held 27/27. Done-marker for a fix round: the chat curve matches
the standard-field curve — present at +60 s in >= 19/20 probes.

How presence is probed: `adb shell dumpsys window windows` is scanned
for this app's TYPE_APPLICATION_OVERLAY window (the bubble). That is
the same signal the live test used (overlay present/absent), read
without touching the field under test.

Usage (on a rig with the Pellin API35 emulator + probe apps, or any
adb device the operator has explicitly designated):

    python3 dwell_curve_harness.py \
        --chat-activity com.example.chatprobe/.ComposerActivity \
        --standard-activity com.example.probe/.StandardFieldActivity \
        --reps 20 --out dwell-curve.json

The harness only *observes*: it launches the designated probe
activities, taps the field once per rep, and polls dumpsys. It never
types into, or sends events to, any non-probe app.
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time

PROBE_OFFSETS_S = [2, 5, 10, 20, 30, 60]
DEFAULT_REPS = 20
PACKAGE = "com.flowdictation.android"


def adb(*args: str) -> str:
    out = subprocess.run(
        ["adb", *args], capture_output=True, text=True, timeout=30,
    )
    return out.stdout


def bubble_present() -> bool:
    """True when dumpsys lists this app's application-overlay window."""
    windows = adb("shell", "dumpsys", "window", "windows")
    return PACKAGE in windows and "APPLICATION_OVERLAY" in windows


def focus_field(activity: str) -> None:
    adb("shell", "am", "start", "-n", activity)
    time.sleep(1.0)
    # One tap into the field: the only input the harness ever sends,
    # and only to a designated probe activity.
    adb("shell", "input", "tap", "540", "1200")


def run_rep(activity: str) -> dict[int, bool]:
    """Focus once, then probe at each offset from the focus moment."""
    focus_field(activity)
    start = time.monotonic()
    results: dict[int, bool] = {}
    for offset in PROBE_OFFSETS_S:
        wait = start + offset - time.monotonic()
        if wait > 0:
            time.sleep(wait)
        results[offset] = bubble_present()
    return results


def run_curve(name: str, activity: str, reps: int) -> dict:
    per_offset: dict[int, list[bool]] = {o: [] for o in PROBE_OFFSETS_S}
    for rep in range(reps):
        results = run_rep(activity)
        for offset, present in results.items():
            per_offset[offset].append(present)
        print(f"[{name}] rep {rep + 1}/{reps}: "
              + " ".join(f"+{o}s={'Y' if results[o] else 'n'}" for o in PROBE_OFFSETS_S),
              flush=True)
    return {
        "field": name,
        "activity": activity,
        "reps": reps,
        "probe_offsets_s": PROBE_OFFSETS_S,
        "present_counts": {str(o): sum(per_offset[o]) for o in PROBE_OFFSETS_S},
        "present_at_60s": sum(per_offset[60]),
        "done_marker_met": sum(per_offset[60]) >= 19 if reps >= 20 else None,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chat-activity", required=True,
                        help="component of the chat-shaped probe field activity")
    parser.add_argument("--standard-activity", required=True,
                        help="component of the standard-field probe activity")
    parser.add_argument("--reps", type=int, default=DEFAULT_REPS)
    parser.add_argument("--out", default="dwell-curve.json")
    args = parser.parse_args()

    curves = [
        run_curve("chat-shaped", args.chat_activity, args.reps),
        run_curve("standard", args.standard_activity, args.reps),
    ]
    with open(args.out, "w", encoding="utf-8") as fh:
        json.dump({"curves": curves}, fh, indent=2)
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
