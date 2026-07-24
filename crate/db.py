from __future__ import annotations

import re
import sqlite3
import uuid
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Iterator, Optional

from .config import settings

_TRACK_NUM_RE = re.compile(r"^(\d+)\s*-\s*")

SCHEMA = """
CREATE TABLE IF NOT EXISTS playlists (
    yt_id           TEXT PRIMARY KEY,
    slug            TEXT UNIQUE NOT NULL,
    title           TEXT NOT NULL,
    url             TEXT NOT NULL,
    synced          INTEGER NOT NULL DEFAULT 0,
    interval_hours  REAL,
    last_checked    TEXT,
    created_at      TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS jobs (
    id          TEXT PRIMARY KEY,
    slug        TEXT,
    url         TEXT,
    status      TEXT NOT NULL DEFAULT 'pending',
    message     TEXT,
    current     INTEGER,
    total       INTEGER,
    created_at  TEXT NOT NULL,
    updated_at  TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS runs (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    slug        TEXT NOT NULL,
    started_at  TEXT NOT NULL,
    finished_at TEXT,
    added       INTEGER NOT NULL DEFAULT 0,
    skipped     INTEGER NOT NULL DEFAULT 0,
    failed      INTEGER NOT NULL DEFAULT 0,
    error       TEXT
);

-- Maps each downloaded file back to its source video id, per playlist.
-- Exists so PRUNE_REMOVED can know which local file to delete when a video
-- disappears from the source playlist -- filenames alone don't encode this.
CREATE TABLE IF NOT EXISTS tracks (
    slug        TEXT NOT NULL,
    video_id    TEXT NOT NULL,
    path        TEXT NOT NULL,
    added_at    TEXT NOT NULL,
    PRIMARY KEY (slug, video_id)
);

-- Small persistent key/value store. Currently just remembers which media
-- server backend was active last time crate ran, so a Jellyfin<->Navidrome
-- switch can be detected and reconciled automatically (see
-- mediaserver.check_and_record_backend_switch).
CREATE TABLE IF NOT EXISTS meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
"""


def _now() -> str:
    return datetime.now(timezone.utc).isoformat()


@contextmanager
def get_conn() -> Iterator[sqlite3.Connection]:
    settings.ensure_dirs()
    conn = sqlite3.connect(settings.db_path, timeout=30)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA foreign_keys=ON")
    try:
        yield conn
        conn.commit()
    finally:
        conn.close()


def init_db() -> None:
    with get_conn() as conn:
        conn.executescript(SCHEMA)
        # Defensive migration for pre-existing dbs from before progress tracking.
        existing_cols = {row["name"] for row in conn.execute("PRAGMA table_info(jobs)")}
        for col in ("current", "total"):
            if col not in existing_cols:
                conn.execute(f"ALTER TABLE jobs ADD COLUMN {col} INTEGER")

        # Defensive migration for pre-existing dbs from before dedupe:
        # `kind` distinguishes a crate-owned local file from a dedupe match
        # living elsewhere; `seq` is an explicit ordering column, replacing
        # filename-prefix sniffing (needed once a playlist can mix local and
        # external rows, which won't share a filename convention).
        track_cols = {row["name"] for row in conn.execute("PRAGMA table_info(tracks)")}
        if "kind" not in track_cols:
            conn.execute("ALTER TABLE tracks ADD COLUMN kind TEXT NOT NULL DEFAULT 'local'")
        if "seq" not in track_cols:
            conn.execute("ALTER TABLE tracks ADD COLUMN seq INTEGER")
            # Backfill from today's filename-prefix convention ("001 - Title.mp3")
            # so the first post-upgrade m3u rebuild doesn't silently reorder
            # already-downloaded playlists.
            for row in conn.execute("SELECT slug, video_id, path FROM tracks"):
                m = _TRACK_NUM_RE.match(Path(row["path"]).name)
                if m:
                    conn.execute(
                        "UPDATE tracks SET seq = ? WHERE slug = ? AND video_id = ?",
                        (int(m.group(1)), row["slug"], row["video_id"]),
                    )


@dataclass
class Playlist:
    yt_id: str
    slug: str
    title: str
    url: str
    synced: bool
    interval_hours: Optional[float]
    last_checked: Optional[str]
    created_at: str

    @classmethod
    def from_row(cls, row: sqlite3.Row) -> "Playlist":
        return cls(
            yt_id=row["yt_id"],
            slug=row["slug"],
            title=row["title"],
            url=row["url"],
            synced=bool(row["synced"]),
            interval_hours=row["interval_hours"],
            last_checked=row["last_checked"],
            created_at=row["created_at"],
        )


def slug_taken_by_other(conn: sqlite3.Connection, slug: str, yt_id: str) -> bool:
    row = conn.execute(
        "SELECT yt_id FROM playlists WHERE slug = ? AND yt_id != ?", (slug, yt_id)
    ).fetchone()
    return row is not None


