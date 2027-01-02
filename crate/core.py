from __future__ import annotations

import json
import logging
import re
import sqlite3
import threading
import time
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Optional

from . import audiofile, db, m3u, matching, media, replaygain, tagging, trash
from .config import settings
from .downloader import (
    BatchResult,
    PlaylistEntry,
    ProgressCallback,
    _read_archive_ids,
    add_to_archive,
    download_new_tracks,
    download_videos,
    list_playlist_entries,
    pool_lock,
    probe_playlist,
    remove_from_archive,
    slugify,
    unhide_file,
)
from .tagging import (
    is_crate_managed,
    mark_pool_track,
    read_file_metadata,
    split_title,
    write_playlist_cover,
)

# The "[video_id]" suffix pool filenames carry, used to cross-check a file
# against its DB row before claiming ownership of it.
# A playlist file crate wrote this recently may not be re-read by the server yet.
_ADOPT_SETTLE_SECONDS = 60
_POOL_ID_RE = re.compile(r"\[([^\[\]]+)\]$")

log = logging.getLogger(__name__)

def _require_current() -> None:
    """Crate 0.2 kept its songs in another way, which 0.3 and 0.4 knew how to
    move. Syncing on top of it would empty playlists and download everything again."""
    with db.get_conn() as conn:
        if db.legacy_tracks_present(conn):
            raise RuntimeError(
                "this music folder is from crate 0.2. Run version 0.4.0 once to bring it up to date, then this one."
            )


# Guards against two overlapping pulls for the same playlist (e.g. a manual
# "check now" landing while the scheduler is mid-sync on it) racing on the
# same yt-dlp download-archive file / playlist directory. The second caller
# just waits its turn rather than erroring -- it'll naturally no-op via the
# archive once it runs.
_slug_locks: dict[str, threading.Lock] = defaultdict(threading.Lock)
_slug_locks_guard = threading.Lock()


def _lock_for(slug: str) -> threading.Lock:
    with _slug_locks_guard:
        return _slug_locks[slug]


@dataclass
class RunResult:
    slug: str
    title: str
    added: int
    skipped: int = 0
    failed: int = 0
    error: str | None = None


def _record_pool_tracks(tracks: list) -> None:
    with db.get_conn() as conn:
        for track in tracks:
            if not track.video_id:
                continue
            db.record_pool_track(
                conn,
                track.video_id,
                str(track.path),
                title=track.title,
                artist=track.artist,
                duration_ms=track.duration_ms,
            )


def finish_downloads(batch: BatchResult) -> None:
    """Tag, claim and record freshly downloaded files. The download archive
    already lists them, so one that isn't recorded here is never fetched
    again: a file that can't be tagged is recorded anyway."""
    for track in batch.tracks:
        try:
            tagging.apply_basic_tags(track)
            tagging.enrich_with_musicbrainz(track)
            tagging.mark_pool_track(track.path, track.video_id)
        except Exception:  # noqa: BLE001
            log.exception("could not tag %s", track.path)
    try:
        replaygain.apply_replaygain([t.path for t in batch.tracks])
    finally:
        _record_pool_tracks(batch.tracks)


def adopt_unrecorded_downloads() -> int:
    """Record pool files that finished downloading just before a restart and
    have no row. Only files the download archive lists: yt-dlp writes that
    line once the file is complete. Run at startup, before anything syncs."""
    with pool_lock():
        archived = _read_archive_ids(settings.archive_path)
        with db.get_conn() as conn:
            known = {r["video_id"] for r in db.list_pool_tracks(conn)}
        adopted = 0
        for path in (p for p in settings.pool_dir.glob("*") if p.suffix.lower() in audiofile.SUFFIXES):
            match = _POOL_ID_RE.search(path.stem)
            if not match or match.group(1) in known or match.group(1) not in archived:
                continue
            video_id = match.group(1)
            try:
                mark_pool_track(path, video_id)
            except Exception:  # noqa: BLE001
                log.warning("could not mark %s as crate-managed", path.name)
            title, artist, duration_ms = read_file_metadata(path)
            with db.get_conn() as conn:
                db.record_pool_track(
                    conn, video_id, str(path), title=title or path.stem[: match.start()].strip(),
                    artist=artist, duration_ms=duration_ms,
                )
            adopted += 1
    if adopted:
        log.info("recorded %d downloaded file(s) left over from a restart", adopted)
    return adopted


