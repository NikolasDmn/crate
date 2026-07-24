from __future__ import annotations

import re
from dataclasses import dataclass
from pathlib import Path

_STRIP_RE = re.compile(r"[^a-z0-9]+")

# Container/extension names that count as lossless for the dedupe quality
# gate -- a match in one of these formats is always "worth deferring to"
# regardless of its reported bitrate.
LOSSLESS_FORMATS = {"flac", "wav", "alac", "ape", "wv", "aiff"}


def normalize(s: str | None) -> str:
    """Lowercase + strip all punctuation/whitespace, for equality comparison
    only (e.g. "The Weeknd" -> "theweeknd"). Not for display."""
    return _STRIP_RE.sub("", (s or "").lower())


def titles_match(title_a: str | None, artist_a: str | None, title_b: str | None, artist_b: str | None) -> bool:
    return normalize(title_a) == normalize(title_b) and normalize(artist_a) == normalize(artist_b)


@dataclass
class TrackMatch:
    """One raw search result from a media server backend -- unverified: the
    caller (core.py) still has to confirm the path is real, isn't crate's
    own file, and clears the quality gate before treating it as a genuine
    duplicate."""

    path: Path
    bitrate_kbps: int | None
    lossless: bool
