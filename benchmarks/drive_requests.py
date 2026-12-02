# SPDX-License-Identifier: MIT
"""Read isolated Drive API request counters from the owner's Cloud Monitoring project."""
import argparse
import collections
import datetime
import json
import re
import shutil
import subprocess
import urllib.parse
import urllib.request
from pathlib import Path


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--project", required=True)
    p.add_argument("--start", required=True, help="UTC minute, e.g. 2026-12-02T09:00:00Z")
    p.add_argument("--end", required=True, help="UTC minute after workload and upload drain")
    p.add_argument("--output", required=True, type=Path)
    args = p.parse_args()
    if args.output.exists() or not re.fullmatch(r"[a-z][a-z0-9-]+", args.project):
        p.error("Use a valid Cloud project ID and a new output filename")
    def minute(value):
        return datetime.datetime.strptime(value, "%Y-%m-%dT%H:%M:00Z")
    if minute(args.start) >= minute(args.end):
        p.error("End must follow start")
    gcloud = shutil.which("gcloud")
    if not gcloud:
        p.error("Install Google Cloud CLI and authorize a project monitoring viewer")
    bearer = subprocess.check_output([gcloud, "auth", "print-access-token"], text=True).strip()
    params = {"filter": 'metric.type="serviceruntime.googleapis.com/api/request_count" AND '
              'resource.type="consumed_api" AND resource.labels.service="drive.googleapis.com"',
              "interval.startTime": args.start, "interval.endTime": args.end, "view": "FULL", "pageSize": 1000}
    counts = collections.Counter()
    while True:
        url = "https://monitoring.googleapis.com/v3/projects/" + args.project + "/timeSeries?" + urllib.parse.urlencode(params)
        request = urllib.request.Request(url, headers={"Authorization": "Bearer " + bearer})
        with urllib.request.urlopen(request, timeout=30) as data:
            response = json.load(data)
        for series in response.get("timeSeries", []):
            method = series["resource"].get("labels", {}).get("method", "unknown")
            status = series["metric"].get("labels", {}).get("response_code", "unknown")
            for point in series.get("points", []):
                counts[(method, status)] += int(point["value"]["int64Value"])
        if not response.get("nextPageToken"):
            break
        params["pageToken"] = response["nextPageToken"]
    result = {"start": args.start, "end": args.end, "samples_available": bool(counts),
              "total": sum(counts.values()) if counts else None,
              "by_method_and_status": [{"method": k[0], "status": k[1], "count": v} for k, v in sorted(counts.items())]}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print("Drive requests:", result["total"] if counts else "no samples available")


if __name__ == "__main__":
    main()