def find_external_match(
    title: str, artist: str | None, duration_ms: int | None
) -> media.Candidate | None:
    """The user's own copy of this track, if they have one.

    Raises media.LookupFailed if the server couldn't be asked -- callers
    must not read that as "no match". Returns None only when the search
    genuinely came back with nothing usable.
    """
    candidates = media.search_external(title)
    for cand in candidates:
        result = matching.compare(
            title_a=title,
            artist_a=artist,
            duration_a=duration_ms,
            title_b=cand.title,
            artist_b=cand.artist,
            duration_b=cand.duration_ms,
            tolerance_ms=settings.match_duration_tolerance_ms,
        )
        if result.matched:
            log.info(
                "match: %r/%r -> %s (%s)", title, artist, cand.server_path, result.reason
            )
            return cand
    return None


def _resolve_link(video_id: str) -> int | None:
    """external_tracks.id this video was reclaimed into, or None.

    If the server answers that the item is gone, the link and the archive
    line are dropped so the track downloads again. If the server can't be
    asked, keep the link: unknown is not absent.
    """
    with db.get_conn() as conn:
        external_id = db.get_video_link(conn, video_id)
        ext = db.get_external_track(conn, external_id) if external_id is not None else None
    if external_id is None:
        return None
    if ext is None:
        item_gone = True
    else:
        try:
            item_gone = media.get_track(ext["server_item_id"]) is None
        except media.LookupFailed as exc:
            log.warning("could not confirm linked item for %s: %s", video_id, exc)
            item_gone = False
    if not item_gone:
        return external_id
    log.warning("linked library item for %s is gone; it will be downloaded again", video_id)
    with pool_lock():
        with db.get_conn() as conn:
            db.delete_video_link(conn, video_id)
        remove_from_archive(video_id)
    return None


LINK_BACKFILL_TOLERANCE_MS = 2000


def backfill_video_links(slug: str, entries: list) -> int:
    """Link ids reconcile reclaimed before links existed.

    Those ids sit in the download archive with no pool row, and the playlist
    already holds their library file as an external item -- but nothing
    recorded which is which. Link an id only when exactly one of the
    playlist's unlinked external tracks matches its duration, so an
    ambiguous case is left alone. Idempotent: linked ids are skipped.
    """
    archived = _read_archive_ids(settings.archive_path)
    linked = 0
    for entry in entries:
        vid = entry.video_id
        if not vid or vid not in archived or not entry.duration_ms:
            continue
        with db.get_conn() as conn:
            if db.get_pool_track(conn, vid) is not None or db.get_video_link(conn, vid) is not None:
                continue
            cands = [
                e
                for e in db.external_tracks_in_playlist(conn, slug)
                if e["duration_ms"] is not None
                and abs(e["duration_ms"] - entry.duration_ms) <= LINK_BACKFILL_TOLERANCE_MS
            ]
            if len(cands) != 1:
                continue
            db.set_video_link(conn, vid, cands[0]["id"])
        linked += 1
    if linked:
        log.info("linked %d previously reclaimed track(s) in %s to their library files", linked, slug)
    return linked


