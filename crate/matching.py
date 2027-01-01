from __future__ import annotations

import re
import unicodedata
from dataclasses import dataclass

# Parenthetical/bracketed suffixes and feature credits carry the difference
# between versions ("(Live)", "(Radio Edit)") but also plenty of noise
# ("(Official Video)"). They are stripped for the loose comparison only --
# never for deciding two things are different.
_PAREN_RE = re.compile(r"\((?!.*\bremix\b).*?\)|\[(?!.*\bremix\b).*?\]", re.I)
_FEAT_RE = re.compile(r"\b(feat|ft|featuring|with)\b.*", re.I)

# Version markers that make two same-titled recordings genuinely different.
# Their presence on one side but not the other blocks a match outright.
_VERSION_MARKERS = (
    "live",
    "remix",
    "acoustic",
    "instrumental",
    "karaoke",
    "cover",
    "demo",
    "reprise",
    "edit",
    "extended",
    "sped up",
    "slowed",
)


# Auto-generated "Artist - Topic" channels and "ArtistVEVO" channels name
# the artist with a suffix the library's tags never have.
_CHANNEL_SUFFIX_RE = re.compile(r"((^|\s+)-\s+Topic|\s*VEVO)$", re.I)


def strip_channel_suffix(s: str | None) -> str | None:
    """Drop a channel suffix: "Beck - Topic" becomes "Beck". None if empty."""
    if not s:
        return None
    return _CHANNEL_SUFFIX_RE.sub("", s.strip()).strip() or None


def normalize(s: str | None) -> str:
    """A name or title without case, punctuation, spacing or accents, in any
    script, for telling whether two spellings are the same one ("The Weeknd"
    and "the-weeknd", "Beyoncé" and "Beyonce"). Not for display."""
    text = unicodedata.normalize("NFKD", s or "").casefold()
    # Accents on Latin, Greek and Cyrillic letters go. Marks that make another
    # letter, as in Japanese, go back to where they belong and stay.
    text = unicodedata.normalize("NFC", "".join(c for c in text if not "\u0300" <= c <= "\u036f"))
    return "".join(c for c in text if c.isalnum() or unicodedata.category(c)[0] == "M")


def normalize_title(s: str | None) -> str:
    """Like normalize, but also drops parentheticals and feature credits so
    "Espresso (Official Audio)" and "Espresso" compare equal. Remixes are
    deliberately preserved -- a remix is a different recording."""
    text = _PAREN_RE.sub(" ", s or "")
    text = _FEAT_RE.sub(" ", text)
    # "With or Without You" is all credit to the pattern above.
    return normalize(text) or normalize(s)


def version_markers(s: str | None) -> set[str]:
    lowered = (s or "").lower()
    return {m for m in _VERSION_MARKERS if m in lowered}


def artists_overlap(a: str | None, b: str | None) -> bool:
    """Whether two artist credits refer to the same act.

    Substring containment in either direction, so "Calvin Harris" matches
    "Calvin Harris & Dua Lipa" -- crate's own tag comes from MusicBrainz's
    first credit only, while the library side usually lists everyone.

    Not symmetric-safe for very short names, hence the length floor: "AJR"
    should not match "AJR Tribute Band" purely on containment.
    """
    # Pool rows written before channel artists were cleaned up still say
    # "Beck - Topic"; containment alone misses short names like that.
    na, nb = normalize(strip_channel_suffix(a)), normalize(strip_channel_suffix(b))
    if not na or not nb:
        return False
    if na == nb:
        return True
    if min(len(na), len(nb)) < 5:
        return False
    return na in nb or nb in na


@dataclass
class MatchResult:
    matched: bool
    reason: str


def compare(
    *,
    title_a: str | None,
    artist_a: str | None,
    duration_a: int | None,
    title_b: str | None,
    artist_b: str | None,
    duration_b: int | None,
    tolerance_ms: int,
) -> MatchResult:
    """Decide whether two tracks are the same recording.

    Every condition must hold. Title alone is nowhere near enough: on a real
    6000-track library "So What" matches four unrelated songs, and "Lights",
    "Happy" and "Wannabe" likewise. Duration is what disambiguates them.

    Missing duration on either side is a REFUSAL, not a pass. Matching on
    title+artist alone is exactly the v0.2 rule that deleted a playlist.
    """
    if not normalize_title(title_a) or not normalize_title(title_b):
        return MatchResult(False, "missing title")
    if normalize_title(title_a) != normalize_title(title_b):
        return MatchResult(False, "title differs")

    if not artists_overlap(artist_a, artist_b):
        return MatchResult(False, f"artist differs ({artist_a!r} vs {artist_b!r})")

    # "Song" vs "Song (Live)" share a normalized title but are not the same
    # recording.
    if version_markers(title_a) != version_markers(title_b):
        return MatchResult(False, "version markers differ")

    if duration_a is None or duration_b is None:
        return MatchResult(False, "duration unknown on one side")
    delta = abs(duration_a - duration_b)
    if delta > tolerance_ms:
        return MatchResult(False, f"duration differs by {delta}ms")

    return MatchResult(True, f"title+artist match, duration within {delta}ms")
