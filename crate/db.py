from __future__ import annotations

import json
import sqlite3
import time
import uuid
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Iterator, Optional

from .config import settings

SCHEMA = """
CREATE TABLE IF NOT EXISTS playlists (
    yt_id           TEXT NOT NULL,
    slug            TEXT UNIQUE NOT NULL,
    title           TEXT NOT NULL,
    url             TEXT NOT NULL,
    synced          INTEGER NOT NULL DEFAULT 0,
    interval_hours  REAL,
    last_checked    TEXT,
    created_at      TEXT NOT NULL,
    -- Media server user id. Empty is the server's owner (see accounts.py).
    owner           TEXT NOT NULL DEFAULT '',
    PRIMARY KEY (owner, yt_id)
);

-- People who have signed in, and their sessions. No passwords or media
-- server tokens: a session is only the hash of a random cookie value.
CREATE TABLE IF NOT EXISTS users (
    id          TEXT PRIMARY KEY,
    name        TEXT NOT NULL,
    admin       INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS sessions (
    token_hash  TEXT PRIMARY KEY,
    user_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    expires_at  REAL NOT NULL
);

-- A playlist crate keeps natively on the media server: the server's id for
-- it, and the song ids crate last put there (so anything else found on it
-- later is something somebody added).
CREATE TABLE IF NOT EXISTS native_playlists (
    slug        TEXT PRIMARY KEY,
    server_id   TEXT NOT NULL,
    last_ids    TEXT NOT NULL DEFAULT '[]',
    settled     INTEGER NOT NULL DEFAULT 1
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
    updated_at  TEXT NOT NULL,
    owner       TEXT NOT NULL DEFAULT '',
    title       TEXT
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

-- The pool: one row per audio file crate owns, keyed by source video.
-- A song appears here exactly once regardless of how many playlists use
-- it, which is what makes cross-playlist duplicates structurally
-- impossible rather than something to detect and clean up afterwards.
-- What an artist repair replaced, so it can be undone.
CREATE TABLE IF NOT EXISTS artist_fixes (
    video_id     TEXT PRIMARY KEY,
    old_tag      TEXT NOT NULL,
    old_recorded TEXT,
    new_artist   TEXT NOT NULL,
    fixed_at     TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS pool_tracks (
    video_id    TEXT PRIMARY KEY,
    path        TEXT NOT NULL,
    title       TEXT,
    artist      TEXT,
    duration_ms INTEGER,
    added_at    TEXT NOT NULL
);

-- Files in the user's OWN library that crate references but does not own
-- and must never modify or delete. server_path is stored exactly as the
-- media server reported it, because that is the namespace the m3u is
-- resolved in -- crate itself usually cannot even see these paths.
CREATE TABLE IF NOT EXISTS external_tracks (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    server_item_id TEXT UNIQUE NOT NULL,
    server_path    TEXT NOT NULL,
    title          TEXT,
    artist         TEXT,
    duration_ms    INTEGER,
    first_seen     TEXT NOT NULL,
    -- Set when the item stops resolving on the server. Never acted on
    -- immediately: a single 404 is usually a mid-scan blip, and treating
    -- one as authoritative is how v0.2's _heal_missing_external turned
    -- into a mass-deleter.
    missing_since  TEXT
);

-- Durable "this YouTube video is covered by that library file" link, written
-- when reconcile reclaims a pool file. The video id stays in the download
-- archive, and a later pull resolves it through this link instead of
-- re-downloading it.
CREATE TABLE IF NOT EXISTS video_links (
    video_id    TEXT PRIMARY KEY,
    external_id INTEGER NOT NULL REFERENCES external_tracks(id) ON DELETE CASCADE,
    created_at  TEXT NOT NULL
);

-- Playlist membership and ordering. Surrogate PK (not (slug, position))
-- so reordering can't collide mid-update, and so the same song may
-- legitimately appear twice in one playlist -- v2's tracks PK
-- (slug, video_id) silently collapsed that case.
-- ON DELETE RESTRICT makes the DB itself refuse to drop a pool row that a
-- playlist still points at, rather than trusting call-order to get it right.
CREATE TABLE IF NOT EXISTS playlist_items (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    slug        TEXT NOT NULL,
    position    INTEGER NOT NULL,
    source      TEXT NOT NULL,
    video_id    TEXT REFERENCES pool_tracks(video_id) ON DELETE RESTRICT,
    external_id INTEGER REFERENCES external_tracks(id) ON DELETE RESTRICT,
    added_at    TEXT NOT NULL,
    -- 1 for songs added by hand from the listen page. A source-playlist sync
    -- rebuilds membership from YouTube, and must not throw these away.
    manual      INTEGER NOT NULL DEFAULT 0,
    UNIQUE (slug, position),
    CHECK (
        (source = 'pool'     AND video_id IS NOT NULL AND external_id IS NULL) OR
        (source = 'external' AND external_id IS NOT NULL AND video_id IS NULL)
    )
);

CREATE INDEX IF NOT EXISTS idx_playlist_items_slug     ON playlist_items(slug);
CREATE INDEX IF NOT EXISTS idx_playlist_items_video    ON playlist_items(video_id);
CREATE INDEX IF NOT EXISTS idx_playlist_items_external ON playlist_items(external_id);
CREATE INDEX IF NOT EXISTS idx_pool_tracks_path        ON pool_tracks(path);

-- Chromaprint fingerprints of the user's OWN library, keyed by Jellyfin
-- item id. Only filled from allowlisted-library listings (see
-- fingerprint.index_library). fingerprint is NULL when it couldn't be
-- computed; error says why, and the item is retried on a later pass.
CREATE TABLE IF NOT EXISTS library_fingerprints (
    item_id     TEXT PRIMARY KEY,
    server_path TEXT NOT NULL,
    title       TEXT,
    artist      TEXT,
    duration_ms INTEGER,
    container   TEXT,
    fingerprint BLOB,
    error       TEXT,
    indexed_at  TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_library_fingerprints_duration
    ON library_fingerprints(duration_ms);

-- Cached fingerprints of pool files. No foreign key: this is a cache, and
-- it must never be the thing that blocks a pool row from being removed.
CREATE TABLE IF NOT EXISTS pool_fingerprints (
    video_id    TEXT PRIMARY KEY,
    fingerprint BLOB NOT NULL
);

-- FLAC upgrade picks: songs you play a lot that exist only as crate's MP3
-- copy. One row per pool song that ever crossed the play threshold; the
-- status is what you decided about it (see crate/upgrades.py).
CREATE TABLE IF NOT EXISTS wants (
    video_id             TEXT PRIMARY KEY,
    plays_at_last_prompt INTEGER NOT NULL DEFAULT 0,
    status               TEXT NOT NULL DEFAULT 'candidate',
    snooze_until_plays   INTEGER,
    requested_at         TEXT,
    lidarr_artist_id     INTEGER,
    lidarr_album_id      INTEGER,
    mbid_recording       TEXT,
    note                 TEXT,
    updated_at           TEXT NOT NULL,
    -- What MusicBrainz said it is, so the page can show it and link to it.
    mb_artist_id         TEXT,
    mb_release_group_id  TEXT,
    album_title          TEXT
);

-- Play counts from the scrobble server, rebuilt on every refresh. A cache:
-- losing it only means waiting for the next refresh.
CREATE TABLE IF NOT EXISTS play_counts (
    video_id    TEXT PRIMARY KEY,
    plays_all   INTEGER NOT NULL,
    plays_90d   INTEGER NOT NULL,
    last_played INTEGER
);

-- Small persistent key/value store for crate's own bookkeeping (schema
-- version, migration state).
-- Swapped and pruned songs, kept for a few days (see trash.py).
CREATE TABLE IF NOT EXISTS trash (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    video_id    TEXT NOT NULL,
    file        TEXT NOT NULL,
    name        TEXT NOT NULL,
    title       TEXT,
    artist      TEXT,
    duration_ms INTEGER,
    reason      TEXT NOT NULL,
    playlists   TEXT NOT NULL DEFAULT '[]',
    deleted_at  REAL NOT NULL
);

-- Phones paired with crate (see devices.py), and the one-time codes for it.
CREATE TABLE IF NOT EXISTS devices (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    key_hash    TEXT UNIQUE NOT NULL,
    user_id     TEXT NOT NULL,
    user_name   TEXT NOT NULL DEFAULT '',
    name        TEXT NOT NULL,
    created_at  REAL NOT NULL,
    seen_at     REAL
);

CREATE TABLE IF NOT EXISTS device_codes (
    code_hash   TEXT PRIMARY KEY,
    user_id     TEXT NOT NULL,
    user_name   TEXT NOT NULL DEFAULT '',
    expires_at  REAL NOT NULL
);

-- Pool songs somebody kept from the phone app. They may be on no playlist
-- crate knows, so this row is what stops a prune from deleting the file.
CREATE TABLE IF NOT EXISTS kept_songs (
    video_id    TEXT PRIMARY KEY REFERENCES pool_tracks(video_id) ON DELETE RESTRICT,
    kept_at     REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
"""


