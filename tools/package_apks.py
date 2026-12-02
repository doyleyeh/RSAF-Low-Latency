# SPDX-License-Identifier: MIT
"""Verify and package the ARM64 and universal APKs produced by one Gradle variant."""
import argparse
import hashlib
import json
import re
import shutil
import subprocess
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--variant", choices=["debug", "release"], required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--apksigner", required=True, help="Path to Android build-tools apksigner")
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[1]
    directory = repo / "app/build/outputs/apk" / args.variant
    meta = json.loads((directory / "output-metadata.json").read_text(encoding="utf-8"))
    wanted = {}
    for artifact in meta["elements"]:
        abi = next((tag["value"] for tag in artifact.get("filters", []) if tag["filterType"] == "ABI"), "universal")
        if abi in ("arm64-v8a", "universal"):
            if abi in wanted:
                raise ValueError("Ambiguous APK for " + abi)
            wanted[abi] = (directory / artifact["outputFile"], artifact)
    if set(wanted) != {"arm64-v8a", "universal"}:
        raise ValueError("Both ARM64 and universal APKs are required")
    args.output.mkdir(parents=True, exist_ok=True)
    checksums, files = [], []
    for abi, (apk, artifact) in sorted(wanted.items()):
        # apksigner checks APK Signature Scheme signatures. It receives only the public artifact.
        verified = subprocess.run([args.apksigner, "verify", "--print-certs", str(apk)], check=True,
                                  stdout=subprocess.PIPE, text=True, encoding="utf-8", errors="replace")
        certs = re.findall(r"certificate SHA-256 digest:\s*([0-9a-fA-F]{64})\s*$", verified.stdout, re.MULTILINE)
        if len(certs) != 1:
            raise ValueError(f"Expected one SHA-256 signing certificate for {apk.name}")
        cert = certs[0].lower()
        if files and files[0]["certificateSHA256"] != cert:
            raise ValueError("APK variants were signed by different keys")
        name = f"RSAF-Low-Latency-{artifact['versionName']}-{abi}-{args.variant}.apk"
        target = args.output / name
        shutil.copyfile(apk, target)
        with target.open("rb") as src:
            digest = hashlib.file_digest(src, "sha256").hexdigest()
        checksums.append(f"{digest}  {name}")
        files.append({"file": name, "abi": abi, "versionCode": artifact["versionCode"],
                      "certificateSHA256": cert, "sha256": digest})
    build = {"variant": args.variant, "applicationId": meta["applicationId"],
             "commit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip(),
             "goSubmodule": subprocess.check_output(["git", "rev-parse", "HEAD:external/go"], cwd=repo, text=True).strip(),
             "artifacts": files}
    (args.output / "BUILD.json").write_text(json.dumps(build, indent=2) + "\n", encoding="utf-8")
    (args.output / "SHA256SUMS").write_text("\n".join(checksums) + "\n", encoding="ascii")
    print("\n".join(checksums))


if __name__ == "__main__":
    main()
