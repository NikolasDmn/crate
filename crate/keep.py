"""Keep one YouTube song without putting it on a playlist here.

The phone app edits playlists on the music server itself, so all it needs
from crate is the song's id there. A kept song is marked, and a prune never
removes it (the database refuses).
"""

from __future__ import annotations

import logging
import threading
import time
from pathlib import Path

from . import db, listen, matching, media

log = logging.getLogger(__name__)

SCAN_AGAIN = 45  # seconds between asking the server to look for the new file
_running: dict[str, dict] = {}
_lock = threading.Lock()


def _on_server(path: str, title: str, artist: str | None, duration_ms: int | None) -> str | None:
    """The item id of a pool file, once the music server has scanned it."""
    if not title:
        return None
    songs = media.search_listen(title, 50)["songs"]
    for song in songs:
        if song.path and Path(song.path).name == Path(path).name:
            return song.item_id
    # Navidrome makes paths up from the tags unless told otherwise, so there the
    # tags crate wrote have to do.
    for song in songs:
        made_up = not (song.path or "").startswith("/")
        near = not duration_ms or not song.duration_ms or abs(song.duration_ms - duration_ms) <= 2000
        if made_up and near and matching.normalize(song.title) == matching.normalize(title) and (
            matching.normalize(song.artist or "") == matching.normalize(artist or "")
        ):
            return song.item_id
    return None


def state(video_id: str, title: str = "", artist: str = "") -> dict:
    with db.get_conn() as conn:
        row = db.get_pool_track(conn, video_id)
        saved = conn.execute("SELECT 1 FROM kept_songs WHERE video_id = ?", (video_id,)).fetchone()
        link = db.get_video_link(conn, video_id)
        external = conn.execute(
            "SELECT server_item_id FROM external_tracks WHERE id = ? AND missing_since IS NULL", (link,)
        ).fetchone() if link is not None else None
    if external is not None:
        return {"status": "ready", "item_id": external["server_item_id"]}
    with _lock:
        run_ = dict(_running.get(video_id) or {})
    if run_.get("status") == "error":
        with _lock:
            _running.pop(video_id, None)
        return {"status": "error", "error": run_["error"]}
    if run_.get("status") == "running":
        return {"status": "downloading"}
    if row is None or not saved:
        return {"status": "idle"}
    try:
        item_id = _on_server(row["path"], row["title"] or title, row["artist"] or artist, row["duration_ms"])
    except media.LookupFailed:
        item_id = None
    if item_id:
        with _lock:
            _running.pop(video_id, None)
        return {"status": "ready", "item_id": item_id}
    with _lock:
        last = _running.setdefault(video_id, {"scanned": 0.0})
        due = time.monotonic() - last.get("scanned", 0.0) > SCAN_AGAIN or not last.get("scanned")
        if due:
            last["scanned"] = time.monotonic()
    if due:
        media.trigger_scan()
    return {"status": "scanning"}


def begin(video_id: str) -> dict:
    """Claims the work, so a second request joins it."""
    with _lock:
        if (_running.get(video_id) or {}).get("status") == "running":
            return {"status": "downloading"}
        _running[video_id] = {"status": "running"}
    return {"status": "started"}


def run(video_id: str) -> None:
    try:
        entry = listen.obtain(video_id, lambda *_: None)
        with db.get_conn() as conn:
            if entry["source"] == "pool":
                conn.execute(
                    "INSERT OR IGNORE INTO kept_songs (video_id, kept_at) VALUES (?, ?)", (video_id, time.time())
                )
            else:
                db.set_video_link(conn, video_id, entry["external_id"])
        with _lock:
            _running.pop(video_id, None)
    except listen.AddError as exc:
        with _lock:
            _running[video_id] = {"status": "error", "error": str(exc)}
    except Exception:  # noqa: BLE001 -- yt-dlp's errors are long; the log keeps them
        log.exception("keeping %s failed", video_id)
        with _lock:
            _running[video_id] = {"status": "error", "error": "Couldn't fetch that song from YouTube."}
