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


def _length_ms(text: str | None) -> int | None:
    """"3:20" or "1:02:03" as milliseconds."""
    if not text:
        return None
    try:
        parts = [int(x) for x in text.split(":")]
    except ValueError:
        return None
    seconds = 0
    for part in parts:
        seconds = seconds * 60 + part
    return seconds * 1000 or None


def related(video_id: str, limit: int = 25) -> list[dict]:
    """Songs YouTube Music's radio plays after `video_id`, best guess first.
    The seed itself is left out. Raises SearchFailed."""
    try:
        data = _yt().get_watch_playlist(videoId=video_id, radio=True, limit=limit)
    except Exception as exc:  # noqa: BLE001
        raise SearchFailed(str(exc)) from exc
    songs = []
    for t in data.get("tracks") or []:
        if not t.get("videoId") or t["videoId"] == video_id:
            continue
        songs.append(
            {
                "kind": "song",
                "id": f"yt:{t['videoId']}",
                "source": "youtube",
                "video_id": t["videoId"],
                "title": t.get("title") or "",
                "artist": _artist(t),
                "album": (t.get("album") or {}).get("name"),
                "duration_ms": t.get("duration_seconds") and int(t["duration_seconds"] * 1000) or _length_ms(t.get("length")),
                "art": _art(t.get("thumbnail") or t.get("thumbnails")),
            }
        )
    return songs


def find_video(title: str, artist: str | None) -> str | None:
    """The video id of the best song match for a title and artist, to seed a
    radio from a song crate only knows by name. None if nothing matches."""
    try:
        hits = _yt().search(f"{title} {artist or ''}".strip(), filter="songs", limit=1)
    except Exception as exc:  # noqa: BLE001
        raise SearchFailed(str(exc)) from exc
    return hits[0].get("videoId") if hits else None


def search_songs(query: str, limit: int = 5) -> list[dict]:
    """Raw song hits for a query, best first. Raises SearchFailed."""
    try:
        return _yt().search(query, filter="songs", limit=limit)
    except Exception as exc:  # noqa: BLE001
        raise SearchFailed(str(exc)) from exc
