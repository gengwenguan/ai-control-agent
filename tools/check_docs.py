#!/usr/bin/env python3
"""Check local inline Markdown links and HTML image/link targets using only the standard library."""

import html
from pathlib import Path
import re
import sys
from urllib.parse import unquote, urlsplit


ROOT = Path(__file__).resolve().parents[1]
FENCES = re.compile(r"^(`{3,}|~{3,})")
LINKS = re.compile(r"\[[^\]\n]*\]\(\s*(<[^>\n]+>|[^\s)]+)")
HTML_LINKS = re.compile(r"\b(?:src|href)\s*=\s*[\"']([^\"']+)[\"']")


def prose(text):
    """Preserve line numbers while omitting fenced code examples."""
    fence = None
    for line in text.splitlines():
        marker = FENCES.match(line.lstrip())
        if marker:
            token = marker.group(1)
            if fence is None:
                fence = token
            elif token[0] == fence[0] and len(token) >= len(fence):
                fence = None
            yield ""
        else:
            yield "" if fence else line


def anchors(text):
    result = set()
    for line in prose(text):
        result.update(html.unescape(value) for value in re.findall(r'<a\b[^>]*\bid\s*=\s*["\']([^"\']+)["\']', line, re.I))
        heading = re.match(r"^#{1,6}\s+(.+?)(?:\s+#+)?\s*$", line)
        if not heading:
            continue
        title = html.unescape(re.sub(r"<[^>]*>", "", heading.group(1)))
        slug = re.sub(r"[^\w -]", "", title.lower()).replace(" ", "-")
        candidate = slug
        suffix = 0
        while candidate in result:
            suffix += 1
            candidate = f"{slug}-{suffix}"
        result.add(candidate)
    return result


def main():
    documents = sorted(ROOT.glob("*.md")) + sorted((ROOT / "docs").rglob("*.md"))
    texts = {path: path.read_text(encoding="utf-8") for path in documents}
    heading_ids = {path: anchors(text) for path, text in texts.items()}
    checked = 0
    errors = []
    for path, text in texts.items():
        for number, line in enumerate(prose(text), 1):
            targets = LINKS.findall(line) + HTML_LINKS.findall(line)
            for raw in targets:
                url = urlsplit(html.unescape(raw.strip("<>")))
                if url.scheme or url.netloc or url.path.startswith("/api/"):
                    continue
                target = (path.parent / unquote(url.path)).resolve() if url.path else path
                checked += 1
                if not target.is_file():
                    errors.append(f"{path.relative_to(ROOT)}:{number}: missing file: {raw}")
                elif url.fragment and target.suffix == ".md":
                    ids = heading_ids.get(target)
                    if ids is None:
                        ids = anchors(target.read_text(encoding="utf-8"))
                        heading_ids[target] = ids
                    if unquote(url.fragment) not in ids:
                        errors.append(f"{path.relative_to(ROOT)}:{number}: missing heading: {raw}")
    for error in errors:
        print(error, file=sys.stderr)
    if errors:
        print(f"FAILED: {len(errors)} invalid local links", file=sys.stderr)
        return 1
    print(f"OK: {len(documents)} Markdown files, {checked} local file/image/heading links")
    return 0


if __name__ == "__main__":
    sys.exit(main())
