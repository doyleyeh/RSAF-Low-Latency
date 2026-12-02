# SPDX-License-Identifier: MIT
"""Run the installed read probe against the SAF tree selected in its picker."""
import argparse
import json
import math
import re
import statistics
import subprocess
import threading
import time
from pathlib import Path


def percentile(values, p):
    return sorted(values)[max(0, math.ceil(len(values) * p) - 1)] / 1e6


def sample_provider(prefix, package, samples, stop):
    while not stop.is_set():
        row = {"monotonic_s": time.monotonic()}
        for cmd, pattern, key in [
            (["dumpsys", "meminfo", package], r"TOTAL PSS:\s*([\d,]+)", "pss_kib"),
            (["run-as", package, "du", "-sk", "files/rclone"], r"^([\d]+)\s+files/rclone", "cache_kib"),
        ]:
            try:
                data = subprocess.run(prefix + ["shell"] + cmd, capture_output=True, text=True, timeout=10)
                found = re.search(pattern, data.stdout)
                if data.returncode == 0 and found:
                    row[key] = int(found.group(1).replace(",", ""))
            except (OSError, subprocess.TimeoutExpired):
                pass
        samples.append(row)
        stop.wait(2)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--label", required=True, help="Build, backend and network condition")
    parser.add_argument("--passes", type=int, choices=range(1, 11), default=2)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--provider-package", choices=["com.chiller3.rsaf", "com.chiller3.rsaf.debug",
        "dev.yeh.rsaf.lowlatency", "dev.yeh.rsaf.lowlatency.debug"],
        help="Sample this provider's PSS and, for a debuggable APK, allocated cache KiB")
    args = parser.parse_args()
    if args.output.exists():
        parser.error("Choose a new result filename; existing measurements are preserved.")
    prefix = [args.adb, "-s", args.serial]
    samples = []
    stop = threading.Event()
    sampler = None
    if args.provider_package:
        sampler = threading.Thread(target=sample_provider, args=(prefix, args.provider_package, samples, stop))
        sampler.start()
    start = time.time()
    try:
        instrument = subprocess.run(prefix + ["shell", "am", "instrument", "-w", "-e", "passes",
            str(args.passes), "dev.yeh.rsaf.probe/.ReadProbe"], check=True, capture_output=True, text=True)
    finally:
        end = time.time()
        stop.set()
        if sampler:
            sampler.join()
    if "result=PASS" not in instrument.stdout or "INSTRUMENTATION_CODE: -1" not in instrument.stdout:
        raise SystemExit(instrument.stdout + instrument.stderr)
    raw = subprocess.check_output(prefix + ["exec-out", "run-as", "dev.yeh.rsaf.probe", "cat", "files/result.json"])
    report = json.loads(raw)
    report["condition"] = args.label
    report["unix_time_interval"] = [start, end]
    if args.provider_package:
        report["provider_samples"] = samples
        report["peak_sampled_pss_kib"] = max((row["pss_kib"] for row in samples if "pss_kib" in row), default=None)
    report["summary_ms"] = []
    for reads in report["passes"]:
        first = [item["first_ns"] for item in reads]
        full = [item["read_ns"] for item in reads]
        report["summary_ms"].append({"first_median": statistics.median(first) / 1e6,
            "first_p95": percentile(first, .95), "full_median": statistics.median(full) / 1e6,
            "full_p95": percentile(full, .95)})
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report["summary_ms"], indent=2))


if __name__ == "__main__":
    main()
