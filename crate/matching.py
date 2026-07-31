from __future__ import annotations

import re

_STRIP_RE = re.compile(r"[^a-z0-9]+")


def normalize(s: str | None) -> str:
    """Lowercase + strip all punctuation/whitespace, for equality comparison
    only (e.g. "The Weeknd" -> "theweeknd"). Not for display."""
    return _STRIP_RE.sub("", (s or "").lower())