def get_playlist_by_yt_id(conn: sqlite3.Connection, yt_id: str) -> Optional[Playlist]:
    row = conn.execute("SELECT * FROM playlists WHERE yt_id = ?", (yt_id,)).fetchone()
    return Playlist.from_row(row) if row else None


def get_playlist_by_slug(conn: sqlite3.Connection, slug: str) -> Optional[Playlist]:
    row = conn.execute("SELECT * FROM playlists WHERE slug = ?", (slug,)).fetchone()
    return Playlist.from_row(row) if row else None


def list_playlists(conn: sqlite3.Connection) -> list[Playlist]:
    rows = conn.execute("SELECT * FROM playlists ORDER BY created_at DESC").fetchall()
    return [Playlist.from_row(r) for r in rows]


def upsert_playlist(
    conn: sqlite3.Connection, *, yt_id: str, slug: str, title: str, url: str
) -> Playlist:
    existing = get_playlist_by_yt_id(conn, yt_id)
    if existing:
        conn.execute(
            "UPDATE playlists SET title = ?, url = ? WHERE yt_id = ?",
            (title, url, yt_id),
        )
        return get_playlist_by_yt_id(conn, yt_id)  # type: ignore[return-value]
    conn.execute(
        "INSERT INTO playlists (yt_id, slug, title, url, synced, created_at) "
        "VALUES (?, ?, ?, ?, 0, ?)",
        (yt_id, slug, title, url, _now()),
    )
    return get_playlist_by_yt_id(conn, yt_id)  # type: ignore[return-value]


def set_synced(conn: sqlite3.Connection, slug: str, synced: bool) -> None:
    conn.execute("UPDATE playlists SET synced = ? WHERE slug = ?", (int(synced), slug))


def set_interval(conn: sqlite3.Connection, slug: str, hours: Optional[float]) -> None:
    """Per-playlist sync interval override. None clears it back to the
    global SYNC_INTERVAL_HOURS default (see due_for_sync)."""
    conn.execute("UPDATE playlists SET interval_hours = ? WHERE slug = ?", (hours, slug))


def delete_playlist(conn: sqlite3.Connection, slug: str) -> None:
    """Drop a playlist's DB rows (playlist + its jobs/runs/tracks history).
    Does not touch anything on disk -- see core.remove_playlist for that."""
    conn.execute("DELETE FROM jobs WHERE slug = ?", (slug,))
    conn.execute("DELETE FROM runs WHERE slug = ?", (slug,))
    conn.execute("DELETE FROM tracks WHERE slug = ?", (slug,))
    conn.execute("DELETE FROM playlists WHERE slug = ?", (slug,))


def record_track(
    conn: sqlite3.Connection,
    slug: str,
    video_id: str,
    path: str,
    *,
    kind: str = "local",
    seq: Optional[int] = None,
) -> None:
    conn.execute(
        "INSERT OR REPLACE INTO tracks (slug, video_id, path, added_at, kind, seq) "
        "VALUES (?, ?, ?, ?, ?, ?)",
        (slug, video_id, path, _now(), kind, seq),
    )


def mark_track_external(conn: sqlite3.Connection, slug: str, video_id: str, external_path: str) -> None:
    """Reconciliation flip: a previously-local row's file was deleted
    elsewhere by the caller; this just repoints the DB row. Never touches
    disk itself."""
    conn.execute(
        "UPDATE tracks SET path = ?, kind = 'external' WHERE slug = ? AND video_id = ?",
        (external_path, slug, video_id),
    )


def tracks_for_playlist(conn: sqlite3.Connection, slug: str) -> list[dict]:
    rows = conn.execute("SELECT * FROM tracks WHERE slug = ?", (slug,)).fetchall()
    return [dict(r) for r in rows]


def ordered_tracks_for_playlist(conn: sqlite3.Connection, slug: str) -> list[dict]:
    """Like tracks_for_playlist, but in m3u display order. NULL seq (rows
    from before the dedupe migration that had no filename-prefix to backfill
    from) sorts last, then by insertion order."""
    rows = conn.execute(
        "SELECT * FROM tracks WHERE slug = ? ORDER BY COALESCE(seq, 2147483647), added_at",
        (slug,),
    ).fetchall()
    return [dict(r) for r in rows]


def tracks_with_path_prefix(conn: sqlite3.Connection, prefix: str) -> list[dict]:
    """External rows (any playlist) whose path lives under `prefix`. Used to
    find playlists that deduped against a file physically inside a playlist
    folder that's about to be purged."""
    rows = conn.execute(
        "SELECT * FROM tracks WHERE kind = 'external' AND path LIKE ? || '%'", (prefix,)
    ).fetchall()
    return [dict(r) for r in rows]