def _now() -> str:
    return datetime.now(timezone.utc).isoformat()


def _use_wal(conn: sqlite3.Connection) -> None:
    """A new database is switched once, by whoever opens it first. SQLite does
    not wait for its turn here as it does elsewhere: while another connection
    is busy it answers "locked" at once, whatever the timeout."""
    give_up = time.monotonic() + 30
    while True:
        try:
            conn.execute("PRAGMA journal_mode=WAL")
            return
        except sqlite3.OperationalError as exc:
            if "locked" not in str(exc) or time.monotonic() > give_up:
                raise
            time.sleep(0.02)


@contextmanager
def get_conn() -> Iterator[sqlite3.Connection]:
    settings.ensure_dirs()
    conn = sqlite3.connect(settings.db_path, timeout=30)
    conn.row_factory = sqlite3.Row
    try:
        _use_wal(conn)
        conn.execute("PRAGMA foreign_keys=ON")
        yield conn
        conn.commit()
    finally:
        conn.close()


_PLAYLIST_COLUMNS = "yt_id, slug, title, url, synced, interval_hours, last_checked, created_at"


def _copy_aside(conn: sqlite3.Connection, name: str) -> None:
    copy = sqlite3.connect(settings.state_dir / name)
    try:
        conn.backup(copy)
    finally:
        copy.close()


