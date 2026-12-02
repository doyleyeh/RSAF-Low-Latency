# SPDX-License-Identifier: MIT
"""Check a stock EhViewer download through its persisted RSAF tree using Android's content CLI."""
import argparse
from collections import Counter
from dataclasses import dataclass
import os
from pathlib import Path
import re
import subprocess
import time
from urllib.parse import quote, unquote


AUTHORITY = "dev.yeh.rsaf.lowlatency.documents"
READER = "com.xjs.ehviewer"
DIRECTORY = "vnd.android.document/directory"
PAGE = re.compile(r"(\d{8})\.(?:jpg|jpeg|png|gif|webp)", re.ASCII)
ROW = re.compile(
    r"Row: \d+ document_id=(.*), mime_type=([^,]+), _size=(-?\d+|NULL), "
    r"last_modified=(-?\d+|NULL)", re.IGNORECASE
)


class CheckError(Exception):
    pass


@dataclass(frozen=True)
class Document:
    id: str
    mime: str
    size: int | None
    modified_ms: int | None

    @property
    def name(self):
        return self.id.split(":", 1)[-1].rsplit("/", 1)[-1]


def writable_tree(adb):
    packages = adb("shell", "pm", "list", "packages", "--user", "0", "-U", READER).decode()
    uid = re.search(rf"^package:{re.escape(READER)}\s+uid:(\d+)$", packages, re.MULTILINE)
    if not uid:
        raise CheckError("Stock EhViewer was not found in Android user 0.")
    permissions = adb("shell", "dumpsys", "activity", "permissions").decode("utf-8", "replace")
    section = re.search(
        rf"^\s*\* UID {uid[1]} holds:\s*$(.*?)(?=^\s*\* UID |\Z)",
        permissions, re.MULTILINE | re.DOTALL
    )
    trees = set()
    for grant in (section[1] if section else "").split("UriPermission{")[1:]:
        grant_uri = re.search(r"(?:^|\s)(content://\S+)", grant.split("}", 1)[0])
        if not grant_uri:
            continue
        match = re.fullmatch(rf"content://{re.escape(AUTHORITY)}/tree/([^/\s?#]+)", grant_uri[1])
        mode = re.search(r"\bpersisted=(0x[0-9a-fA-F]+)\b", grant)
        reader = re.search(rf"\btargetPkg={re.escape(READER)}(?=\s|$)", grant)
        if match and mode and int(mode[1], 16) & 3 == 3 and reader:
            trees.add(unquote(match[1]))
    if len(trees) != 1:
        raise CheckError(f"Found {len(trees)} writable RSAF tree grants. A unique grant is required.")
    return trees.pop()


def uri(doc):
    return f"content://{AUTHORITY}/document/{quote(doc, safe='')}"


def children(adb, doc):
    raw = adb("shell", "content", "query", "--user", "0", "--uri", uri(doc) + "/children",
              "--projection", "document_id:mime_type:_size:last_modified").decode("utf-8")
    if raw.strip() == "No result found.":
        return []
    prefix = doc if doc.partition(":")[2] == "" else doc.rstrip("/") + "/"
    entries = []
    for line in raw.splitlines():
        match = ROW.fullmatch(line)
        if not match:
            raise CheckError("Could not parse the provider response. No document names were logged.")
        doc_id, mime, size, modified = match.groups()
        leaf = doc_id.removeprefix(prefix)
        if not doc_id.startswith(prefix) or leaf in ("", ".", "..") or "/" in leaf:
            raise CheckError("The provider returned a document outside the requested directory.")
        entries.append(Document(doc_id, mime, int(size) if size.isdigit() else None,
                                int(modified) if modified.isdigit() else None))
    if not entries:
        raise CheckError("The device returned no provider response.")
    return entries


