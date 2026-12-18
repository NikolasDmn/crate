"""The little of Lidarr's API that FLAC upgrades need.

Lidarr is only asked to get one album as lossless. It never gets to decide
what crate keeps: crate's own reconcile does that, after proof.
"""

from __future__ import annotations

import logging
from typing import Optional

import httpx

from .config import settings

log = logging.getLogger(__name__)

TIMEOUT = 30.0


class LidarrError(Exception):
    pass


def configured() -> bool:
    return bool(settings.lidarr_url.strip() and settings.lidarr_api_key.strip())


def _call(method: str, path: str, *, params: Optional[dict] = None, body=None):
    url = settings.lidarr_url.rstrip("/") + "/api/v1" + path
    try:
        resp = httpx.request(
            method, url, params=params, json=body, timeout=TIMEOUT,
            headers={"X-Api-Key": settings.lidarr_api_key},
        )
        resp.raise_for_status()
        return resp.json() if resp.content else None
    except httpx.HTTPStatusError as exc:
        raise LidarrError(f"Lidarr said {exc.response.status_code} for {path}") from exc
    except (httpx.HTTPError, ValueError) as exc:
        raise LidarrError(f"Lidarr didn't answer: {exc}") from exc


def find_artist(mb_artist_id: str) -> Optional[dict]:
    for artist in _call("GET", "/artist") or []:
        if artist.get("foreignArtistId") == mb_artist_id:
            return artist
    return None


def _profile_id(kind: str, name: str) -> int:
    profiles = _call("GET", f"/{kind}") or []
    for p in profiles:
        if p.get("name", "").lower() == name.lower():
            return p["id"]
    names = ", ".join(p.get("name", "?") for p in profiles) or "none"
    raise LidarrError(f"Lidarr has no {kind} named {name!r} (it has: {names})")


def add_artist(mb_artist_id: str) -> dict:
    """Add an artist unmonitored, so Lidarr grabs nothing but what we ask for."""
    found = _call("GET", "/artist/lookup", params={"term": f"lidarr:{mb_artist_id}"}) or []
    if not found:
        raise LidarrError("Lidarr can't find that artist")
    root = settings.lidarr_root_folder
    if not root:
        roots = _call("GET", "/rootfolder") or []
        if not roots:
            raise LidarrError("Lidarr has no root folder")
        root = roots[0]["path"]
    body = {
        **found[0],
        "qualityProfileId": _profile_id("qualityprofile", settings.lidarr_quality_profile),
        "metadataProfileId": _profile_id("metadataprofile", settings.lidarr_metadata_profile),
        "rootFolderPath": root,
        "monitored": False,
        "addOptions": {"monitor": "none", "searchForMissingAlbums": False},
    }
    return _call("POST", "/artist", body=body)


def find_album(artist_id: int, mb_release_group_id: str) -> Optional[dict]:
    for album in _call("GET", "/album", params={"artistId": artist_id}) or []:
        if album.get("foreignAlbumId") == mb_release_group_id:
            return album
    return None


def monitor_and_search(album_id: int) -> None:
    _call("PUT", "/album/monitor", body={"albumIds": [album_id], "monitored": True})
    _call("POST", "/command", body={"name": "AlbumSearch", "albumIds": [album_id]})


def album_state(album_id: int) -> dict:
    """{files, queued}: tracks Lidarr has imported for the album, and whether
    a download for it is in Lidarr's queue."""
    album = _call("GET", f"/album/{album_id}") or {}
    queue = _call("GET", "/queue", params={"albumIds": album_id, "pageSize": 20}) or {}
    return {
        "files": int((album.get("statistics") or {}).get("trackFileCount") or 0),
        "queued": bool(queue.get("records")),
    }