def _add_playlist_owners() -> None:
    """Rebuild `playlists` with an owner, keyed by (owner, yt_id) so two
    people can import the same YouTube playlist. Existing rows go to the
    server's owner. The database is copied aside first."""
    with get_conn() as conn:
        cols = {row["name"] for row in conn.execute("PRAGMA table_info(playlists)")}
        if not cols or "owner" in cols:
            return
        _copy_aside(conn, "state.db.pre-accounts")
        start = SCHEMA.index("CREATE TABLE IF NOT EXISTS playlists (")
        create = SCHEMA[start : SCHEMA.index("\n);", start) + 3]
        conn.execute("BEGIN")
        conn.execute("ALTER TABLE playlists RENAME TO playlists_old")
        conn.execute(create)
        conn.execute(
            f"INSERT INTO playlists ({_PLAYLIST_COLUMNS}) "
            f"SELECT {_PLAYLIST_COLUMNS} FROM playlists_old"
        )
        conn.execute("DROP TABLE playlists_old")


def init_db() -> None:
    settings.ensure_dirs()
    _add_playlist_owners()
    with get_conn() as conn:
        used_before = conn.execute(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name IN ('playlists', 'tracks')"
        ).fetchone()
        if used_before and not conn.execute("PRAGMA table_info(devices)").fetchone():
            _copy_aside(conn, "state.db.pre-app")
        conn.executescript(SCHEMA)
        # YouTube could not be switched off before, so a server that is being
        # updated keeps it. A new one starts without.
        conn.execute(
            "INSERT OR IGNORE INTO meta (key, value) VALUES ('integration:youtube', ?)",
            ("1" if used_before else "0",),
        )
        # The same goes for swapping downloads for library copies by itself.
        conn.execute(
            "INSERT OR IGNORE INTO meta (key, value) VALUES ('integration:swap', ?)",
            ("1" if used_before else "0",),
        )
        # Defensive migration for pre-existing dbs from before progress tracking.
        existing_cols = {row["name"] for row in conn.execute("PRAGMA table_info(jobs)")}
        for col in ("current", "total"):
            if col not in existing_cols:
                conn.execute(f"ALTER TABLE jobs ADD COLUMN {col} INTEGER")
        if "owner" not in existing_cols:
            conn.execute("ALTER TABLE jobs ADD COLUMN owner TEXT NOT NULL DEFAULT ''")
        if "title" not in existing_cols:
            conn.execute("ALTER TABLE jobs ADD COLUMN title TEXT")
        want_cols = {row["name"] for row in conn.execute("PRAGMA table_info(wants)")}
        for col in ("mb_artist_id", "mb_release_group_id", "album_title"):
            if col not in want_cols:
                conn.execute(f"ALTER TABLE wants ADD COLUMN {col} TEXT")
        native_cols = {row["name"] for row in conn.execute("PRAGMA table_info(native_playlists)")}
        if "settled" not in native_cols:
            conn.execute("ALTER TABLE native_playlists ADD COLUMN settled INTEGER NOT NULL DEFAULT 1")
        item_cols = {row["name"] for row in conn.execute("PRAGMA table_info(playlist_items)")}
        if "manual" not in item_cols:
            conn.execute("ALTER TABLE playlist_items ADD COLUMN manual INTEGER NOT NULL DEFAULT 0")


def legacy_tracks_present(conn: sqlite3.Connection) -> bool:
    """Whether this is the database of crate 0.2, which kept songs in a
    `tracks` table. Versions 0.3 to 0.4 moved them to the pool and dropped it."""
    row = conn.execute(
        "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'tracks'"
    ).fetchone()
    if row is None:
        return False
    return conn.execute("SELECT COUNT(*) AS n FROM tracks").fetchone()["n"] > 0


LOCAL_PREFIX = "local:"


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
    owner: str = ""

    @property
    def local(self) -> bool:
        """Made on the listen page, with no YouTube playlist behind it."""
        return self.yt_id.startswith(LOCAL_PREFIX)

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
            owner=row["owner"],
        )


def get_playlist_by_yt_id(
    conn: sqlite3.Connection, yt_id: str, owner: str = ""
) -> Optional[Playlist]:
    row = conn.execute(
        "SELECT * FROM playlists WHERE owner = ? AND yt_id = ?", (owner, yt_id)
    ).fetchone()
    return Playlist.from_row(row) if row else None


def unique_slug(conn: sqlite3.Connection, base: str, owner: str = "", suffix: str = "") -> str:
    """A slug nobody has. Slugs are shared by everyone, since they name the
    .m3u files. `daily-mix-*` belongs to the server owner's daily mixes."""
    if owner and base.startswith("daily-mix"):
        base = f"my-{base}"
    if not slug_exists(conn, base):
        return base
    if suffix:
        base = f"{base}-{suffix}"
    slug, n = base, 1
    while slug_exists(conn, slug):
        n += 1
        slug = f"{base}-{n}"
    return slug


def get_playlist_by_slug(conn: sqlite3.Connection, slug: str) -> Optional[Playlist]:
    row = conn.execute("SELECT * FROM playlists WHERE slug = ?", (slug,)).fetchone()
    return Playlist.from_row(row) if row else None


def list_playlists(conn: sqlite3.Connection, owner: Optional[str] = None) -> list[Playlist]:
    """Everyone's playlists, or one person's when `owner` is given."""
    rows = conn.execute(
        "SELECT * FROM playlists WHERE ? IS NULL OR owner = ? ORDER BY created_at DESC",
        (owner, owner),
    ).fetchall()
    return [Playlist.from_row(r) for r in rows]