def _resolve_from_library(entries: list) -> dict[str, int]:
    """For entries not already pooled, look for the user's own copy.

    Returns {video_id: external_tracks.id}. Purely additive: the only thing
    a match does is avoid a download and point the playlist at a file crate
    does not own. A false positive costs one wrong track in a playlist,
    which is recoverable; nothing is deleted here, ever.
    """
    resolved: dict[str, int] = {}
    failures = 0
    matching_on = settings.dedupe_enabled and bool(settings.external_library_id_list)
    for entry in entries:
        if not entry.video_id:
            continue
        with db.get_conn() as conn:
            if db.get_pool_track(conn, entry.video_id) is not None:
                continue
        # A link written by reconcile wins over any matching: it is exact.
        linked = _resolve_link(entry.video_id)
        if linked is not None:
            resolved[entry.video_id] = linked
            continue
        if not matching_on:
            continue
        parsed_artist, title = split_title(entry.title)
        # "Artist - Title" wins; bare titles fall back to the channel.
        artist = parsed_artist or entry.artist
        try:
            cand = find_external_match(title, artist, entry.duration_ms)
        except media.LookupFailed as exc:
            # Unknown, not absent. Fall through to downloading, which is the
            # safe direction: worst case is a file we didn't strictly need.
            failures += 1
            log.warning("library lookup failed for %r: %s", entry.title, exc)
            continue
        if cand is None:
            continue
        with db.get_conn() as conn:
            external_id = db.upsert_external_track(
                conn,
                server_item_id=cand.item_id,
                server_path=cand.server_path,
                title=cand.title,
                artist=cand.artist,
                duration_ms=cand.duration_ms,
            )
            # Remember which file covers this video. Without it, a sync while
            # the server can't be searched drops the song (the archive stops a
            # download), and so does deleting the library copy.
            db.set_video_link(conn, entry.video_id, external_id)
        resolved[entry.video_id] = external_id

    if failures:
        # Loud on purpose. A blanket lookup failure looks exactly like
        # "found no duplicates" from the outside -- that ambiguity is what
        # made v0.2.2's silent no-op so hard to notice.
        log.warning(
            "%d/%d library lookups failed this run; those tracks will be downloaded "
            "rather than matched",
            failures,
            len(entries),
        )
    return resolved


def tidy_up() -> None:
    """Small repairs to what earlier versions left, before anything syncs."""
    try:
        _require_current()
    except RuntimeError as exc:
        log.error("nothing will sync: %s", exc)
        return
    for step in (backfill_pool_metadata, fix_hidden_pool_files, m3u.rewrite_missing_bom, backfill_pool_markers):
        try:
            step()
        except Exception:  # noqa: BLE001 -- one that fails must not stop crate, or the others
            log.exception("start-up repair %s failed", step.__name__)


def backfill_pool_metadata() -> int:
    """Fill in artist/duration for pool rows that lack them, from the files.

    Matching requires title, artist AND duration, and refuses when any is
    missing -- correctly, since title+artist alone is the rule that deleted
    a playlist in v0.2. But that means a row missing artist or duration can
    never match anything, so reconcile reports nothing and looks broken
    rather than saying why.

    Rows written by the 0.2 -> 0.3 migration were exactly this: it only had
    a filename to work from. The values are sitting in each file's tags, so
    read them. Cheap and idempotent -- only touches rows still missing
    something, so it no-ops on every run after the first.
    """
    with db.get_conn() as conn:
        rows = db.pool_tracks_missing_metadata(conn)
    if not rows:
        return 0

    fixed = 0
    for row in rows:
        path = Path(row["path"])
        if not path.exists():
            continue
        title, artist, duration_ms = read_file_metadata(path)
        if artist is None and duration_ms is None:
            continue
        with db.get_conn() as conn:
            db.record_pool_track(
                conn,
                row["video_id"],
                row["path"],
                title=row["title"] or title,
                artist=row["artist"] or artist,
                duration_ms=row["duration_ms"] or duration_ms,
            )
        fixed += 1

    if fixed:
        log.info("backfilled artist/duration for %d pool track(s) from their tags", fixed)
    return fixed


