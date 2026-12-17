"""YouTube Music search for the listen page. No account: ytmusicapi's
anonymous mode is enough for search and album pages."""

from __future__ import annotations

import logging
from concurrent.futures import ThreadPoolExecutor
from typing import Any

log = logging.getLogger(__name__)

_client: Any = None


class SearchFailed(Exception):
    """YouTube Music could not be asked. Search still shows the library."""


def _yt():
    global _client
    if _client is None:
        from ytmusicapi import YTMusic

        _client = YTMusic()
    return _client


def _art(thumbs: list[dict] | None) -> str | None:
    """The biggest thumbnail, which ytmusicapi lists smallest first."""
    if not thumbs:
        return None
    return max(thumbs, key=lambda t: t.get("width") or 0).get("url")


def _artist(item: dict) -> str | None:
    names = [a["name"] for a in item.get("artists") or [] if a.get("name")]
    return ", ".join(names) or None


def _song(item: dict) -> dict | None:
    if not item.get("videoId"):
        return None
    seconds = item.get("duration_seconds")
    return {
        "kind": "song",
        "id": f"yt:{item['videoId']}",
        "source": "youtube",
        "video_id": item["videoId"],
        "title": item.get("title") or "",
        "artist": _artist(item),
        "album": (item.get("album") or {}).get("name"),
        "duration_ms": int(seconds * 1000) if seconds else None,
        "art": _art(item.get("thumbnails")),
    }


def search(term: str) -> dict[str, list[dict]]:
    """Songs, albums and artists for `term`. Raises SearchFailed."""

    def run(kind: str, limit: int):
        return _yt().search(term, filter=kind, limit=limit)

    try:
        with ThreadPoolExecutor(max_workers=3) as pool:
            songs = pool.submit(run, "songs", 12)
            albums = pool.submit(run, "albums", 8)
            artists = pool.submit(run, "artists", 5)
            raw = songs.result(), albums.result(), artists.result()
    except Exception as exc:  # noqa: BLE001 -- ytmusicapi raises assorted things
        raise SearchFailed(str(exc)) from exc

    return {
        "songs": [s for s in map(_song, raw[0]) if s],
        "albums": [
            {
                "kind": "album",
                "id": f"yt:{a['browseId']}",
                "source": "youtube",
                "title": a.get("title") or "",
                "artist": _artist(a),
                "year": a.get("year"),
                "art": _art(a.get("thumbnails")),
            }
            for a in raw[1]
            if a.get("browseId")
        ],
        "artists": [
            {
                "kind": "artist",
                "id": f"yt:{a['browseId']}",
                "source": "youtube",
                "name": a.get("artist") or "",
                "art": _art(a.get("thumbnails")),
            }
            for a in raw[2]
            if a.get("browseId")
        ],
    }


def album(browse_id: str) -> dict:
    """One album with its songs. Raises SearchFailed."""
    try:
        data = _yt().get_album(browse_id)
    except Exception as exc:  # noqa: BLE001
        raise SearchFailed(str(exc)) from exc
    art = _art(data.get("thumbnails"))
    songs = []
    for t in data.get("tracks") or []:
        song = _song({**t, "thumbnails": t.get("thumbnails") or data.get("thumbnails")})
        if song:
            song["album"] = data.get("title")
            songs.append(song)
    return {
        "id": f"yt:{browse_id}",
        "source": "youtube",
        "title": data.get("title") or "",
        "artist": _artist(data),
        "year": data.get("year"),
        "art": art,
        "songs": songs,
    }
