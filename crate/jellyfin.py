from __future__ import annotations

import logging

import httpx

from .config import settings

log = logging.getLogger(__name__)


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
