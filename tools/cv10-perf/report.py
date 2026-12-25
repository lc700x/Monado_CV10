#!/usr/bin/env python3
# SPDX-License-Identifier: BSL-1.0
"""Summarise CV10_PRESENT_TRACE logs.

    report.py --serial <adb serial> [--seconds 60]   capture from a device, then report
    report.py <logcat file>                          report on a saved capture
    report.py --self-test

Before capturing: adb shell setprop debug.xrt.CV10_PRESENT_TRACE true, then
force-stop the runtime so that it rereads the property.
"""

import argparse
import re
import subprocess
import time

FIELD = re.compile(r"(\w+)=(-?\d+)\b")
LINE = re.compile(r"\b(CV10_(?:DRAW|GPU|FEEDBACK|SCANOUT|PRESENT|WAIT))\b(.*)")


def percentile(values, q):
    ordered = sorted(values)
    return ordered[round(q * (len(ordered) - 1))] if ordered else None


def summarise(text):
    draws, targets, shown, gpu, waits = {}, {}, {}, [], []
    presented = None
    for match in LINE.finditer(text):
        tag, rest = match.groups()
        f = {k: int(v) for k, v in FIELD.findall(rest)}
        if tag == "CV10_DRAW":
            draws[f["id"]] = f["at"]
        elif tag == "CV10_SCANOUT":
            targets[f["id"]] = f["target_ns"]
        elif tag == "CV10_GPU":
            gpu.append((f["end"] - f["start"]) / 1e6)
        elif tag == "CV10_PRESENT":
            presented = f["end"]
        elif tag == "CV10_WAIT":
            # Logged after the compositor's queue-idle wait that follows each present.
            if presented is not None:
                waits.append((f["start"] - presented) / 1e6)
                presented = None
        else:
            shown[f["id"]] = (f["desired"], f["actual"])

    times = sorted({actual for _, actual in shown.values()})
    intervals = [(b - a) / 1e6 for a, b in zip(times, times[1:])]
    late = [i for i, (desired, actual) in shown.items() if desired and actual - desired > 2_000_000]
    span = (times[-1] - times[0]) / 1e9 if len(times) > 1 else 0
    rows = {
        "presented frames": len(times),
        "presents/s": (len(times) - 1) / span if span else None,
        "late by >2 ms, %": 100 * len(late) / len(shown) if shown else None,
    }
    series = {
        "present interval ms": intervals,
        "compositor GPU ms": gpu,
        "present to GPU idle ms": waits,
        # The head pose is sampled right after CV10_DRAW.
        "draw to present ms": [(shown[i][1] - at) / 1e6 for i, at in draws.items() if i in shown],
        "pose prediction error ms": [(shown[i][1] - t) / 1e6 for i, t in targets.items() if i in shown],
    }
    for name, values in series.items():
        for q in (0.5, 0.95):
            rows[f"{name} p{int(q * 100)}"] = percentile(values, q)
    return rows


def adb(serial, *args):
    return subprocess.run(["adb", "-s", serial, *args], capture_output=True, check=True).stdout.decode(
        errors="replace"
    )


def capture(serial, seconds):
    adb(serial, "logcat", "-G", "16M")
    adb(serial, "logcat", "-c")
    time.sleep(seconds)
    text = adb(serial, "logcat", "-d")
    thermal = adb(serial, "shell", "dumpsys thermalservice | grep -m1 'Thermal Status'").strip()
    print(thermal or "Thermal Status: unknown")
    return text


def self_test():
    ms = 1_000_000
    lines = []
    for i in range(1, 11):
        desired = i * 10 * ms
        actual = desired + (10 * ms if i == 5 else 0)
        lines.append(f"I CV10_DRAW id={i} at={desired - 8 * ms} predicted={desired} layer=0 fused_inset=0")
        lines.append(f"I CV10_GPU id={i} start={desired} end={desired + 3 * ms} now={desired}")
        lines.append(f"I CV10_PRESENT id={i} image=0 start={desired} end={desired + ms}")
        lines.append(f"I CV10_WAIT start={desired + 6 * ms} end={desired + 6 * ms} explicit=0")
        lines.append(f"I CV10_FEEDBACK id={i} desired={desired} actual={actual} earliest=0 margin=0 now=0")
    rows = summarise("\n".join(lines))
    assert rows["presented frames"] == 9  # frames 5 and 6 share a present time
    assert rows["late by >2 ms, %"] == 10
    assert rows["compositor GPU ms p50"] == 3
    assert rows["draw to present ms p50"] == 8
    assert rows["present to GPU idle ms p50"] == 5
    assert summarise("")["presents/s"] is None
    print("ok")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("log", nargs="?")
    parser.add_argument("--serial")
    parser.add_argument("--seconds", type=int, default=60)
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    if args.serial:
        text = capture(args.serial, args.seconds)
    elif args.log:
        with open(args.log, encoding="utf-8", errors="replace") as f:
            text = f.read()
    else:
        parser.error("give a log file or --serial")
    for name, value in summarise(text).items():
        print(f"{name:32} {'-' if value is None else round(value, 2)}")


if __name__ == "__main__":
    main()