def delete_track(conn: sqlite3.Connection, slug: str, video_id: str) -> None:
    conn.execute("DELETE FROM tracks WHERE slug = ? AND video_id = ?", (slug, video_id))


def touch_last_checked(conn: sqlite3.Connection, slug: str) -> None:
    conn.execute("UPDATE playlists SET last_checked = ? WHERE slug = ?", (_now(), slug))


def due_for_sync(conn: sqlite3.Connection, default_interval_hours: float) -> list[Playlist]:
    due: list[Playlist] = []
    for p in list_playlists(conn):
        if not p.synced:
            continue
        interval = timedelta(hours=p.interval_hours or default_interval_hours)
        if p.last_checked is None:
            due.append(p)
            continue
        last = datetime.fromisoformat(p.last_checked)
        if datetime.now(timezone.utc) - last >= interval:
            due.append(p)
    return due


# --- jobs -----------------------------------------------------------------


def create_job(conn: sqlite3.Connection, *, url: Optional[str] = None, slug: Optional[str] = None) -> str:
    job_id = uuid.uuid4().hex
    now = _now()
    conn.execute(
        "INSERT INTO jobs (id, slug, url, status, message, created_at, updated_at) "
        "VALUES (?, ?, ?, 'pending', '', ?, ?)",
        (job_id, slug, url, now, now),
    )
    return job_id


def update_job(
    conn: sqlite3.Connection,
    job_id: str,
    *,
    status: str,
    message: str = "",
    current: Optional[int] = None,
    total: Optional[int] = None,
) -> None:
    conn.execute(
        "UPDATE jobs SET status = ?, message = ?, "
        "current = COALESCE(?, current), total = COALESCE(?, total), updated_at = ? "
        "WHERE id = ?",
        (status, message, current, total, _now(), job_id),
    )


def set_job_slug(conn: sqlite3.Connection, job_id: str, slug: str) -> None:
    """Attach a job to the playlist it turned out to resolve to. Needed for
    ad-hoc pulls: the slug isn't known until yt-dlp resolves the playlist,
    which happens after the job row is created with slug=NULL -- without
    this, latest_active_job() can never find an in-flight pull, so a reload
    mid-download shows no progress at all."""
    conn.execute("UPDATE jobs SET slug = ?, updated_at = ? WHERE id = ?", (slug, _now(), job_id))


def get_job(conn: sqlite3.Connection, job_id: str) -> Optional[dict]:
    row = conn.execute("SELECT * FROM jobs WHERE id = ?", (job_id,)).fetchone()
    return dict(row) if row else None


def latest_active_job(conn: sqlite3.Connection, slug: str) -> Optional[dict]:
    """The in-flight job (if any) for a playlist -- used so a page reload
    mid-download can immediately resume showing live progress instead of
    the deck just disappearing."""
    row = conn.execute(
        "SELECT * FROM jobs WHERE slug = ? AND status IN ('pending', 'running') "
        "ORDER BY created_at DESC LIMIT 1",
        (slug,),
    ).fetchone()
    return dict(row) if row else None


# --- runs -------------------------------------------------------------------


def start_run(conn: sqlite3.Connection, slug: str) -> int:
    cur = conn.execute(
        "INSERT INTO runs (slug, started_at) VALUES (?, ?)", (slug, _now())
    )
    return cur.lastrowid


def finish_run(
    conn: sqlite3.Connection,
    run_id: int,
    *,
    added: int = 0,
    skipped: int = 0,
    failed: int = 0,
    error: Optional[str] = None,
) -> None:
    conn.execute(
        "UPDATE runs SET finished_at = ?, added = ?, skipped = ?, failed = ?, error = ? "
        "WHERE id = ?",
        (_now(), added, skipped, failed, error, run_id),
    )


def last_run(conn: sqlite3.Connection, slug: str) -> Optional[dict]:
    row = conn.execute(
        "SELECT * FROM runs WHERE slug = ? ORDER BY id DESC LIMIT 1", (slug,)
    ).fetchone()
    return dict(row) if row else None


def recent_runs(conn: sqlite3.Connection, slug: str, limit: int = 20) -> list[dict]:
    rows = conn.execute(
        "SELECT * FROM runs WHERE slug = ? ORDER BY id DESC LIMIT ?", (slug, limit)
    ).fetchall()
    return [dict(r) for r in rows]


# --- meta -------------------------------------------------------------------


def get_meta(conn: sqlite3.Connection, key: str) -> Optional[str]:
    row = conn.execute("SELECT value FROM meta WHERE key = ?", (key,)).fetchone()
    return row["value"] if row else None


def set_meta(conn: sqlite3.Connection, key: str, value: str) -> None:
    conn.execute(
        "INSERT INTO meta (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        (key, value),
    )