def upsert_playlist(
    conn: sqlite3.Connection, *, yt_id: str, slug: str, title: str, url: str, owner: str = ""
) -> Playlist:
    if get_playlist_by_yt_id(conn, yt_id, owner):
        conn.execute(
            "UPDATE playlists SET title = ?, url = ? WHERE owner = ? AND yt_id = ?",
            (title, url, owner, yt_id),
        )
    else:
        conn.execute(
            "INSERT INTO playlists (yt_id, slug, title, url, synced, created_at, owner) "
            "VALUES (?, ?, ?, ?, 0, ?, ?)",
            (yt_id, slug, title, url, _now(), owner),
        )
    return get_playlist_by_yt_id(conn, yt_id, owner)  # type: ignore[return-value]


def create_local_playlist(
    conn: sqlite3.Connection, *, slug: str, title: str, owner: str = ""
) -> Playlist:
    """A playlist that exists only in crate (and the m3u Jellyfin reads)."""
    yt_id = f"{LOCAL_PREFIX}{uuid.uuid4().hex[:12]}"
    conn.execute(
        "INSERT INTO playlists (yt_id, slug, title, url, synced, created_at, owner) "
        "VALUES (?, ?, ?, '', 0, ?, ?)",
        (yt_id, slug, title, _now(), owner),
    )
    return get_playlist_by_yt_id(conn, yt_id, owner)  # type: ignore[return-value]


def get_native_playlist(conn: sqlite3.Connection, slug: str) -> Optional[dict]:
    """`settled` is False while an update is half done: the server's playlist
    may then lack songs crate meant to put there."""
    row = conn.execute(
        "SELECT server_id, last_ids, settled FROM native_playlists WHERE slug = ?", (slug,)
    ).fetchone()
    if row is None:
        return None
    return {
        "server_id": row["server_id"],
        "last_ids": json.loads(row["last_ids"]),
        "settled": bool(row["settled"]),
    }


def set_native_playlist(
    conn: sqlite3.Connection, slug: str, server_id: str, ids: list[str], *, settled: bool = True
) -> None:
    conn.execute(
        "INSERT INTO native_playlists (slug, server_id, last_ids, settled) VALUES (?, ?, ?, ?) "
        "ON CONFLICT(slug) DO UPDATE SET server_id = excluded.server_id, "
        "last_ids = excluded.last_ids, settled = excluded.settled",
        (slug, server_id, json.dumps(ids), int(settled)),
    )


def remove_manual_playlist_item(conn: sqlite3.Connection, slug: str, item: dict) -> bool:
    """Drop one hand-added entry (never a synced one). Positions are left as
    they are; the next replace_playlist_items renumbers."""
    cur = conn.execute(
        "DELETE FROM playlist_items WHERE slug = ? AND manual = 1 AND "
        "((? IS NOT NULL AND video_id = ?) OR (? IS NOT NULL AND external_id = ?))",
        (slug, item.get("video_id"), item.get("video_id"),
         item.get("external_id"), item.get("external_id")),
    )
    return cur.rowcount > 0


def delete_playlist_item(conn: sqlite3.Connection, item_id: int) -> None:
    """Positions are left as they are, like remove_manual_playlist_item."""
    conn.execute("DELETE FROM playlist_items WHERE id = ?", (item_id,))


def delete_native_playlist(conn: sqlite3.Connection, slug: str) -> None:
    conn.execute("DELETE FROM native_playlists WHERE slug = ?", (slug,))


def native_server_ids(conn: sqlite3.Connection) -> set[str]:
    return {r["server_id"] for r in conn.execute("SELECT server_id FROM native_playlists")}


def slug_exists(conn: sqlite3.Connection, slug: str) -> bool:
    return conn.execute("SELECT 1 FROM playlists WHERE slug = ?", (slug,)).fetchone() is not None


def set_synced(conn: sqlite3.Connection, slug: str, synced: bool) -> None:
    conn.execute("UPDATE playlists SET synced = ? WHERE slug = ?", (int(synced), slug))


def set_interval(conn: sqlite3.Connection, slug: str, hours: Optional[float]) -> None:
    """Per-playlist sync interval override. None clears it back to the
    global SYNC_INTERVAL_HOURS default (see due_for_sync)."""
    conn.execute("UPDATE playlists SET interval_hours = ? WHERE slug = ?", (hours, slug))


def delete_playlist(conn: sqlite3.Connection, slug: str) -> None:
    """Drop a playlist's DB rows (playlist + its jobs/runs/membership).
    Pool files themselves are untouched and stay available to any other
    playlist referencing them -- see core.remove_playlist for on-disk
    handling."""
    conn.execute("DELETE FROM jobs WHERE slug = ?", (slug,))
    conn.execute("DELETE FROM runs WHERE slug = ?", (slug,))
    conn.execute("DELETE FROM playlist_items WHERE slug = ?", (slug,))
    conn.execute("DELETE FROM playlists WHERE slug = ?", (slug,))


# --- pool -------------------------------------------------------------------


def get_pool_track(conn: sqlite3.Connection, video_id: str) -> Optional[dict]:
    row = conn.execute("SELECT * FROM pool_tracks WHERE video_id = ?", (video_id,)).fetchone()
    return dict(row) if row else None


