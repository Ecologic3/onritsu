#!/usr/bin/env python3
"""Turns a release tag into version numbers for the server, Docker and Android.

  release-version.py v1.2.3            print name=value lines for GitHub Actions
  release-version.py v1.2.3 --apply    also write the version to Cargo.toml and Cargo.lock

Tags are vMAJOR.MINOR.PATCH, optionally followed by -alpha.N, -beta.N or -rc.N.
"""
import argparse
import re
import sys
from pathlib import Path

TAG = re.compile(r"v(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-(alpha|beta|rc)\.([1-9]\d*))?")
STAGES = {"alpha": 0, "beta": 30, "rc": 60}


def parse(tag):
    match = TAG.fullmatch(tag)
    if not match:
        raise ValueError(f"{tag!r} is not vMAJOR.MINOR.PATCH or vMAJOR.MINOR.PATCH-alpha|beta|rc.N")
    major, minor, patch = (int(n) for n in match.group(1, 2, 3))
    stage, number = match.group(4), int(match.group(5) or 0)
    if major > 2000 or minor > 99 or patch > 99 or number > 29:
        raise ValueError(f"{tag!r} does not fit an Android version code")
    # Android only installs an update with a higher code, so alpha < beta < rc < stable.
    build = STAGES[stage] + number if stage else 99
    return {
        "version": tag[1:],
        "version_code": major * 1_000_000 + minor * 10_000 + patch * 100 + build,
        "minor": f"{major}.{minor}",
        "stable": "false" if stage else "true",
    }


def replace(path, pattern, version, expected):
    text = path.read_text(encoding="utf-8")
    text, count = re.subn(pattern, rf"\g<1>{version}\g<2>", text, flags=re.M)
    if count != expected:
        raise ValueError(f"{path}: expected {expected} version(s), found {count}")
    path.write_text(text, encoding="utf-8")


def apply(root, version):
    crates = len(list((root / "crates").glob("*/Cargo.toml")))
    replace(root / "Cargo.toml", r'^(\[workspace\.package\]\nversion = ")[^"]+(")', version, 1)
    replace(root / "Cargo.lock", r'^(name = "onritsu-[a-z-]+"\nversion = ")[^"]+(")', version, crates)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("tag")
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args()
    try:
        info = parse(args.tag)
        if args.apply:
            apply(Path(__file__).resolve().parent.parent, info["version"])
    except ValueError as err:
        sys.exit(f"ERROR: {err}")
    for key, value in info.items():
        print(f"{key}={value}")
