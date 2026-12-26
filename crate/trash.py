"""Where swapped and pruned songs go for a few days, so a wrong delete can be
undone. Files move to .crate/trash, outside what the media server indexes, and
are emptied after TRASH_DAYS.

A restored song has to be on a playlist, or the next prune takes it again: a
swapped one goes back where it was, anything else onto a playlist called
"Restored". The automatic swap then leaves it alone.
"""

from __future__ import annotations

import json
import logging
import shutil
import sqlite3
import time
from pathlib import Path

from . import db
from .config import settings

log = logging.getLogger(__name__)

SWAPPED = "swapped"
PRUNED = "pruned"
RESTORED_SLUG = "restored"
_DAY = 86400


class RestoreFailed(Exception):
    """The message is shown to the user."""


def trash_dir() -> Path:
    return settings.state_dir / "trash"


def put(conn: sqlite3.Connection, row: dict, path: Path, reason: str, slugs: list[str] = ()) -> None:
    """Take a pool file out of the pool. Call inside the transaction that
    deletes its row, so a failed move keeps the row."""
    if settings.trash_days <= 0 or not path.exists():
        path.unlink(missing_ok=True)
        return
    trash_dir().mkdir(parents=True, exist_ok=True)
    now = time.time()
    # Not the pool name: it can already be as long as a file name may be.
    name = f"{row['video_id']}.{int(now * 1000)}{path.suffix}"
    conn.execute(
        "INSERT INTO trash (video_id, file, name, title, artist, duration_ms, reason, playlists, deleted_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        (row["video_id"], name, path.name, row.get("title"), row.get("artist"),
         row.get("duration_ms"), reason, json.dumps(list(slugs)), now),
    )
    shutil.move(path, trash_dir() / name)


def entries(*, now: float | None = None) -> list[dict]:
    now = now or time.time()
    with db.get_conn() as conn:
        rows = conn.execute("SELECT * FROM trash ORDER BY deleted_at DESC").fetchall()
    return [
        {
            "id": r["id"],
            "title": r["title"] or r["name"],
            "artist": r["artist"],
            "reason": r["reason"],
            "days_left": max(1, round(settings.trash_days - (now - r["deleted_at"]) / _DAY)),
        }
        for r in rows
    ]


def empty_expired(*, now: float | None = None) -> int:
    cutoff = (now or time.time()) - max(settings.trash_days, 0) * _DAY
    with db.get_conn() as conn:
        old = conn.execute("SELECT id, file FROM trash WHERE deleted_at <= ?", (cutoff,)).fetchall()
    for row in old:
        with db.get_conn() as conn:
            conn.execute("DELETE FROM trash WHERE id = ?", (row["id"],))
            (trash_dir() / row["file"]).unlink(missing_ok=True)
    if old:
        log.info("emptied %d song(s) from the trash", len(old))
    return len(old)


def keeps_mp3(video_id: str) -> bool:
    """Whether someone restored this song, so it isn't swapped by itself again."""
    with db.get_conn() as conn:
        return bool(db.get_meta(conn, f"keep-mp3:{video_id}"))


def _restored_playlist(conn: sqlite3.Connection) -> str:
    playlist = db.get_playlist_by_slug(conn, RESTORED_SLUG)
    if playlist is not None and playlist.local and not playlist.owner:
        return playlist.slug
    slug = db.unique_slug(conn, RESTORED_SLUG, "")
    return db.create_local_playlist(conn, slug=slug, title="Restored").slug


def restore(entry_id: int) -> list[str]:
    """Put a song back in the pool. Returns the titles of the playlists it is
    on now."""
    # core imports this module
    from . import core, listen

    with db.get_conn() as conn:
        entry = conn.execute("SELECT * FROM trash WHERE id = ?", (entry_id,)).fetchone()
    if entry is None:
        raise RestoreFailed("That song isn't in the trash any more.")
    video_id = entry["video_id"]
    source = trash_dir() / entry["file"]
    target = settings.pool_dir / entry["name"]
    before = json.loads(entry["playlists"])
    # The playlists are rewritten below; keep what was added on the server first.
    for slug in before:
        with core._lock_for(slug):
            core.adopt_server_additions(slug)

    with core.pool_lock():
        with db.get_conn() as conn:
            if db.get_pool_track(conn, video_id) is not None or target.exists():
                raise RestoreFailed("crate already has this song again.")
            if not source.exists():
                raise RestoreFailed("The file is no longer in the trash.")
            db.record_pool_track(
                conn, video_id, str(target), title=entry["title"], artist=entry["artist"],
                duration_ms=entry["duration_ms"],
            )
            link = db.get_video_link(conn, video_id)
            slugs: list[str] = []
            moved: list[int] = []
            if link is not None:
                for slug in before:
                    ids = [
                        r["id"] for r in conn.execute(
                            "SELECT id FROM playlist_items WHERE slug = ? AND external_id = ?", (slug, link)
                        )
                    ]
                    if ids:
                        moved += ids
                        slugs.append(slug)
            db.repoint_items_to_video(conn, moved, video_id)
            db.delete_video_link(conn, video_id)
            if not slugs:
                slug = _restored_playlist(conn)
                db.append_playlist_item(conn, slug, {"source": "pool", "video_id": video_id})
                slugs = [slug]
            db.set_meta(conn, f"keep-mp3:{video_id}", "1")
            conn.execute("UPDATE wants SET status = 'candidate' WHERE video_id = ? AND status = 'done'", (video_id,))
            conn.execute("DELETE FROM trash WHERE id = ?", (entry_id,))
            shutil.move(source, target)
        core.add_to_archive(video_id)

    titles = []
    for slug in slugs:
        with core._lock_for(slug):
            listen._finish_playlist(slug)
        with db.get_conn() as conn:
            titles.append(db.get_playlist_by_slug(conn, slug).title)
    return titles