def record_pool_track(
    conn: sqlite3.Connection,
    video_id: str,
    path: str,
    *,
    title: Optional[str] = None,
    artist: Optional[str] = None,
    duration_ms: Optional[int] = None,
) -> None:
    # Upsert, not INSERT OR REPLACE: REPLACE deletes the existing row first,
    # which trips the ON DELETE RESTRICT foreign key the moment any playlist
    # references this track. Updating in place keeps those references valid.
    conn.execute(
        "INSERT INTO pool_tracks (video_id, path, title, artist, duration_ms, added_at) "
        "VALUES (?, ?, ?, ?, ?, ?) "
        "ON CONFLICT(video_id) DO UPDATE SET "
        "  path = excluded.path, title = excluded.title, "
        "  artist = excluded.artist, duration_ms = excluded.duration_ms",
        (video_id, path, title, artist, duration_ms, _now()),
    )


def set_pool_artist(conn: sqlite3.Connection, video_id: str, artist: Optional[str]) -> None:
    conn.execute("UPDATE pool_tracks SET artist = ? WHERE video_id = ?", (artist, video_id))


def record_artist_fix(
    conn: sqlite3.Connection, video_id: str, old_tag: str, old_recorded: Optional[str], new: str
) -> None:
    # Fixing a song twice keeps the values from before the first fix.
    conn.execute(
        "INSERT INTO artist_fixes (video_id, old_tag, old_recorded, new_artist, fixed_at) "
        "VALUES (?, ?, ?, ?, ?) "
        "ON CONFLICT(video_id) DO UPDATE SET new_artist = excluded.new_artist",
        (video_id, old_tag, old_recorded, new, _now()),
    )


def list_artist_fixes(conn: sqlite3.Connection) -> list[dict]:
    return [dict(r) for r in conn.execute("SELECT * FROM artist_fixes ORDER BY fixed_at")]


def delete_artist_fix(conn: sqlite3.Connection, video_id: str) -> None:
    conn.execute("DELETE FROM artist_fixes WHERE video_id = ?", (video_id,))


def pool_tracks_missing_metadata(conn: sqlite3.Connection) -> list[dict]:
    """Pool rows that can never match anything, because matching needs both
    artist and duration. Rows written before those were read off the file
    land here."""
    rows = conn.execute(
        "SELECT * FROM pool_tracks WHERE artist IS NULL OR duration_ms IS NULL"
    ).fetchall()
    return [dict(r) for r in rows]


def list_pool_tracks(conn: sqlite3.Connection) -> list[dict]:
    rows = conn.execute("SELECT * FROM pool_tracks ORDER BY added_at").fetchall()
    return [dict(r) for r in rows]


def delete_pool_track(conn: sqlite3.Connection, video_id: str) -> None:
    """Drop a pool row. Raises sqlite3.IntegrityError if any playlist still
    references it -- that FK is the last line of defence against deleting a
    file a playlist still needs, and callers are expected to let it fire
    rather than pre-checking and racing."""
    conn.execute("DELETE FROM pool_fingerprints WHERE video_id = ?", (video_id,))
    conn.execute("DELETE FROM pool_tracks WHERE video_id = ?", (video_id,))


# --- external (user's own library) -------------------------------------------


def upsert_external_track(
    conn: sqlite3.Connection,
    *,
    server_item_id: str,
    server_path: str,
    title: Optional[str] = None,
    artist: Optional[str] = None,
    duration_ms: Optional[int] = None,
) -> int:
    conn.execute(
        "INSERT INTO external_tracks "
        "(server_item_id, server_path, title, artist, duration_ms, first_seen) "
        "VALUES (?, ?, ?, ?, ?, ?) "
        "ON CONFLICT(server_item_id) DO UPDATE SET "
        "server_path = excluded.server_path, title = excluded.title, "
        "artist = excluded.artist, duration_ms = excluded.duration_ms, missing_since = NULL",
        (server_item_id, server_path, title, artist, duration_ms, _now()),
    )
    row = conn.execute(
        "SELECT id FROM external_tracks WHERE server_item_id = ?", (server_item_id,)
    ).fetchone()
    return int(row["id"])


def set_video_link(conn: sqlite3.Connection, video_id: str, external_id: int) -> None:
    conn.execute(
        "INSERT INTO video_links (video_id, external_id, created_at) VALUES (?, ?, ?) "
        "ON CONFLICT(video_id) DO UPDATE SET external_id = excluded.external_id",
        (video_id, external_id, _now()),
    )


def song_title(conn: sqlite3.Connection, video_id: str) -> Optional[str]:
    """The title of a YouTube song, from wherever crate still has it."""
    row = conn.execute(
        "SELECT title FROM ("
        "  SELECT 1 AS rank, title FROM pool_tracks WHERE video_id = :v"
        "  UNION ALL SELECT 2, e.title FROM video_links l "
        "    JOIN external_tracks e ON e.id = l.external_id WHERE l.video_id = :v"
        "  UNION ALL SELECT 3, title FROM trash WHERE video_id = :v"
        ") WHERE title != '' ORDER BY rank LIMIT 1",
        {"v": video_id},
    ).fetchone()
    return row["title"] if row else None


def get_video_link(conn: sqlite3.Connection, video_id: str) -> Optional[int]:
    row = conn.execute(
        "SELECT external_id FROM video_links WHERE video_id = ?", (video_id,)
    ).fetchone()
    return int(row["external_id"]) if row else None


def external_tracks_in_playlist(conn: sqlite3.Connection, slug: str) -> list[dict]:
    """External tracks the playlist uses that no video is linked to yet."""
    rows = conn.execute(
        "SELECT DISTINCT e.* FROM playlist_items pi "
        "JOIN external_tracks e ON e.id = pi.external_id "
        "WHERE pi.slug = ? AND e.id NOT IN (SELECT external_id FROM video_links)",
        (slug,),
    ).fetchall()
    return [dict(r) for r in rows]


