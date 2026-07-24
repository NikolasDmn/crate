from __future__ import annotations

import logging
from pathlib import Path

import httpx

from .config import settings
from .matching import LOSSLESS_FORMATS, TrackMatch, titles_match

log = logging.getLogger(__name__)


def scan_configured() -> bool:
    """Enough config present to trigger a scan (what trigger_scan itself has
    always required). Deliberately looser than is_configured() -- scan-only
    setups that predate dedupe (no JELLYFIN_USER_ID) must keep working
    exactly as before."""
    return bool(settings.jellyfin_url and settings.jellyfin_api_key)


def is_configured() -> bool:
    """Dedupe-capable: jellyfin_user_id is additionally required, because
    the Items search endpoint is scoped to a user."""
    return scan_configured() and bool(settings.jellyfin_user_id)


def _translate_path(raw: str) -> Path:
    """Rewrite a Jellyfin-reported path through JELLYFIN_PATH_FROM/TO, for
    setups where Jellyfin mounts the same storage at a different
    in-container path than crate's own MUSIC_ROOT. A no-op if either is
    unset, or if the reported path doesn't start with the configured
    prefix."""
    if settings.jellyfin_path_from and raw.startswith(settings.jellyfin_path_from):
        raw = settings.jellyfin_path_to + raw[len(settings.jellyfin_path_from):]
    return Path(raw)


def search_tracks(title: str, artist: str | None) -> list[TrackMatch]:
    """Search Jellyfin's library for audio items matching title+artist
    (normalized exact match). Returns every raw match found -- unverified:
    the caller is responsible for confirming each path is real, isn't
    crate's own file, and clearing the dedupe quality gate before treating
    any of them as a genuine duplicate. Returns an empty list if nothing
    matches, Jellyfin isn't configured, or the lookup fails.

    Fails open on any HTTP error: a transient failure must never look like
    "confirmed duplicate" to a caller.
    """
    if not is_configured():
        return []

    base = settings.jellyfin_url.rstrip("/")
    url = f"{base}/Users/{settings.jellyfin_user_id}/Items"
    params = {
        "searchTerm": title,
        "IncludeItemTypes": "Audio",
        "Recursive": "true",
        "Fields": "Path,ArtistItems,MediaSources",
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
        return []

    matches: list[TrackMatch] = []
    for item in items:
        artist_candidates = [a.get("Name") for a in item.get("ArtistItems", []) if a.get("Name")]
        if not artist_candidates and item.get("AlbumArtist"):
            artist_candidates = [item["AlbumArtist"]]
        if not any(titles_match(item.get("Name"), a, title, artist) for a in artist_candidates):
            continue
        raw_path = item.get("Path")
        if not raw_path:
            continue
        path = _translate_path(raw_path)

        sources = item.get("MediaSources") or []
        container = ((sources[0].get("Container") if sources else None) or path.suffix.lstrip(".")).lower()
        bitrate_kbps = None
        if sources and sources[0].get("Bitrate"):
            bitrate_kbps = int(sources[0]["Bitrate"]) // 1000

        matches.append(
            TrackMatch(path=path, bitrate_kbps=bitrate_kbps, lossless=container in LOSSLESS_FORMATS)
        )
    return matches


def trigger_scan() -> None:
    """Kick off a Jellyfin library scan so newly-added tracks/playlists show
    up without waiting for the next scheduled scan. Best-effort: a failure
    here shouldn't fail the whole pull, since the scheduled Jellyfin scan
    will eventually pick the changes up anyway.
    """
    if not scan_configured():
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