def fix_hidden_pool_files() -> int:
    """Rename pool files whose name starts with "." (Jellyfin ignores them).

    Idempotent. Updates pool_tracks.path and regenerates the m3us of every
    playlist that holds a renamed track. The "[video_id]" suffix is untouched,
    so backfill_pool_markers' ownership check still passes.
    """
    with db.get_conn() as conn:
        rows = db.list_pool_tracks(conn)

    renamed = 0
    affected: set[str] = set()
    for row in rows:
        path = Path(row["path"])
        if not path.name.startswith(".") or not path.exists():
            continue
        new_path = unhide_file(path)
        if new_path == path:
            log.warning("could not unhide %s: target exists or rename failed", path.name)
            continue
        with db.get_conn() as conn:
            db.record_pool_track(
                conn,
                row["video_id"],
                str(new_path),
                title=row["title"],
                artist=row["artist"],
                duration_ms=row["duration_ms"],
            )
            affected.update(db.playlists_referencing_video(conn, row["video_id"]))
        renamed += 1

    for slug in affected:
        m3u.regenerate(slug)
    if renamed:
        log.info("renamed %d hidden (dot-prefixed) pool file(s)", renamed)
    return renamed


def backfill_pool_markers() -> int:
    """Stamp CRATE_MANAGED onto pool files that predate it.

    Files copied in by the 0.2 -> 0.3 migration never got the marker, so
    reconcile could not prove they were crate's and refused to touch any of
    them -- i.e. the entire pre-0.3 library.

    Claiming ownership of a file is not something to do loosely, so this
    only stamps a file when three things already agree: it sits under
    pool_dir, a pool_tracks row points at it, and the video id embedded in
    its filename matches that row. Anything else is left alone, marker
    absent, and reconcile keeps refusing it.
    """
    with db.get_conn() as conn:
        rows = db.list_pool_tracks(conn)

    stamped = 0
    for row in rows:
        path = Path(row["path"])
        if not path.exists() or is_crate_managed(path):
            continue
        try:
            path.relative_to(settings.pool_dir)
        except ValueError:
            log.warning("not claiming %s: outside the pool directory", path)
            continue
        match = _POOL_ID_RE.search(path.stem)
        if not match or match.group(1) != row["video_id"]:
            log.warning("not claiming %s: filename id doesn't match its pool row", path.name)
            continue
        try:
            mark_pool_track(path, row["video_id"])
            stamped += 1
        except Exception:  # noqa: BLE001
            log.warning("could not mark %s as crate-managed", path.name)

    if stamped:
        log.info("stamped %d pre-existing pool file(s) as crate-managed", stamped)
    return stamped


def adopt_server_additions(slug: str) -> int:
    """Keep songs someone added to a crate playlist on the media server.

    Crate rebuilds a playlist from its own database, so a song added on the
    server would be wiped on the next sync. Before that rebuild, ask the
    server what the playlist holds, and record anything crate didn't write
    as a hand-added (manual) item. Manual items survive syncs and keep the
    song's file out of a prune.

    A native playlist is compared with the songs crate last put on it. For an
    .m3u playlist (Navidrome, or native playlists off) the server's list is
    compared with crate's own. Best effort: if the server can't be asked, the
    playlist hasn't been indexed, or crate rewrote the m3u a moment ago (the server may still show
    the old one, which would look like additions that are really songs the
    source just dropped), nothing is adopted. Returns how many were added.
    """
    if not media.is_configured():
        return 0
    native = media.native_playlists()
    removed: list = []
    try:
        if native:
            candidates, removed = media.native_changes(slug)
        else:
            m3u_path = settings.m3u_path(slug)
            if not m3u_path.exists() or time.time() - m3u_path.stat().st_mtime < _ADOPT_SETTLE_SECONDS:
                return 0
            playlist_id = media.find_playlist_for_slug(slug)
            if not playlist_id:
                return 0
            candidates = []
            with db.get_conn() as conn:
                known = {r["server_item_id"] for r in db.playlist_items_for(conn, slug)}
            for item_id in media.playlist_item_ids(playlist_id):
                if item_id not in known:
                    track = media.get_track(item_id)
                    if track is not None:
                        candidates.append(track)
        with db.get_conn() as conn:
            rows = db.playlist_items_for(conn, slug)
            known_ids = {r["server_item_id"] for r in rows if r.get("server_item_id")}
            known_names = {Path(r["path"]).name for r in rows if r.get("path")}
        extras = [
            t for t in candidates
            if t.item_id not in known_ids and Path(t.path).name not in known_names
        ]
    except media.LookupFailed as exc:
        log.warning("couldn't check %s for songs added on the server: %s", slug, exc)
        return 0
    except Exception:  # noqa: BLE001 -- adoption must never break a sync
        log.exception("checking %s for songs added on the server failed", slug)
        return 0

    dropped = 0
    if removed:
        # Songs somebody took off in Jellyfin. Only hand-added ones are
        # dropped here; a song from the source comes back on the next sync.
        with db.get_conn() as conn:
            for track in removed:
                match = _POOL_ID_RE.search(Path(track.path).stem)
                if match and db.get_pool_track(conn, match.group(1)) is not None:
                    item = {"video_id": match.group(1)}
                else:
                    row = conn.execute(
                        "SELECT id FROM external_tracks WHERE server_item_id = ?", (track.item_id,)
                    ).fetchone()
                    if row is None:
                        continue
                    item = {"external_id": row["id"]}
                if db.remove_manual_playlist_item(conn, slug, item):
                    dropped += 1
        if dropped:
            log.info("dropped %d hand-added song(s) removed from %s on the media server", dropped, slug)

    added = 0
    with db.get_conn() as conn:
        for track in extras:
            match = _POOL_ID_RE.search(Path(track.path).stem)
            if match and db.get_pool_track(conn, match.group(1)) is not None:
                item = {"source": "pool", "video_id": match.group(1)}
            else:
                external_id = db.upsert_external_track(
                    conn,
                    server_item_id=track.item_id,
                    server_path=track.path,
                    title=track.title,
                    artist=track.artist,
                    duration_ms=track.duration_ms,
                )
                item = {"source": "external", "external_id": external_id}
            if db.append_playlist_item(conn, slug, item):
                added += 1
    if added:
        log.info("kept %d song(s) added to %s on the media server", added, slug)
    return added