def delete_video_link(conn: sqlite3.Connection, video_id: str) -> None:
    conn.execute("DELETE FROM video_links WHERE video_id = ?", (video_id,))


def videos_linked_to(conn: sqlite3.Connection, external_id: int) -> set[str]:
    return {r["video_id"] for r in conn.execute("SELECT video_id FROM video_links WHERE external_id = ?", (external_id,))}


def get_external_track(conn: sqlite3.Connection, external_id: int) -> Optional[dict]:
    row = conn.execute("SELECT * FROM external_tracks WHERE id = ?", (external_id,)).fetchone()
    return dict(row) if row else None


# --- playlist membership ------------------------------------------------------


def replace_playlist_items(conn: sqlite3.Connection, slug: str, items: list[dict]) -> None:
    """Rewrite a playlist's membership wholesale, in one transaction.

    Positions are never UPDATEd in place: a partial reorder would collide
    with UNIQUE(slug, position) or leave gaps. Each item is
    {"source": "pool"|"external", "video_id": ...} or {"external_id": ...}.
    """
    now = _now()
    conn.execute("DELETE FROM playlist_items WHERE slug = ?", (slug,))
    for position, item in enumerate(items):
        conn.execute(
            "INSERT INTO playlist_items "
            "(slug, position, source, video_id, external_id, added_at, manual) "
            "VALUES (?, ?, ?, ?, ?, ?, ?)",
            (
                slug,
                position,
                item["source"],
                item.get("video_id"),
                item.get("external_id"),
                item.get("added_at") or now,
                int(bool(item.get("manual"))),
            ),
        )


def manual_playlist_items(conn: sqlite3.Connection, slug: str) -> list[dict]:
    """The hand-added entries of a playlist, in order, as replace_playlist_items
    takes them."""
    rows = conn.execute(
        "SELECT source, video_id, external_id, added_at FROM playlist_items "
        "WHERE slug = ? AND manual = 1 ORDER BY position",
        (slug,),
    ).fetchall()
    return [{**dict(r), "manual": True} for r in rows]


def append_playlist_item(conn: sqlite3.Connection, slug: str, item: dict) -> bool:
    """Add one song to the end of a playlist, by hand. False if the playlist
    already has it (nobody wants the same song twice from a stray double tap)."""
    already = conn.execute(
        "SELECT 1 FROM playlist_items WHERE slug = ? AND "
        "((? IS NOT NULL AND video_id = ?) OR (? IS NOT NULL AND external_id = ?))",
        (slug, item.get("video_id"), item.get("video_id"),
         item.get("external_id"), item.get("external_id")),
    ).fetchone()
    if already:
        return False
    position = conn.execute(
        "SELECT COALESCE(MAX(position) + 1, 0) AS n FROM playlist_items WHERE slug = ?", (slug,)
    ).fetchone()["n"]
    conn.execute(
        "INSERT INTO playlist_items "
        "(slug, position, source, video_id, external_id, added_at, manual) "
        "VALUES (?, ?, ?, ?, ?, ?, 1)",
        (slug, position, item["source"], item.get("video_id"), item.get("external_id"), _now()),
    )
    return True


def playlist_items_for(conn: sqlite3.Connection, slug: str) -> list[dict]:
    """A playlist's entries in order, each resolved to the thing it points
    at. `path` is crate-local for pool rows and a media-server path for
    external rows -- callers must not assume the latter is stattable."""
    rows = conn.execute(
        """
        SELECT pi.id, pi.slug, pi.position, pi.source, pi.video_id, pi.external_id, pi.manual, pi.added_at,
               COALESCE(p.path, e.server_path) AS path,
               COALESCE(p.title, e.title)      AS title,
               COALESCE(p.artist, e.artist)    AS artist,
               e.server_item_id                AS server_item_id
          FROM playlist_items pi
          LEFT JOIN pool_tracks     p ON p.video_id = pi.video_id
          LEFT JOIN external_tracks e ON e.id       = pi.external_id
         WHERE pi.slug = ?
         ORDER BY pi.position
        """,
        (slug,),
    ).fetchall()
    return [dict(r) for r in rows]


def video_ids_in_playlist(conn: sqlite3.Connection, slug: str) -> set[str]:
    rows = conn.execute(
        "SELECT video_id FROM playlist_items WHERE slug = ? AND video_id IS NOT NULL", (slug,)
    ).fetchall()
    return {r["video_id"] for r in rows}


def playlists_referencing_video(conn: sqlite3.Connection, video_id: str) -> list[str]:
    rows = conn.execute(
        "SELECT DISTINCT slug FROM playlist_items WHERE video_id = ?", (video_id,)
    ).fetchall()
    return [r["slug"] for r in rows]


def repoint_video_to_external(conn: sqlite3.Connection, video_id: str, external_id: int) -> int:
    """Point every playlist entry currently using this pool track at an
    external file instead, preserving each entry's position. Returns how
    many entries moved."""
    cur = conn.execute(
        "UPDATE playlist_items SET source = 'external', external_id = ?, video_id = NULL "
        "WHERE video_id = ?",
        (external_id, video_id),
    )
    return cur.rowcount