def album_entries(adb, tree, args):
    entries = children(adb, tree)
    if any(e.name == ".ehviewer" and e.mime != DIRECTORY for e in entries):
        tree_name = tree.split(":", 1)[-1].rsplit("/", 1)[-1]
        if not args.album or args.album == tree_name:
            yield entries
            return
    dirs = [e for e in entries if e.mime == DIRECTORY]
    if args.album:
        candidates = [e for e in dirs if e.name == args.album]
    else:
        candidates = [e for e in dirs if re.match(r"^[0-9]+-", e.name)]
        if args.latest:
            newest = max((e.modified_ms or 0 for e in candidates), default=0)
            candidates = [e for e in candidates if newest and e.modified_ms == newest]
        else:
            threshold = (time.time() - args.within_minutes * 60) * 1000
            candidates = [e for e in candidates if (e.modified_ms or 0) >= threshold]
    if args.all_recent:
        if not 1 <= len(candidates) <= 10:
            raise CheckError(f"{len(candidates)} recent folders match. Narrow the time window or use --album.")
        candidates.sort(key=lambda e: e.modified_ms or 0, reverse=True)
    elif len(candidates) != 1:
        raise CheckError(f"{len(candidates)} album folders match. Use --album with the exact local folder name.")
    for candidate in candidates:
        yield children(adb, candidate.id)


def check_pages(adb, entries):
    headers = [e for e in entries if e.name == ".ehviewer" and e.mime != DIRECTORY]
    if len(headers) != 1 or headers[0].size is None or not 0 < headers[0].size <= 8 * 1024 * 1024:
        raise CheckError("The album has no single readable, size-bounded .ehviewer header.")
    header = adb("exec-out", "content", "read", "--user", "0", "--uri", uri(headers[0].id))
    lines = header.splitlines()
    if len(header) != headers[0].size or len(lines) < 8 or lines[0] != b"VERSION2" or not re.fullmatch(rb"[0-9]{1,6}", lines[7]):
        raise CheckError("Expected page count unavailable. This check supports stock VERSION2 headers.")
    expected = int(lines[7])
    if not 1 <= expected <= 100000:
        raise CheckError("Invalid expected page count.")
    counts = Counter()
    unusable = 0
    for entry in entries:
        page = PAGE.fullmatch(entry.name)
        if page and entry.mime != DIRECTORY:
            counts[int(page[1])] += 1
            if entry.size is None or entry.size <= 0:
                unusable += 1
    missing = sum(n not in counts for n in range(1, expected + 1))
    duplicates = sum(count - 1 for count in counts.values())
    extra = sum(count for n, count in counts.items() if not 1 <= n <= expected)
    print(f"Expected {expected} pages, found {sum(counts.values())} numbered image files.")
    print(f"Missing {missing}, duplicates {duplicates}, empty or unknown size {unusable}, out of range {extra}.")
    return not any((missing, duplicates, unusable, extra))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    default_adb = str(Path(sdk) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")) if sdk else "adb"
    parser.add_argument("--adb", default=default_adb)
    parser.add_argument("--serial", help="Android device serial (defaults to one USB-connected phone)")
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument("--album", help="Exact immediate album directory name, entered on your own computer")
    selection.add_argument("--latest", action="store_true", help="Check the single most recently modified album")
    selection.add_argument("--all-recent", action="store_true", help="Check up to ten matching recent albums, newest first")
    parser.add_argument("--within-minutes", type=int, default=30, help="Recent album window in minutes (default 30)")
    args = parser.parse_args()
    if args.within_minutes <= 0:
        parser.error("--within-minutes must be positive")
    device = ["-s", args.serial] if args.serial else ["-d"]

    def adb(*command):
        result = subprocess.run([args.adb, *device, *command], capture_output=True, timeout=90)
        if result.returncode != 0:
            raise CheckError("ADB failed. Check the USB connection, debugging authorization and device selection.")
        return result.stdout.replace(b"\r\n", b"\n") if command[0] == "shell" else result.stdout

    try:
        complete = True
        for index, entries in enumerate(album_entries(adb, writable_tree(adb), args), start=1):
            print(f"Checking album {index}.")
            if not check_pages(adb, entries):
                complete = False
        return 0 if complete else 1
    except CheckError as exc:
        print(str(exc))
    except (OSError, subprocess.TimeoutExpired, UnicodeError):
        print("Could not read the device response. Confirm ADB is available and try again.")
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
