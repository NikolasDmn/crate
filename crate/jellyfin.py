from __future__ import annotations

import logging
from pathlib import Path

import httpx

from .config import settings

log = logging.getLogger(__name__)


def scan_configured() -> bool:
    """Enough config present to trigger a scan (what trigger_scan itself has
    always required). Deliberately looser than is_configured() -- scan-only
    setups with no JELLYFIN_USER_ID must keep working exactly as before."""
    return bool(settings.jellyfin_url and settings.jellyfin_api_key)


def is_configured() -> bool:
    """Search-capable: jellyfin_user_id is additionally required, because
    the Items endpoint is scoped to a user."""
    return scan_configured() and bool(settings.jellyfin_user_id)


def translate_path(raw: str) -> Path:
    """Rewrite a Jellyfin-reported path through JELLYFIN_PATH_FROM/TO.

    Diagnostics only. Nothing safety-critical may depend on this: v0.2's two
    data-loss bugs were both prefix-math failures here. Ownership is decided
    by library id (see the search in matching/reconcile), and m3u entries are
    written either relative (pool) or verbatim as Jellyfin reported them
    (external), so neither path needs translating.
    """
    if settings.jellyfin_path_from and raw.startswith(settings.jellyfin_path_from):
        raw = settings.jellyfin_path_to + raw[len(settings.jellyfin_path_from):]
    return Path(raw)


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
