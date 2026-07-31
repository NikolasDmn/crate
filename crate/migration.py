"""Migrate a pre-v3 install (per-playlist folders + `tracks` table) onto the
flat pool.

Runs automatically at startup, unattended, so it is written to be safe
without a human watching:

* **Copy, never move.** Files are copied into the pool and verified by size
  and sha256 before anything original is removed. Until the final step both
  trees exist in full, which is what makes a half-finished run recoverable
  by simply running again.
* **Idempotent.** Completion is recorded in `meta`; a finished migration is
  a no-op on every later boot. A crash-looping container therefore cannot
  repeat or compound it.
* **Ordered so that a crash is survivable.** Ledger first, then copies, then
  the DB swap, and only then the old files.

What it deliberately does NOT do: merge two different YouTube uploads of the
same song. Only exact `video_id` collisions are collapsed. Deciding that two
distinct recordings are "the same" is a judgement call, and judgement calls
do not belong in an unattended migration -- that's reconcile's job, with a
human present.
"""

from __future__ import annotations

import hashlib
import json
import logging
import re
import shutil
from datetime import datetime, timezone
from pathlib import Path
from typing import Optional

from . import db, tagging
from .config import settings

log = logging.getLogger(__name__)

MIGRATION_KEY = "pool_migration"
MIGRATION_VERSION = "v3-pool-1"

_TRACK_NUM_RE = re.compile(r"^(\d+)\s*-\s*")
_ILLEGAL = re.compile(r'[<>:"/\\|?*\x00-\x1f]')


def _now() -> str:
    return datetime.now(timezone.utc).isoformat()


def _copy(src: Path, dest: Path) -> None:
    """Copy file contents, treating metadata as optional.

    Deliberately not shutil.copy2. copy2 copies the bytes and then calls
    chmod/utime on the destination, which raises EPERM wherever the process
    can create a file but not own it -- NFS, and TrueNAS/ZFS datasets whose
    ACLs or owning UID differ from the container's. The bytes are the whole
    point here; mode and mtime are cosmetic and nothing reads them, so
    losing them must never abort a migration.
    """
    shutil.copyfile(src, dest)
    try:
        shutil.copystat(src, dest)
    except OSError as exc:  # EPERM, EACCES, unsupported xattrs
        log.debug("could not copy metadata to %s (harmless): %s", dest, exc)


def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def pool_filename(title: str, video_id: str, suffix: str = ".mp3") -> str:
    """Pool files are "<title> [<video_id>]<ext>".

    The id is what makes a flat namespace safe. Every legacy playlist folder
    has a "001 - " and titles repeat across playlists, so flattening on
    title alone would silently overwrite files during the copy.
    """
    clean = _ILLEGAL.sub("_", title).strip() or video_id
    return f"{clean[:120]} [{video_id}]{suffix}"


def _legacy_rows(conn) -> list[dict]:
    rows = conn.execute(
        "SELECT slug, video_id, path, added_at, "
        "       COALESCE(kind, 'local') AS kind, seq "
        "  FROM tracks ORDER BY slug, COALESCE(seq, 2147483647), added_at"
    ).fetchall()
    return [dict(r) for r in rows]


def _seq_of(row: dict) -> int:
    if row.get("seq") is not None:
        return int(row["seq"])
    m = _TRACK_NUM_RE.match(Path(row["path"]).name)
    return int(m.group(1)) if m else 2147483647


_POOL_ID_RE = re.compile(r"\[([^\[\]]+)\]$")


def _existing_pool_files() -> dict[str, Path]:
    """Map video_id -> pool file, for files already sitting in the pool.

    Lets a re-run adopt work a previous attempt already did. Without this, a
    migration that runs after its legacy source folders are gone (the state
    left by a rollback, or by a half-finished earlier attempt) would find no
    sources, write no pool rows, and silently produce EMPTY playlists while
    the audio sat untouched in the pool the whole time.
    """
    found: dict[str, Path] = {}
    if not settings.pool_dir.is_dir():
        return found
    for path in settings.pool_dir.iterdir():
        if not path.is_file():
            continue
        m = _POOL_ID_RE.search(path.stem)
        if m:
            found[m.group(1)] = path
    return found


def _choose_winner(rows: list[dict]) -> dict:
    """When one video_id exists as several files, pick deterministically.

    Bigger file first (a proxy for bitrate without decoding), then earliest
    added, then path, so the outcome doesn't depend on row order or
    filesystem enumeration.
    """
    def key(r: dict):
        p = Path(r["path"])
        size = p.stat().st_size if p.exists() else -1
        return (-size, r.get("added_at") or "", str(p))

    return sorted(rows, key=key)[0]