def _keep_manual(conn, slug: str, items: list[dict]) -> None:
    """Songs added by hand survive a sync, after what the source lists. One the
    source now lists itself isn't kept twice, but stays marked as hand-added so
    it remains if the source drops it again."""
    def key(i: dict) -> tuple:
        return i["source"], i.get("video_id"), i.get("external_id")

    listed = {key(i): i for i in items}
    for kept in db.manual_playlist_items(conn, slug):
        if key(kept) in listed:
            listed[key(kept)].update(manual=True, added_at=kept["added_at"])
        else:
            items.append(kept)


def _gone_twice(conn, slug: str, items: list[dict], entries: list) -> list[dict]:
    """`items`, with the songs back in that the source listed before and doesn't
    now, unless the reading before this one missed them too. YouTube sometimes
    answers with part of a playlist, and that must not take songs off it."""
    def key(i: dict) -> str:
        return i.get("video_id") or f"external {i['external_id']}"

    listed = {e.video_id for e in entries if e.video_id}
    have = {key(i) for i in items}
    missed = set(json.loads(db.get_meta(conn, f"missed:{slug}") or "[]"))
    now_missing = []
    for place, row in enumerate(db.playlist_items_for(conn, slug)):
        if row["manual"] or key(row) in have:
            continue
        # The same song may have moved to a library copy, or back.
        videos = {row["video_id"]} if row["video_id"] else db.videos_linked_to(conn, row["external_id"])
        if videos & listed:
            continue
        if key(row) not in missed:
            now_missing.append(key(row))
            items.insert(min(place, len(items)), {k: row[k] for k in ("source", "video_id", "external_id", "added_at")})
    db.set_meta(conn, f"missed:{slug}", json.dumps(now_missing))
    return items


def _sync_membership(slug: str, entries: list, external: dict[str, int] | None = None) -> int:
    """Rebuild a playlist's membership from the live source playlist order.

    Membership is derived from the source playlist, not from what happened
    to download this run -- that's what lets a song already sitting in the
    pool (fetched for some other playlist) join this one with no download
    at all. A song leaves once two readings in a row don't list it.
    """
    external = external or {}
    with db.get_conn() as conn:
        items = []
        for entry in entries:
            if not entry.video_id:
                continue
            if db.get_pool_track(conn, entry.video_id) is not None:
                items.append({"source": "pool", "video_id": entry.video_id})
            elif entry.video_id in external:
                items.append({"source": "external", "external_id": external[entry.video_id]})
        items = _gone_twice(conn, slug, items, entries)
        _keep_manual(conn, slug, items)
        db.replace_playlist_items(conn, slug, items)
    return len(items)


