# SPDX-License-Identifier: MIT
"""Write one synthetic object via SAF and poll the same folder using independent rclone credentials."""
import argparse
import json
import re
import subprocess
import time
from pathlib import Path


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--serial", required=True)
    p.add_argument("--remote", required=True, help="PC rclone remote:path corresponding to the selected fixture tree")
    p.add_argument("--adb", default="adb")
    p.add_argument("--rclone", default="rclone")
    p.add_argument("--timeout", type=int, default=600)
    p.add_argument("--output", required=True, type=Path)
    a = p.parse_args()
    if a.output.exists() or ":" not in a.remote or a.timeout < 1:
        p.error("Supply a new output filename, a remote:path and a positive timeout")
    began = time.monotonic()
    output = subprocess.check_output([a.adb, "-s", a.serial, "shell", "am", "instrument", "-w", "-e",
        "operation", "upload", "dev.yeh.rsaf.probe/.ReadProbe"], text=True)
    fields = dict(re.findall(r"^INSTRUMENTATION_RESULT: (\w+)=(.*)$", output, re.MULTILINE))
    if fields.get("result") != "PASS" or "INSTRUMENTATION_CODE: -1" not in output:
        raise SystemExit(output)
    name = fields["name"]
    if not re.fullmatch(r"rsaf-upload-[0-9a-f-]{36}\.bin", name):
        raise ValueError("unexpected probe filename")
    remote = a.remote.rstrip("/")
    remote += ("" if remote.endswith(":") else "/") + name
    polls = 0
    verified = False
    while time.monotonic() - began < a.timeout:
        polls += 1
        try:
            observed = subprocess.run([a.rclone, "lsjson", "--stat", "--hash", "--hash-type", "md5", "--retries", "1",
                "--low-level-retries", "1", remote], capture_output=True, text=True, timeout=30)
        except subprocess.TimeoutExpired:
            continue
        if observed.returncode == 0:
            row = json.loads(observed.stdout)
            hashes = {key.lower(): value.lower() for key, value in row.get("Hashes", {}).items()}
            if row.get("Size") == 1024 * 1024 and hashes.get("md5") == fields["md5"]:
                verified = True
                break
        time.sleep(1)
    record = {"file": name, "local_write_and_sync_ms": int(fields["local_ms"]),
              "independent_remote_verified": verified, "verification_polls": polls,
              "host_start_to_verification_or_deadline_s": time.monotonic() - began}
    a.output.parent.mkdir(parents=True, exist_ok=True)
    a.output.write_text(json.dumps(record, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(record))
    if not verified:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