def is_complete(conn) -> bool:
    return db.get_meta(conn, MIGRATION_KEY) == MIGRATION_VERSION


def needed() -> bool:
    """Whether a legacy install is present and not yet migrated."""
    with db.get_conn() as conn:
        if is_complete(conn):
            return False
        return db.legacy_tracks_present(conn)


def plan() -> dict:
    """Describe what a migration would do, without touching anything."""
    with db.get_conn() as conn:
        if not db.legacy_tracks_present(conn):
            return {
                "legacy_rows": 0,
                "distinct_videos": 0,
                "pool_files": 0,
                "collapsed_videos": {},
                "external_rows_dropped": 0,
                "playlists": [],
                "already_migrated": is_complete(conn),
            }
        rows = _legacy_rows(conn)

    local = [r for r in rows if r["kind"] == "local"]
    by_video: dict[str, list[dict]] = {}
    for r in local:
        by_video.setdefault(r["video_id"], []).append(r)

    collapsed = {vid: rs for vid, rs in by_video.items() if len({r["path"] for r in rs}) > 1}
    external = [r for r in rows if r["kind"] != "local"]

    return {
        "legacy_rows": len(rows),
        "distinct_videos": len(by_video),
        "pool_files": len(by_video),
        "collapsed_videos": {vid: [r["path"] for r in rs] for vid, rs in collapsed.items()},
        "external_rows_dropped": len(external),
        "playlists": sorted({r["slug"] for r in rows}),
    }


def _ledger_dir() -> Path:
    return settings.state_dir / f"migration-{datetime.now(timezone.utc):%Y%m%dT%H%M%SZ}"