def find_orphans() -> tuple[list, list]:
    """(orphans, kept): pool rows no crate playlist references, split into
    those a prune would delete and those it keeps because the server has them
    on a playlist crate does not manage, or someone has a heart on them. Raises media.LookupFailed if the
    server is configured but can't be asked."""
    with db.get_conn() as conn:
        songs_kept = {r["video_id"] for r in conn.execute("SELECT video_id FROM kept_songs")}
        orphans = [
            row
            for row in db.list_pool_tracks(conn)
            if not db.playlists_referencing_video(conn, row["video_id"]) and row["video_id"] not in songs_kept
        ]
        slugs = {p.slug for p in db.list_playlists(conn)}
    if not orphans or not media.is_configured():
        return orphans, []
    protected = media.other_playlist_filenames(slugs) | media.favourite_filenames()
    kept = [r for r in orphans if Path(r["path"]).name in protected]
    return [r for r in orphans if r not in kept], kept


def _gc_orphan_pool_tracks() -> int:
    """Delete pool files that no playlist references any more.

    This is deliberately the ONLY automatic deletion in crate, and it turns
    on a fact crate owns outright -- "nothing points at this row" -- rather
    than on any judgement about whether two songs are the same. That makes
    it categorically safer than v0.2's reconcile, which deleted based on a
    fuzzy title match. Still gated behind PRUNE_REMOVED, default off.

    One more rule: a file that sits on any playlist crate does not manage
    (made in Jellyfin or a client), or that anyone has as a favourite, is
    kept. If the server can't be asked,
    nothing is deleted this time.
    """
    removed = 0
    with pool_lock():
        try:
            orphans, kept = find_orphans()
        except media.LookupFailed as exc:
            log.warning("prune skipped, can't read the server's playlists and favourites: %s", exc)
            return 0
        for row in kept:
            log.info("kept pool track %s, it is a favourite or on a playlist crate doesn't manage", row["video_id"])
        for row in orphans:
            try:
                # Row first: the database refuses if a playlist picked the
                # song up since the list was made, and then the file stays.
                with db.get_conn() as conn:
                    db.delete_pool_track(conn, row["video_id"])
                    trash.put(conn, row, Path(row["path"]), trash.PRUNED)
            except sqlite3.IntegrityError:
                continue
            except OSError:
                log.exception("could not prune %s", row["path"])
                continue
            remove_from_archive(row["video_id"])
            removed += 1
            log.info("pruned orphaned pool track %s (%s)", row["video_id"], row["path"])
    return removed


@dataclass
class GeneratedItem:
    """One song of a generated playlist: a library song (item_id) or a
    YouTube video to download (video_id)."""

    title: str
    artist: str | None = None
    duration_ms: int | None = None
    video_id: str | None = None
    item_id: str | None = None
    server_path: str | None = None


