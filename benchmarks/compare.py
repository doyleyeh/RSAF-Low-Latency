# SPDX-License-Identifier: MIT
"""Compare paired read-probe captures. Each pair must use the same fixture, device and network."""
import argparse
import json
from pathlib import Path
from statistics import median


def read(path):
    data = json.loads(path.read_text(encoding="utf-8"))
    if len(data["passes"]) < 2 or not data["map_decode"] or not data["zip_seek"]:
        raise ValueError(f"{path}: need two completed passes, image decoding and archive seeking")
    return data


def compare(before, after):
    for key in ("android_api", "images", "fixture_manifest_sha256", "device_model"):
        if key in before and key in after and before[key] != after[key]:
            raise ValueError(f"mismatched {key}")
    base_pages = [row["page"] for row in before["passes"][1]]
    fork_pages = [row["page"] for row in after["passes"][1]]
    if not base_pages or base_pages != fork_pages:
        raise ValueError("mismatched image sequences")
    if before["authority"] == after["authority"]:
        raise ValueError("select each RSAF build through its own provider authority")
    base = before["summary_ms"][1]
    fork = after["summary_ms"][1]
    if base["full_p95"] <= 0:
        raise ValueError("baseline P95 must be positive")
    return {
        "baseline_condition": before["condition"], "fork_condition": after["condition"],
        "baseline_authority": before["authority"], "fork_authority": after["authority"],
        "images": len(base_pages),
        "manifest_identity_checked": bool(before.get("fixture_manifest_sha256") and after.get("fixture_manifest_sha256")),
        "baseline_warm_first_median_ms": base["first_median"],
        "fork_warm_first_median_ms": fork["first_median"],
        "baseline_warm_complete_p95_ms": base["full_p95"],
        "fork_warm_complete_p95_ms": fork["full_p95"],
        "sequential_complete_p95_improvement": 1 - fork["full_p95"] / base["full_p95"],
    }


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--baseline", type=Path, nargs="+", required=True)
    p.add_argument("--fork", type=Path, nargs="+", required=True)
    args = p.parse_args()
    if len(args.baseline) != len(args.fork):
        p.error("supply equally many baseline and fork trials in matching order")
    pairs = [compare(read(a), read(b)) for a, b in zip(args.baseline, args.fork)]
    print(json.dumps({"pairs": pairs,
        "median_paired_p95_improvement": median(x["sequential_complete_p95_improvement"] for x in pairs),
        "median_fork_warm_first_ms": median(x["fork_warm_first_median_ms"] for x in pairs)
    }, indent=2))


if __name__ == "__main__":
    main()