def run(*, dry_run: bool = False) -> dict:
    """Perform the migration. Returns a summary dict.

    Safe to call repeatedly: returns immediately if already complete, and a
    partially-completed previous attempt is simply redone (originals are
    still in place, and copies are content-verified).
    """
    with db.get_conn() as conn:
        if is_complete(conn):
            return {"status": "already-complete"}
        if not db.legacy_tracks_present(conn):
            # Fresh install: nothing to migrate, but stamp it so we never
            # look again.
            if not dry_run:
                db.set_meta(conn, MIGRATION_KEY, MIGRATION_VERSION)
            return {"status": "nothing-to-migrate"}
        rows = _legacy_rows(conn)

    summary = plan()
    if dry_run:
        summary["status"] = "dry-run"
        return summary

    ledger_dir = _ledger_dir()
    ledger_dir.mkdir(parents=True, exist_ok=True)
    _copy(settings.db_path, ledger_dir / "state.db.bak")

    settings.pool_dir.mkdir(parents=True, exist_ok=True)

    local = [r for r in rows if r["kind"] == "local"]
    by_video: dict[str, list[dict]] = {}
    for r in local:
        by_video.setdefault(r["video_id"], []).append(r)

    # --- copy every distinct video into the pool, content-verified ---
    already_pooled = _existing_pool_files()
    moves: list[dict] = []
    pool_paths: dict[str, Path] = {}
    for video_id, candidates in by_video.items():
        winner = _choose_winner(candidates)
        src = Path(winner["path"])
        if not src.exists():
            adopted = already_pooled.get(video_id)
            if adopted is not None:
                # A previous attempt already copied this one. Adopt it
                # rather than dropping the track from its playlists.
                log.info("migration: adopting already-pooled %s (%s)", video_id, adopted.name)
                pool_paths[video_id] = adopted
                moves.append(
                    {"video_id": video_id, "dest": str(adopted), "sources": [], "adopted": True}
                )
                continue
            log.warning("migration: source file missing, skipping %s (%s)", video_id, src)
            continue
        title = _TRACK_NUM_RE.sub("", src.stem)
        dest = settings.pool_dir / pool_filename(title, video_id, src.suffix)

        if not (dest.exists() and dest.stat().st_size == src.stat().st_size
                and _sha256(dest) == _sha256(src)):
            _copy(src, dest)
            if dest.stat().st_size != src.stat().st_size or _sha256(dest) != _sha256(src):
                raise RuntimeError(f"migration: copy verification failed for {src} -> {dest}")

        pool_paths[video_id] = dest
        moves.append(
            {
                "video_id": video_id,
                "dest": str(dest),
                "sources": [r["path"] for r in candidates],
            }
        )

    (ledger_dir / "moves.json").write_text(json.dumps(moves, indent=2), encoding="utf-8")

    # --- rebuild the DB against the pool ---
    with db.get_conn() as conn:
        for video_id, dest in pool_paths.items():
            first = by_video[video_id][0]
            # Read title/artist/duration back off the file. Matching needs
            # artist and duration, and a filename carries neither -- a row
            # missing them can never match anything, which silently makes
            # every migrated track invisible to reconcile.
            # Stamp ownership, exactly as a fresh download would. Without
            # this a migrated file has no CRATE_MANAGED marker, so reconcile
            # can never prove it is crate's and refuses to touch it -- which
            # is the whole pre-0.3 library.
            try:
                tagging.mark_pool_track(dest, video_id)
            except Exception:  # noqa: BLE001 -- tagging must not abort a migration
                log.warning("migration: could not mark %s as crate-managed", dest.name)
            title, artist, duration_ms = tagging.read_file_metadata(dest)
            db.record_pool_track(
                conn,
                video_id,
                str(dest),
                title=title or _TRACK_NUM_RE.sub("", Path(first["path"]).stem),
                artist=artist,
                duration_ms=duration_ms,
            )

        for slug in sorted({r["slug"] for r in rows}):
            slug_rows = [r for r in rows if r["slug"] == slug and r["kind"] == "local"]
            slug_rows.sort(key=_seq_of)
            seen: set[str] = set()
            items = []
            for r in slug_rows:
                vid = r["video_id"]
                if vid in seen or vid not in pool_paths:
                    continue
                seen.add(vid)
                items.append({"source": "pool", "video_id": vid, "added_at": r["added_at"]})
            db.replace_playlist_items(conn, slug, items)

        # Merge the per-playlist archives into the single global one, so the
        # pool never re-downloads anything that was already fetched.
        archive_ids = set()
        legacy_archives = settings.state_dir / "archives"
        if legacy_archives.is_dir():
            for f in legacy_archives.glob("*.txt"):
                for line in f.read_text().splitlines():
                    parts = line.strip().split()
                    if parts:
                        archive_ids.add(parts[-1])
        archive_ids |= set(pool_paths)
        settings.archive_path.write_text(
            "".join(f"youtube {vid}\n" for vid in sorted(archive_ids)), encoding="utf-8"
        )

        conn.execute("ALTER TABLE tracks RENAME TO tracks_pre_v3")
        db.set_meta(conn, MIGRATION_KEY, MIGRATION_VERSION)

    # --- rewrite the playlists before deleting anything they point at ---
    # The on-disk .m3u files still reference the old per-playlist folders.
    # Regenerating them here, ahead of the rmtree below, means there is
    # never a moment where a playlist points at a path that no longer
    # exists.
    from . import m3u  # local import: m3u imports db, keep module import order simple

    for slug in summary["playlists"]:
        try:
            m3u.regenerate(slug)
        except Exception:  # noqa: BLE001 -- a bad playlist must not abort the migration
            log.exception("migration: failed to regenerate m3u for %s", slug)

    # --- originals last, once everything else is committed ---
    for slug in summary["playlists"]:
        legacy_dir = settings.music_root / slug
        if legacy_dir.is_dir():
            shutil.rmtree(legacy_dir, ignore_errors=True)
    legacy_archives = settings.state_dir / "archives"
    if legacy_archives.is_dir():
        shutil.rmtree(legacy_archives, ignore_errors=True)

    summary["status"] = "migrated"
    summary["ledger"] = str(ledger_dir)
    summary["pool_files_written"] = len(pool_paths)
    log.info(
        "migration complete: %d legacy row(s) -> %d pool file(s); ledger at %s",
        summary["legacy_rows"],
        len(pool_paths),
        ledger_dir,
    )
    return summary


def rollback(ledger: Optional[str] = None) -> dict:
    """Restore the pre-migration database from a ledger directory.

    Only the DB is restored -- the copied pool files are left in place
    (harmless, and deleting files during a recovery is exactly the wrong
    instinct). Legacy audio folders were removed at the end of a successful
    migration, so a rollback after that point is only useful alongside a
    filesystem-level restore.
    """
    if ledger:
        ledger_dir = Path(ledger)
    else:
        candidates = sorted(settings.state_dir.glob("migration-*"))
        if not candidates:
            raise ValueError("no migration ledger found")
        ledger_dir = candidates[-1]

    backup = ledger_dir / "state.db.bak"
    if not backup.exists():
        raise ValueError(f"ledger has no state.db.bak: {ledger_dir}")

    _copy(settings.db_path, settings.db_path.with_suffix(".db.pre-rollback"))
    _copy(backup, settings.db_path)
    return {"status": "rolled-back", "ledger": str(ledger_dir)}
