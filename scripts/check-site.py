#!/usr/bin/env python3
"""Checks site/: internal links and anchors resolve, nothing loads from another
domain, and links to the repository only show when data-release is "public"."""
import re
import sys
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import unquote, urlsplit

REPO = "https://github.com/Ecologic3/onritsu"
LOADING_RELS = {"stylesheet", "icon", "apple-touch-icon", "preload", "preconnect", "dns-prefetch", "manifest"}
VOID = {"meta", "link", "img", "br", "hr", "input", "source", "area", "base", "col", "embed", "track", "wbr"}


def page_file(path):
    """GitHub Pages serves / from index.html and /privacy from privacy.html."""
    if path.startswith("/"):
        return f"{path.strip('/') or 'index'}.html"
    return path


class Page(HTMLParser):
    def __init__(self):
        super().__init__()
        self.ids = set()
        self.links = []
        self.loads = []
        self.release = None
        self.stack = []
        self.errors = []

    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        if "id" in a:
            if a["id"] in self.ids:
                self.errors.append(f"duplicate id {a['id']}")
            self.ids.add(a["id"])
        if tag == "html":
            self.release = a.get("data-release")
        public = "when-public" in (a.get("class") or "").split()
        if tag == "a" and "href" in a:
            self.links.append(a["href"])
            if a["href"].startswith(REPO) and not (public or any(p for _, p in self.stack)):
                self.errors.append(f"repository link outside .when-public: {a['href']}")
        if tag == "link" and LOADING_RELS & set((a.get("rel") or "").split()):
            self.loads.append(a.get("href", ""))
        if a.get("src"):
            self.loads.append(a["src"])
        if tag not in VOID:
            self.stack.append((tag, public))

    def handle_startendtag(self, tag, attrs):
        self.handle_starttag(tag, attrs)
        if tag not in VOID:
            self.stack.pop()

    def handle_endtag(self, tag):
        if tag in VOID:
            return
        if not self.stack or self.stack[-1][0] != tag:
            self.errors.append(f"unbalanced </{tag}> at line {self.getpos()[0]}")
            return
        self.stack.pop()


def check(root):
    errors = []
    pages = {}
    for path in sorted(root.glob("*.html")):
        page = Page()
        page.feed(path.read_text(encoding="utf-8"))
        page.close()
        pages[path.name] = page
        errors += [f"{path.name}: {e}" for e in page.errors]

    if pages["index.html"].release not in ("soon", "public"):
        errors.append('index.html: data-release must be "soon" or "public"')

    for name, page in pages.items():
        for url in page.loads:
            parts = urlsplit(url)
            if parts.scheme or parts.netloc:
                errors.append(f"{name}: loads from another domain: {url}")
            elif not (root / unquote(parts.path)).is_file():
                errors.append(f"{name}: missing file: {url}")
        for url in page.links:
            parts = urlsplit(url)
            if parts.scheme or parts.netloc or url == "#":
                continue
            target = page_file(parts.path) or name
            if target not in pages:
                errors.append(f"{name}: missing page: {url}")
            elif parts.fragment and parts.fragment not in pages[target].ids:
                errors.append(f"{name}: missing anchor: {url}")

    for path in sorted(root.glob("*.css")):
        css = path.read_text(encoding="utf-8")
        for url in re.findall(r"url\(\s*['\"]?([^'\")]+)", css) + re.findall(r"@import\s+['\"]([^'\"]+)", css):
            if urlsplit(url).scheme or urlsplit(url).netloc:
                errors.append(f"{path.name}: loads from another domain: {url}")
            elif not (path.parent / url).is_file():
                errors.append(f"{path.name}: missing file: {url}")
    return errors


if __name__ == "__main__":
    site = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parent.parent / "site"
    problems = check(site)
    for problem in problems:
        print("ERROR:", problem)
    sys.exit(1 if problems else 0)