def _fill(
    slug: str,
    title: str,
    *,
    read: Callable[[], list],
    download: Callable[[list, dict[str, int]], BatchResult],
    arrange: Callable[[list, dict[str, int]], object],
    followed: bool,
) -> RunResult:
    """One run of a playlist, whoever decides what is on it: `read` what it
    should hold, `download` what neither the pool nor the user's own library
    has, `arrange` its songs, and tell the media server. The outcome goes to
    the run log, a failure too."""
    with _lock_for(slug):
        with db.get_conn() as conn:
            run_id = db.start_run(conn, slug)
        batch, error = BatchResult(tracks=[], skipped=0, failed=0), None
        try:
            entries = read()
            # Ask the user's own library first. Anything it already has is
            # marked in the download archive so yt-dlp skips it entirely --
            # the playlist then points at their copy instead.
            external = _resolve_from_library(entries)
            with pool_lock():
                for video_id in external:
                    add_to_archive(video_id)
                batch = download(entries, external)
                finish_downloads(batch)
                # Downloading can take an hour. Writing on would bring a
                # playlist removed meanwhile back on the media server.
                with db.get_conn() as conn:
                    if db.get_playlist_by_slug(conn, slug) is None:
                        raise ValueError("The playlist was removed while it was being filled.")
                # Still locked, so no prune sees the new files as unused.
                adopt_server_additions(slug)
                arrange(entries, external)
            if followed and settings.prune_removed:
                _gc_orphan_pool_tracks()
            with db.get_conn() as conn:
                paths = [Path(r["path"]) for r in db.playlist_items_for(conn, slug) if r["path"]]
            write_playlist_cover(slug, paths)
            m3u.regenerate(slug)
            media.trigger_scan()
        except Exception as exc:  # noqa: BLE001 -- surfaced via run log / job status
            log.exception("filling playlist %s failed", slug)
            batch, error = BatchResult(tracks=[], skipped=0, failed=0), str(exc)
        with db.get_conn() as conn:
            if error:
                db.finish_run(conn, run_id, error=error)
            else:
                db.finish_run(conn, run_id, added=len(batch.tracks), skipped=batch.skipped, failed=batch.failed)
            if followed:
                db.touch_last_checked(conn, slug)
    return RunResult(
        slug=slug, title=title, added=len(batch.tracks), skipped=batch.skipped, failed=batch.failed, error=error
    )


def pull_generated(
    slug: str, title: str, items: list[GeneratedItem], *, on_progress: Optional[ProgressCallback] = None
) -> RunResult:
    """Make `slug` hold exactly `items`, in order, plus any songs added by
    hand. Like pull_playlist, but the list comes from the caller and not from
    a YouTube playlist, so the playlist is local (never synced from a url).

    Library songs are linked. A video is linked to the user's own copy if the
    library has it, and downloaded otherwise. Pruning is left to the caller,
    so a song moving between two generated playlists isn't deleted on the way.
    """
    _require_current()
    with db.get_conn() as conn:
        existing = db.get_playlist_by_slug(conn, slug)
        if existing is None:
            db.create_local_playlist(conn, slug=slug, title=title)
        elif existing.title != title:
            conn.execute("UPDATE playlists SET title = ? WHERE slug = ?", (title, slug))

    def read() -> list:
        return [
            PlaylistEntry(video_id=i.video_id, title=i.title, index=n, duration_ms=i.duration_ms, artist=i.artist)
            for n, i in enumerate(items, start=1)
            if i.video_id
        ]

    def download(entries: list, external: dict[str, int]) -> BatchResult:
        with db.get_conn() as conn:
            wanted = [
                e.video_id
                for e in entries
                if e.video_id not in external and db.get_pool_track(conn, e.video_id) is None
            ]
        return download_videos(wanted, on_progress=on_progress)

    def arrange(entries: list, external: dict[str, int]) -> None:
        with db.get_conn() as conn:
            members = []
            for i in items:
                if i.item_id:
                    external_id = db.upsert_external_track(
                        conn,
                        server_item_id=i.item_id,
                        server_path=i.server_path or "",
                        title=i.title,
                        artist=i.artist,
                        duration_ms=i.duration_ms,
                    )
                    members.append({"source": "external", "external_id": external_id})
                elif i.video_id and db.get_pool_track(conn, i.video_id) is not None:
                    members.append({"source": "pool", "video_id": i.video_id})
                elif i.video_id and i.video_id in external:
                    members.append({"source": "external", "external_id": external[i.video_id]})
            _keep_manual(conn, slug, members)
            db.replace_playlist_items(conn, slug, members)

    return _fill(slug, title, read=read, download=download, arrange=arrange, followed=False)


def _resolve_slug(conn, yt_id: str, title: str, owner: str = "") -> str:
    existing = db.get_playlist_by_yt_id(conn, yt_id, owner)
    if existing:
        return existing.slug
    # A title another playlist already has gets a short slice of the YouTube id.
    return db.unique_slug(conn, slugify(title), owner, suffix=yt_id[-6:])


