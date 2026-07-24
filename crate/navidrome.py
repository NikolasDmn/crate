from __future__ import annotations

import hashlib
import logging
import secrets
from pathlib import Path

import httpx

from .config import settings
from .matching import LOSSLESS_FORMATS, TrackMatch, titles_match

log = logging.getLogger(__name__)


def scan_configured() -> bool:
    """Enough config present to trigger a scan -- doesn't need
    NAVIDROME_MUSIC_ROOT, since scanning involves no path translation."""
    return bool(settings.navidrome_url and settings.navidrome_username and settings.navidrome_password)


def is_configured() -> bool:
    """Dedupe-capable: also needs NAVIDROME_MUSIC_ROOT, since Subsonic's
    `path` field is relative to Navidrome's own music root and has to be
    resolved against it to get a usable absolute path."""
    return scan_configured() and bool(str(settings.navidrome_music_root))


def _auth_params() -> dict:
    salt = secrets.token_hex(6)
    token = hashlib.md5((settings.navidrome_password + salt).encode()).hexdigest()
    return {"u": settings.navidrome_username, "t": token, "s": salt, "v": "1.16.1", "c": "crate", "f": "json"}


def search_tracks(title: str, artist: str | None) -> list[TrackMatch]:
    """Search Navidrome's (Subsonic) library for songs matching
    title+artist (normalized exact match). Returns every raw match found --
    unverified: the caller is responsible for confirming each path is real,
    isn't crate's own file, and clearing the dedupe quality gate before
    treating any of them as a genuine duplicate. Paths are resolved against
    NAVIDROME_MUSIC_ROOT since Subsonic's `path` field is relative to the
    server's own music root. Returns an empty list if nothing matches,
    Navidrome isn't configured, or the lookup fails.

    Fails open on any HTTP error, same rationale as jellyfin.search_tracks:
    a transient failure must never look like "confirmed duplicate."
    """
    if not is_configured():
        return []

    base = settings.navidrome_url.rstrip("/")
    params = {**_auth_params(), "query": title, "songCount": 25, "albumCount": 0, "artistCount": 0}

    try:
        with httpx.Client(timeout=10.0) as client:
            resp = client.get(f"{base}/rest/search3.view", params=params)
        resp.raise_for_status()
        songs = resp.json().get("subsonic-response", {}).get("searchResult3", {}).get("song", [])
    except httpx.HTTPError as exc:
        log.warning("Navidrome dedupe lookup failed: %s", exc)
        return []

    matches: list[TrackMatch] = []
    for song in songs:
        if not titles_match(song.get("title"), song.get("artist"), title, artist):
            continue
        rel = song.get("path")
        if not rel:
            continue
        bitrate = song.get("bitRate")
        suffix = (song.get("suffix") or "").lower()
        matches.append(
            TrackMatch(
                path=(settings.navidrome_music_root / rel).resolve(),
                bitrate_kbps=int(bitrate) if bitrate else None,
                lossless=suffix in LOSSLESS_FORMATS,
            )
        )
    return matches


def trigger_scan() -> None:
    """Best-effort Subsonic scan trigger. Navidrome indexes new files fast
    on its own, so this is a nice-to-have nudge rather than load-bearing --
    same fire-and-forget shape as jellyfin.trigger_scan."""
    if not scan_configured():
        log.debug("Navidrome not configured -- skipping scan trigger")
        return

    try:
        with httpx.Client(timeout=10.0) as client:
            resp = client.get(
                f"{settings.navidrome_url.rstrip('/')}/rest/startScan.view", params=_auth_params()
            )
        resp.raise_for_status()
    except httpx.HTTPError as exc:
        log.warning("Navidrome scan trigger failed: %s", exc)
