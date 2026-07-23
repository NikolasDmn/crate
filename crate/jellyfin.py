from __future__ import annotations

import logging
import re
from pathlib import Path

import httpx

from .config import settings

log = logging.getLogger(__name__)

_STRIP_RE = re.compile(r"[^a-z0-9]+")


def _normalize(s: str | None) -> str:
    """Lowercase + strip all punctuation/whitespace, for equality comparison
    only (e.g. "The Weeknd" -> "theweeknd"). Not for display."""
    return _STRIP_RE.sub("", (s or "").lower())


def _titles_match(title_a: str | None, artist_a: str | None, title_b: str | None, artist_b: str | None) -> bool:
    return _normalize(title_a) == _normalize(title_b) and _normalize(artist_a) == _normalize(artist_b)


def is_configured() -> bool:
    """jellyfin_user_id is required here (unlike for trigger_scan) because
    the Items search endpoint is scoped to a user."""
    return bool(settings.jellyfin_url and settings.jellyfin_api_key and settings.jellyfin_user_id)


def find_track(title: str, artist: str | None, *, exclude_path: Path | None = None) -> Path | None:
    """Search Jellyfin's library for an audio item matching title+artist
    (normalized exact match). Returns the matched item's absolute path, or
    None if nothing matches, Jellyfin isn't configured, or the lookup fails.

    Fails open on any HTTP error: a transient failure must never look like
    "confirmed duplicate" to a caller, since callers use a match to decide
    whether to skip a download or delete a local file.

    exclude_path filters out a result resolving to that exact path -- but is
    only a cheap first filter. Callers that need to guarantee a track never
    matches itself (or another crate-managed file) should additionally check
    the returned path isn't under their own managed root.
    """
    if not is_configured():
        return None

    base = settings.jellyfin_url.rstrip("/")
    url = f"{base}/Users/{settings.jellyfin_user_id}/Items"
    params = {
        "searchTerm": title,
        "IncludeItemTypes": "Audio",
        "Recursive": "true",
        "Fields": "Path,ArtistItems",
        "Limit": 25,
    }
    headers = {"X-Emby-Token": settings.jellyfin_api_key}

    try:
        with httpx.Client(timeout=10.0) as client:
            resp = client.get(url, headers=headers, params=params)
        resp.raise_for_status()
        items = resp.json().get("Items", [])
    except httpx.HTTPError as exc:
        log.warning("Jellyfin dedupe lookup failed: %s", exc)
        return None

    exclude_resolved = exclude_path.resolve() if exclude_path else None
    for item in items:
        artist_candidates = [a.get("Name") for a in item.get("ArtistItems", []) if a.get("Name")]
        if not artist_candidates and item.get("AlbumArtist"):
            artist_candidates = [item["AlbumArtist"]]
        if not any(_titles_match(item.get("Name"), a, title, artist) for a in artist_candidates):
            continue
        path = item.get("Path")
        if not path:
            continue
        candidate = Path(path)
        if exclude_resolved and candidate.resolve() == exclude_resolved:
            continue
        return candidate
    return None


def trigger_scan() -> None:
    """Kick off a Jellyfin library scan so newly-added tracks/playlists show
    up without waiting for the next scheduled scan. Best-effort: a failure
    here shouldn't fail the whole pull, since the scheduled Jellyfin scan
    will eventually pick the changes up anyway.
    """
    if not settings.jellyfin_url or not settings.jellyfin_api_key:
        log.debug("Jellyfin not configured -- skipping scan trigger")
        return

    headers = {"X-Emby-Token": settings.jellyfin_api_key}
    base = settings.jellyfin_url.rstrip("/")

    try:
        if settings.jellyfin_library_id:
            url = f"{base}/Items/{settings.jellyfin_library_id}/Refresh"
            params = {
                "Recursive": "true",
                "ImageRefreshMode": "Default",
                "MetadataRefreshMode": "Default",
            }
            with httpx.Client(timeout=10.0) as client:
                resp = client.post(url, headers=headers, params=params)
        else:
            url = f"{base}/Library/Refresh"
            with httpx.Client(timeout=10.0) as client:
                resp = client.post(url, headers=headers)
        resp.raise_for_status()
    except httpx.HTTPError as exc:
        log.warning("Jellyfin scan trigger failed: %s", exc)
