"""Splitting SQL text into statements at top-level semicolons (like the Go and TypeScript SDKs)."""

from __future__ import annotations

import re

_DOLLAR_TAG = re.compile(r"\$([A-Za-z_][A-Za-z0-9_]*)?\$")


def split_statements(text: str) -> list[str]:
    """Splits SQL text at top-level semicolons, respecting quotes (``'…'``, ``"…"``, `````…`````,
    ``[…]``), comments and PostgreSQL dollar quotes. Empty statements and pure comments are
    dropped. ``CREATE TRIGGER … BEGIN …; END`` bodies are not recognized.
    """
    out: list[str] = []
    start = i = 0
    meaningful = False
    n = len(text)

    def push(end: int) -> None:
        stmt = text[start:end].strip()
        if meaningful and stmt:
            out.append(stmt)

    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if c == "-" and nxt == "-":
            nl = text.find("\n", i)
            i = n if nl < 0 else nl + 1
            continue
        if c == "/" and nxt == "*":
            end = text.find("*/", i + 2)
            i = n if end < 0 else end + 2
            continue
        if c in "'\"`[":
            closing = "]" if c == "[" else c
            j = i + 1
            while j < n:
                if text[j] == closing:
                    if closing != "]" and j + 1 < n and text[j + 1] == closing:
                        j += 2
                        continue
                    break
                j += 1
            meaningful = True
            i = j + 1
            continue
        if c == "$":
            match = _DOLLAR_TAG.match(text, i)
            if match:
                tag = match.group(0)
                meaningful = True
                end = text.find(tag, i + len(tag))
                i = n if end < 0 else end + len(tag)
                continue
        if c == ";":
            push(i)
            meaningful = False
            start = i + 1
            i += 1
            continue
        if not c.isspace():
            meaningful = True
        i += 1
    push(n)
    return out