def pull_playlist(
    url: str,
    *,
    mark_synced: bool = False,
    on_progress: Optional[ProgressCallback] = None,
    on_slug_resolved: Optional[Callable[[str], None]] = None,
    owner: str = "",
) -> RunResult:
    """Run the full workflow: resolve source order -> download anything not
    already pooled -> tag -> enrich -> ReplayGain -> rebuild membership ->
    m3u -> Jellyfin scan. Shared by the CLI, the API, and the scheduler.

    Idempotent, and cheap on repeat: the global download archive means a
    video already in the pool is never fetched again, whether it was pulled
    for this playlist or a different one.

    on_slug_resolved, if given, fires as soon as the slug is known -- before
    any downloading starts. Callers that create a job before the slug
    exists (an ad-hoc pull from a pasted url) use this to attach the job to
    its playlist right away, so a page reload mid-download can find it.
    """
    _require_current()
    info = probe_playlist(url)

    with db.get_conn() as conn:
        slug = _resolve_slug(conn, info.yt_id, info.title, owner)
        db.upsert_playlist(
            conn, yt_id=info.yt_id, slug=slug, title=info.title, url=url, owner=owner
        )
        if mark_synced:
            db.set_synced(conn, slug, True)

    if on_slug_resolved:
        on_slug_resolved(slug)

    def read() -> list:
        entries = list_playlist_entries(url)
        # Membership is rebuilt wholesale from this listing, so an empty
        # response would silently empty the playlist. A transient YouTube
        # failure must never look like "the user deleted everything".
        with db.get_conn() as conn:
            existing_count = len(db.playlist_items_for(conn, slug))
        if not entries and existing_count:
            raise ValueError(
                f"source playlist listed 0 entries but {slug!r} currently has "
                f"{existing_count} -- refusing to empty it on a possibly transient failure"
            )
        backfill_video_links(slug, entries)
        return entries

    return _fill(
        slug, info.title, read=read, followed=True,
        download=lambda entries, external: download_new_tracks(url, on_progress=on_progress),
        arrange=lambda entries, external: _sync_membership(slug, entries, external),
    )


def sync_check(slug: str, *, on_progress: Optional[ProgressCallback] = None) -> RunResult:
    """Force an out-of-band sync run for an already-known playlist."""
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
    if playlist is None:
        raise ValueError(f"No such playlist: {slug}")
    if playlist.local:
        raise ValueError(f"{slug!r} has no YouTube playlist to check")
    return pull_playlist(playlist.url, on_progress=on_progress, owner=playlist.owner)


def rescan(slug: str) -> None:
    """Regenerate the m3u + trigger a Jellyfin scan without downloading."""
    m3u.regenerate(slug)
    media.trigger_scan()


def rescan_all() -> None:
    with db.get_conn() as conn:
        playlists = db.list_playlists(conn)
    for p in playlists:
        m3u.regenerate(p.slug)
    media.trigger_scan()


def remove_playlist(slug: str, *, purge: bool = False) -> int:
    """Stop tracking a playlist. Returns how many pool files were deleted.

    Dropping the playlist removes its membership rows, which is all that is
    needed -- with a shared pool there is no per-playlist folder to delete,
    and the old rmtree would have destroyed files other playlists still
    reference.

    purge=True additionally garbage-collects pool files that nothing points
    at any more. A track shared with another playlist therefore survives,
    which is the behaviour the pool exists to provide.
    """
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
        if playlist is None:
            raise ValueError(f"No such playlist: {slug}")
    media.forget_playlist(slug)  # while its title is still on record
    with db.get_conn() as conn:
        db.delete_playlist(conn, slug)

    settings.m3u_path(slug).unlink(missing_ok=True)
    try:
        media.delete_native_playlist(slug)
    except media.LookupFailed:
        log.warning("couldn't remove %s's playlist from the media server", slug)
    settings.cover_path(slug).unlink(missing_ok=True)

    removed = _gc_orphan_pool_tracks() if purge else 0
    media.trigger_scan()
    return removed
