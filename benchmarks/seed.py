# SPDX-License-Identifier: MIT
"""Write a generated corpus through a phone-authorized SAF tree without sharing its OAuth token."""
import argparse
import hashlib
import json
import re
import subprocess
import tarfile
import uuid
from pathlib import Path


def verified_files(folder):
    manifest = folder / "rsaf-fixture.json"
    data = json.loads(manifest.read_text(encoding="utf-8"))
    pages = data["images"]
    if len(pages) not in (100, 500, 1000) or set(pages) != {f"{i:08}.png" for i in range(1, len(pages) + 1)}:
        raise ValueError("Use a complete generated benchmark corpus")
    entries = dict(pages, **{"seek-test.zip": data["archive"]})
    for name, expected in entries.items():
        path = folder / name
        with path.open("rb") as handle:
            digest = hashlib.file_digest(handle, "sha256").hexdigest()
        if path.stat().st_size != expected["bytes"] or digest != expected["sha256"]:
            raise ValueError(f"Bad fixture file {name}")
    return [folder / name for name in entries] + [manifest]


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("fixture", type=Path)
    p.add_argument("--adb", default="adb")
    p.add_argument("--serial", required=True)
    args = p.parse_args()
    package = "dev.yeh.rsaf.probe"
    adb = [args.adb, "-s", args.serial]
    files = verified_files(args.fixture)
    staging_id = "fixture-" + uuid.uuid4().hex
    # This unique app-private directory contains only the host's generated corpus.
    private = "files/" + staging_id
    subprocess.run(adb + ["shell", "run-as", package, "mkdir", "-p", "files"], check=True)
    subprocess.run(adb + ["shell", "run-as", package, "mkdir", private], check=True)
    try:
        with subprocess.Popen(adb + ["exec-in", "run-as", package, "tar", "-x", "-C", private, "-f", "-"],
                              stdin=subprocess.PIPE) as proc:
            with tarfile.open(fileobj=proc.stdin, mode="w|", format=tarfile.USTAR_FORMAT) as archive:
                for file in files:
                    archive.add(file, arcname=file.name, recursive=False)
            proc.stdin.close()
            if proc.wait():
                raise SystemExit("Could not stage the synthetic data on the device")
        outcome = subprocess.run(adb + ["shell", "am", "instrument", "-w", "-e", "operation", "seed",
            "-e", "fixture", staging_id, package + "/.ReadProbe"], check=True, capture_output=True, text=True)
        if "result=PASS" not in outcome.stdout or "INSTRUMENTATION_CODE: -1" not in outcome.stdout:
            raise SystemExit(outcome.stdout)
        folder = re.search(r"^INSTRUMENTATION_RESULT: folder=(RSAF-bench-[0-9]+-[a-f0-9]+)$", outcome.stdout, re.M)
        if not folder:
            raise ValueError("Missing synthetic folder confirmation")
        print("Locally acknowledged synthetic folder", folder[1])
    finally:
        subprocess.run(adb + ["shell", "run-as", package, "rm", "-r", private], check=True)


if __name__ == "__main__":
    main()
