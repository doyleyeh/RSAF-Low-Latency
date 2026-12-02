# SPDX-License-Identifier: MIT
"""Compare pages displayed by stock EhViewer against the synthetic fixture PNGs."""
import argparse
import io
import json
import subprocess
import time
from pathlib import Path

import numpy as np
from PIL import Image


def compare_page(screen, expected):
    rgb = np.asarray(screen.convert("RGB"))
    colored = rgb.max(axis=2) - rgb.min(axis=2) > 15
    rows = np.flatnonzero(colored.mean(axis=1) > 0.14)
    columns = np.flatnonzero(colored.mean(axis=0) > 0.005)
    if not len(rows) or not len(columns):
        return 0.0, None
    left, top = int(columns[0]), int(rows[0])
    width, height = int(columns[-1] - left + 1), int(rows[-1] - top + 1)
    actual = rgb[top + 4:top + height - 4:9, left + 4:left + width - 4:9].ravel()
    if actual.size < 500:
        return 0.0, None

    # Android may round the scaled dimensions or crop a tall page to the viewport.
    sizes = {(width, height), (width, round(width * expected.height / expected.width)),
             (round(height * expected.width / expected.height), height)}
    best = 0.0
    for w, h in sizes:
        if w < width or h < height:
            continue
        resized = expected.resize((w, h), Image.Resampling.BILINEAR)
        for x in {0, (w - width) // 2, w - width}:
            for y in {0, (h - height) // 2, h - height}:
                ref = np.asarray(resized.crop((x, y, x + width, y + height)))[4:-4:9, 4:-4:9].ravel()
                best = max(best, float(np.corrcoef(ref, actual)[0, 1]))
    return best, (left, top, width, height)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--corpus", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--next-x", type=float, default=0.074,
                        help="Horizontal fraction of screen width to tap when advancing")
    args = parser.parse_args()
    if args.output.exists() or not 0 < args.next_x < 1:
        parser.error("Choose a new output path and a tap position between 0 and 1.")
    manifest = json.loads((args.corpus / "rsaf-fixture.json").read_text(encoding="utf-8"))
    pages = sorted(manifest["images"])
    if not pages or not all(name == f"{index:08d}.png" for index, name in enumerate(pages, 1)):
        parser.error("Use a generator corpus with consecutive eight-digit PNG names.")
    adb = [args.adb, "-s", args.serial]
    results = []
    args.output.parent.mkdir(parents=True, exist_ok=True)
    for index, name in enumerate(pages, 1):
        with Image.open(args.corpus / name) as image:
            expected = image.convert("RGB")
        for attempt in range(7):
            data = subprocess.check_output(adb + ["exec-out", "screencap", "-p"])
            with Image.open(io.BytesIO(data)) as screen:
                score, rectangle = compare_page(screen, expected)
                screen_width, screen_height = screen.size
            if score > 0.75:
                break
            if attempt < 6:
                time.sleep(0.5)
        else:
            raise SystemExit(f"Page {index} did not match (correlation {score:.4f}). "
                             f"Completed pages are in {args.output}.")
        results.append({"page": index, "rgb_correlation": round(score, 4),
                        "rectangle_xywh": rectangle})
        args.output.write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")
        if index < len(pages):
            subprocess.run(adb + ["shell", "input", "tap", str(round(screen_width * args.next_x)),
                                  str(round(screen_height * 0.292))], check=True)
            time.sleep(0.35)
    print(f"Matched {len(results)} pages, minimum correlation "
          f"{min(page['rgb_correlation'] for page in results):.4f}")


if __name__ == "__main__":
    main()
