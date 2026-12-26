#!/usr/bin/env python3
"""Prints the licenses of what a release contains besides Onritsu itself.

    scripts/licenses.py server     the server and the web app in it
    scripts/licenses.py android    the app. Needs ANDROID_HOME

Stops with an error for a library whose license is not found.
"""

import json
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FILES = re.compile(r"^(licen[sc]e|copying|unlicense|notice|copyright)", re.I)
# The parts of these that run in the browser are in the web app, everything else there only builds it.
WEB = ("svelte", "esm-env")
APACHE = "Apache-2.0"
KNOWN = {"The Apache Software License, Version 2.0": APACHE, "The Apache License, Version 2.0": APACHE, "Apache License, Version 2.0": APACHE,
         "Apache 2.0": APACHE, "Apache-2.0": APACHE, "The MIT License": "MIT", "MIT": "MIT"}
# Libraries that come without the text of their license.
PROTOBUF = "scripts/protobuf-license.txt"
TEXTS = {"androidx.glance:glance-appwidget-external-protobuf": PROTOBUF, "androidx.datastore:datastore-preferences-external-protobuf": PROTOBUF}


def run(*command, cwd=ROOT):
    return subprocess.run(command, check=True, stdout=subprocess.PIPE, text=True, cwd=cwd).stdout


def texts(folder, wanted=""):
    found = sorted(f for f in Path(folder).iterdir() if f.is_file() and FILES.match(f.name))
    if wanted:
        found = [f for f in found if wanted in f.name.lower()]
    return [f.read_text(errors="replace").strip() for f in found]


def crates(package, target):
    """Name, license and texts of everything that is linked into a package."""
    packages = {(p["name"], p["version"]): p for p in json.loads(run("cargo", "metadata", "--format-version", "1", "--locked"))["packages"]}
    lines = run("cargo", "tree", "-p", package, "-e", "normal,no-proc-macro", "--target", target, "--prefix", "none", "--locked", "-f", "{p}")
    for name, version in sorted({tuple(line.split()[:2]) for line in lines.splitlines() if line}):
        crate = packages[name, version.removeprefix("v")]
        if crate["source"] is None:
            continue
        license, folder = crate["license"].replace("/", " OR "), Path(crate["manifest_path"]).parent
        # Of several licenses to choose from, the one whose text is the same for all.
        if APACHE in license and " AND " not in license and "WITH" not in license:
            yield f"{name} {version[1:]}", APACHE, texts(folder, "notice")
        else:
            yield f"{name} {version[1:]}", license, texts(folder)


def web():
    for name in WEB:
        folder = ROOT / "web/node_modules" / name
        package = json.loads((folder / "package.json").read_text())
        yield f"{name} {package['version']}", package["license"], texts(folder)
    # Its package only names the license of the package itself.
    yield "Roboto", APACHE, []


def java():
    """The libraries of the app, with what their descriptions say about the license."""
    tree = run("./gradlew", ":app:dependencies", "--configuration", "releaseRuntimeClasspath", "--no-daemon", "--quiet", "--console=plain",
               cwd=ROOT / "android")
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
    found = set()
    for group, name, asked, chosen in re.findall(r"--- ([\w.-]+):([\w.-]+)(?::([\w.\-{} \[\],]+?))?(?: -> ([\w.-]+))?(?: \([*c]\))?$", tree, re.M):
        found.add((group, name, chosen or asked))
    for group, name, version in sorted(found):
        if pom := next(cache.glob(f"{group}/{name}/{version}/*/*.pom"), None):
            extra = TEXTS.get(f"{group}:{name}")
            yield f"{group}:{name} {version}", described(cache, pom), packed(pom.parent.parent) or ([(ROOT / extra).read_text().strip()] if extra else [])


def packed(folder):
    """License files inside a library."""
    found = []
    for file in [*folder.glob("*/*.jar"), *folder.glob("*/*.aar")]:
        if not file.stem.endswith(("-sources", "-javadoc")):
            with zipfile.ZipFile(file) as archive:
                found += [archive.read(n).decode(errors="replace").strip() for n in archive.namelist() if FILES.match(n.rsplit("/", 1)[-1])]
    return found


def described(cache, pom):
    root = ET.parse(pom).getroot()
    space = {"m": root.tag[1:].split("}")[0]} if root.tag.startswith("{") else {"m": ""}
    names = [n.text.strip() for n in root.findall("m:licenses/m:license/m:name", space)]
    if names:
        return " OR ".join(KNOWN.get(n, n) for n in names)
    parent = root.find("m:parent", space)
    if parent is None:
        return ""
    group, name, version = (parent.find(f"m:{part}", space).text for part in ("groupId", "artifactId", "version"))
    above = next(cache.glob(f"{group}/{name}/{version}/*/*.pom"), None)
    return described(cache, above) if above else ""


def main():
    if sys.argv[1:] == ["server"]:
        host = re.search(r"^host: (.+)$", run("rustc", "-vV"), re.M)[1]
        parts = [*crates("onritsu-server", host), *web()]
    elif sys.argv[1:] == ["android"]:
        parts = [*crates("onritsu-core-ffi", "aarch64-linux-android"), *java()]
    else:
        sys.exit(__doc__)
    unknown = [name for name, license, text in parts if license != APACHE and not text]
    if unknown:
        sys.exit("No license found for " + ", ".join(unknown))
    print("Onritsu contains these libraries.\n")
    for name, license, _ in parts:
        print(f"{name}: {license}")
    by_text = {}
    for name, _, found in parts:
        for text in found:
            by_text.setdefault(text, []).append(name)
    apache = [name for name, license, _ in parts if license == APACHE]
    if apache:
        by_text.setdefault((ROOT / "scripts/apache-2.0.txt").read_text().strip(), []).append("Everything above under " + APACHE)
    for text, names in by_text.items():
        print("\n" + "=" * 80 + "\n" + ", ".join(names) + "\n\n" + text)


if __name__ == "__main__":
    main()
