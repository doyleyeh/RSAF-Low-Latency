# SPDX-License-Identifier: MIT
"""Generate valid, reproducible PNGs and a seekable ZIP. Python 3.9+."""
import argparse
import binascii
import hashlib
import json
import random
import struct
import zipfile
import zlib
from pathlib import Path


def chunk(kind, data):
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", binascii.crc32(kind + data))


def image(index):
    rng = random.Random(44831 + index)
    # Most pages are small, with a large image every 16 pages.
    target = rng.randint(204_800, 410_000) if index % 16 else rng.randint(2 << 20, (5 << 20) - 8192)
    width = 512
    height = target // (width * 3) + 1
    pixels = b"".join(b"\0" + rng.randbytes(width * 3) for _ in range(height))
    ihdr = struct.pack(">2I5B", width, height, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(pixels, 1)) + chunk(b"IEND", b"")


def make(directory, count):
    directory.mkdir(parents=True, exist_ok=True)
    if any(directory.iterdir()):
        raise SystemExit("Use an empty directory for new fixtures.")
    entries = {}
    for i in range(1, count + 1):
        data = image(i)
        name = f"{i:08}.png"
        (directory / name).write_bytes(data)
        entries[name] = {"bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
    archive = directory / "seek-test.zip"
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_STORED) as output:
        for name in entries:
            entry = zipfile.ZipInfo(name, (2020, 1, 1, 0, 0, 0))
            output.writestr(entry, (directory / name).read_bytes())
    with archive.open("rb") as file:
        digest = hashlib.sha256()
        for block in iter(lambda: file.read(1 << 20), b""):
            digest.update(block)
    manifest = {"schema": 1, "seed": 44831, "images": entries, "archive": {
        "bytes": archive.stat().st_size, "sha256": digest.hexdigest()}}
    (directory / "rsaf-fixture.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--count", choices=[100, 500, 1000], type=int, default=100)
    args = parser.parse_args()
    make(args.directory, args.count)