def playlist_item_ids_for_video(conn: sqlite3.Connection, video_id: str) -> list[int]:
    rows = conn.execute("SELECT id FROM playlist_items WHERE video_id = ?", (video_id,)).fetchall()
    return [r["id"] for r in rows]


def repoint_items_to_video(conn: sqlite3.Connection, item_ids: list[int], video_id: str) -> None:
    """Inverse of repoint_video_to_external, for rolling back a reconcile
    step whose end-to-end verification failed."""
    conn.executemany(
        "UPDATE playlist_items SET source = 'pool', video_id = ?, external_id = NULL WHERE id = ?",
        [(video_id, i) for i in item_ids],
    )


def touch_last_checked(conn: sqlite3.Connection, slug: str) -> None:
    conn.execute("UPDATE playlists SET last_checked = ? WHERE slug = ?", (_now(), slug))


def due_for_sync(conn: sqlite3.Connection, default_interval_hours: float) -> list[Playlist]:
    due: list[Playlist] = []
    for p in list_playlists(conn):
        if not p.synced or p.local:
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


def create_job(
    conn: sqlite3.Connection, *, url: Optional[str] = None, slug: Optional[str] = None, owner: str = "",
    title: Optional[str] = None,
) -> str:
    job_id = uuid.uuid4().hex
    now = _now()
    conn.execute(
        "INSERT INTO jobs (id, slug, url, status, message, created_at, updated_at, owner, title) "
        "VALUES (?, ?, ?, 'pending', '', ?, ?, ?, ?)",
        (job_id, slug, url, now, now, owner, title),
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


def fail_interrupted_jobs(conn: sqlite3.Connection) -> int:
    """Close jobs a restart cut off. Left running they never finish, and a new
    add of the same song would just join the dead one."""
    cur = conn.execute(
        "UPDATE jobs SET status = 'error', message = 'Interrupted by a restart. Try again.', "
        "updated_at = ? WHERE status IN ('pending', 'running')",
        (_now(),),
    )
    return cur.rowcount


def get_job(conn: sqlite3.Connection, job_id: str) -> Optional[dict]:
    row = conn.execute("SELECT * FROM jobs WHERE id = ?", (job_id,)).fetchone()
    return dict(row) if row else None


def latest_active_job(conn: sqlite3.Connection, slug: str) -> Optional[dict]:
    """The in-flight job (if any) for a playlist -- used so a page reload
    mid-download can immediately resume showing live progress instead of
    the deck just disappearing. Songs being added one by one are listed by
    recent_add_jobs() instead."""
    row = conn.execute(
        "SELECT * FROM jobs WHERE slug = ? AND status IN ('pending', 'running') "
        "AND (url IS NULL OR url NOT LIKE ?) ORDER BY created_at DESC LIMIT 1",
        (slug, f"{ADD_JOB_PREFIX}%"),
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


# --- fingerprints ---------------------------------------------------------


def upsert_library_fingerprint(
    conn: sqlite3.Connection,
    *,
    item_id: str,
    server_path: str,
    title: Optional[str],
    artist: Optional[str],
    duration_ms: Optional[int],
    container: Optional[str],
    fingerprint: Optional[bytes],
    error: Optional[str],
) -> None:
    conn.execute(
        "INSERT INTO library_fingerprints "
        "(item_id, server_path, title, artist, duration_ms, container, fingerprint, error, indexed_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
        "ON CONFLICT(item_id) DO UPDATE SET "
        "  server_path = excluded.server_path, title = excluded.title, "
        "  artist = excluded.artist, duration_ms = excluded.duration_ms, "
        "  container = excluded.container, fingerprint = excluded.fingerprint, "
        "  error = excluded.error, indexed_at = excluded.indexed_at",
        (item_id, server_path, title, artist, duration_ms, container, fingerprint, error, _now()),
    )


def indexed_library_item_ids(conn: sqlite3.Connection) -> set[str]:
    """Items that have a fingerprint. Failed items are left out so the next
    index pass retries them."""
    rows = conn.execute(
        "SELECT item_id FROM library_fingerprints WHERE fingerprint IS NOT NULL"
    ).fetchall()
    return {r["item_id"] for r in rows}


def delete_library_fingerprints_except(conn: sqlite3.Connection, keep: set[str]) -> int:
    """Drop index rows for items the server no longer lists."""
    existing = {r["item_id"] for r in conn.execute("SELECT item_id FROM library_fingerprints")}
    gone = existing - keep
    conn.executemany("DELETE FROM library_fingerprints WHERE item_id = ?", [(i,) for i in gone])
    return len(gone)


def library_fingerprints_near(
    conn: sqlite3.Connection, duration_ms: Optional[int], window_ms: int
) -> list[sqlite3.Row]:
    """Fingerprinted library items within window_ms of duration_ms, or all
    of them when the duration is unknown."""
    if duration_ms is None:
        return conn.execute(
            "SELECT * FROM library_fingerprints WHERE fingerprint IS NOT NULL"
        ).fetchall()
    return conn.execute(
        "SELECT * FROM library_fingerprints WHERE fingerprint IS NOT NULL "
        "AND duration_ms BETWEEN ? AND ?",
        (duration_ms - window_ms, duration_ms + window_ms),
    ).fetchall()


def get_library_fingerprint(conn: sqlite3.Connection, item_id: str) -> Optional[bytes]:
    row = conn.execute(
        "SELECT fingerprint FROM library_fingerprints WHERE item_id = ?", (item_id,)
    ).fetchone()
    return row["fingerprint"] if row else None


def library_fingerprint_counts(conn: sqlite3.Connection) -> dict:
    row = conn.execute(
        "SELECT COUNT(fingerprint) AS fingerprinted, "
        "SUM(fingerprint IS NULL) AS unreadable FROM library_fingerprints"
    ).fetchone()
    return {"fingerprinted": row["fingerprinted"] or 0, "unreadable": row["unreadable"] or 0}


def get_pool_fingerprint(conn: sqlite3.Connection, video_id: str) -> Optional[bytes]:
    row = conn.execute(
        "SELECT fingerprint FROM pool_fingerprints WHERE video_id = ?", (video_id,)
    ).fetchone()
    return row["fingerprint"] if row else None


def set_pool_fingerprint(conn: sqlite3.Connection, video_id: str, fingerprint: bytes) -> None:
    conn.execute(
        "INSERT INTO pool_fingerprints (video_id, fingerprint) VALUES (?, ?) "
        "ON CONFLICT(video_id) DO UPDATE SET fingerprint = excluded.fingerprint",
        (video_id, fingerprint),
    )


# --- meta -------------------------------------------------------------------


def get_meta(conn: sqlite3.Connection, key: str) -> Optional[str]:
    row = conn.execute("SELECT value FROM meta WHERE key = ?", (key,)).fetchone()
    return row["value"] if row else None


def set_meta(conn: sqlite3.Connection, key: str, value: str) -> None:
    conn.execute(
        "INSERT INTO meta (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        (key, value),
    )


# --- add-to-playlist jobs (the listen page) -------------------------------------

ADD_JOB_PREFIX = "add:"


def active_add_job(conn: sqlite3.Connection, slug: str, video_id: str) -> Optional[dict]:
    row = conn.execute(
        "SELECT * FROM jobs WHERE slug = ? AND url = ? AND status IN ('pending', 'running') "
        "ORDER BY created_at DESC LIMIT 1",
        (slug, f"{ADD_JOB_PREFIX}{video_id}"),
    ).fetchone()
    return dict(row) if row else None


def recent_add_jobs(
    conn: sqlite3.Connection, limit: int = 30, owner: Optional[str] = None
) -> list[dict]:
    # Finished ones drop off after a day, or an old one reads as happening now.
    cutoff = (datetime.now(timezone.utc) - timedelta(hours=24)).isoformat()
    rows = conn.execute(
        "SELECT * FROM jobs WHERE url LIKE ? AND (? IS NULL OR owner = ?) "
        "AND (status IN ('pending', 'running') OR updated_at >= ?) "
        "ORDER BY created_at DESC LIMIT ?",
        (f"{ADD_JOB_PREFIX}%", owner, owner, cutoff, limit),
    ).fetchall()
    return [dict(r) for r in rows]


# --- FLAC upgrade picks -----------------------------------------------------


def replace_play_counts(conn: sqlite3.Connection, rows: list[dict]) -> None:
    conn.execute("DELETE FROM play_counts")
    conn.executemany(
        "INSERT INTO play_counts (video_id, plays_all, plays_90d, last_played) "
        "VALUES (:video_id, :plays_all, :plays_90d, :last_played)",
        rows,
    )


def get_want(conn: sqlite3.Connection, video_id: str) -> Optional[dict]:
    row = conn.execute("SELECT * FROM wants WHERE video_id = ?", (video_id,)).fetchone()
    return dict(row) if row else None


def insert_want(conn: sqlite3.Connection, video_id: str, plays: int) -> None:
    conn.execute(
        "INSERT INTO wants (video_id, plays_at_last_prompt, status, updated_at) "
        "VALUES (?, ?, 'candidate', ?)",
        (video_id, plays, _now()),
    )


def update_want(conn: sqlite3.Connection, video_id: str, **fields) -> None:
    allowed = {
        "plays_at_last_prompt", "status", "snooze_until_plays", "requested_at",
        "lidarr_artist_id", "lidarr_album_id", "mbid_recording", "note",
        "mb_artist_id", "mb_release_group_id", "album_title",
    }
    bad = set(fields) - allowed
    if bad:
        raise ValueError(f"unknown wants columns: {sorted(bad)}")
    fields["updated_at"] = _now()
    cols = ", ".join(f"{k} = ?" for k in fields)
    conn.execute(f"UPDATE wants SET {cols} WHERE video_id = ?", (*fields.values(), video_id))


def wants_with_plays(conn: sqlite3.Connection) -> list[dict]:
    """Every want that still has a pool file and no library link, with its
    play counts. A reclaimed song (video_links) is already covered by a
    library file, so it can't be an upgrade candidate any more."""
    rows = conn.execute(
        "SELECT w.*, p.path, p.title, p.artist, p.duration_ms, "
        "       c.plays_all, c.plays_90d, c.last_played "
        "FROM wants w "
        "JOIN pool_tracks p ON p.video_id = w.video_id "
        "JOIN play_counts c ON c.video_id = w.video_id "
        "WHERE w.video_id NOT IN (SELECT video_id FROM video_links)"
    ).fetchall()
    return [dict(r) for r in rows]


def wants_in_status(conn: sqlite3.Connection, *statuses: str) -> list[dict]:
    marks = ", ".join("?" for _ in statuses)
    rows = conn.execute(f"SELECT * FROM wants WHERE status IN ({marks})", statuses).fetchall()
    return [dict(r) for r in rows]
