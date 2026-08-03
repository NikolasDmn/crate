from __future__ import annotations

import logging
import re
import threading
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Optional

from . import db, m3u, matching, mediaserver, replaygain
from .config import settings
from .downloader import (
    ProgressCallback,
    add_to_archive,
    download_new_tracks,
    list_playlist_entries,
    pool_lock,
    probe_playlist,
    remove_from_archive,
    slugify,
)
from .tagging import (
    apply_basic_tags,
    enrich_with_musicbrainz,
    is_crate_managed,
    mark_pool_track,
    read_file_metadata,
    split_title,
    write_playlist_cover,
)

# The "[video_id]" suffix pool filenames carry, used to cross-check a file
# against its DB row before claiming ownership of it.
_POOL_ID_RE = re.compile(r"\[([^\[\]]+)\]$")

log = logging.getLogger(__name__)

# Set when the startup migration fails. While this is set, crate refuses to
# sync: an unmigrated install has an empty pool_tracks, so syncing would
# serve empty playlists and then re-download the entire library into the
# pool while the old folders sit orphaned. Failing loudly beats that.
_migration_error: str | None = None


def set_migration_error(message: str | None) -> None:
    global _migration_error
    _migration_error = message


def migration_error() -> str | None:
    return _migration_error


def _require_migrated() -> None:
    if _migration_error:
        raise RuntimeError(
            f"refusing to sync: storage migration did not complete ({_migration_error}). "
            "Fix the underlying problem and restart, or run 'crate migrate --rollback'."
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


def find_external_match(
    title: str, artist: str | None, duration_ms: int | None
) -> mediaserver.Candidate | None:
    """The user's own copy of this track, if they have one.

    Raises LookupFailed if the server couldn't be asked -- callers must not
    read that as "no match". Returns None only when the search genuinely came
    back with nothing usable.
    """
    server = mediaserver.active()
    tolerance = server.effective_tolerance_ms(settings.match_duration_tolerance_ms)
    if tolerance <= 0:
        raise mediaserver.LookupFailed(
            f"MATCH_DURATION_TOLERANCE_MS ({settings.match_duration_tolerance_ms}) is not "
            f"larger than {server.name}'s duration precision "
            f"({server.duration_precision_ms}ms), so no match could be trusted"
        )

    candidates = server.search_external(title)
    for cand in candidates:
        result = matching.compare(
            title_a=title,
            artist_a=artist,
            duration_a=duration_ms,
            title_b=cand.title,
            artist_b=cand.artist,
            duration_b=cand.duration_ms,
            tolerance_ms=tolerance,
        )
        if result.matched:
            log.info(
                "match: %r/%r -> %s (%s)", title, artist, cand.server_path, result.reason
            )
            return cand
    return None


def _resolve_from_library(entries: list) -> dict[str, int]:
    """For entries not already pooled, look for the user's own copy.

    Returns {video_id: external_tracks.id}. Purely additive: the only thing
    a match does is avoid a download and point the playlist at a file crate
    does not own. A false positive costs one wrong track in a playlist,
    which is recoverable; nothing is deleted here, ever.
    """
    server = mediaserver.active()
    if not settings.dedupe_enabled:
        return {}
    if not server.match_capable():
        # Not an error -- running without library matching is a supported
        # setup. But say why, because "matching is off" and "matching found
        # nothing" are indistinguishable from the outside, and that
        # ambiguity hid a broken release for v0.2.2.
        log.info("library matching is off: %s", server.unavailable_reason())
        return {}

    resolved: dict[str, int] = {}
    failures = 0
    for entry in entries:
        if not entry.video_id:
            continue
        with db.get_conn() as conn:
            if db.get_pool_track(conn, entry.video_id) is not None:
                continue
        artist, title = split_title(entry.title)
        try:
            cand = find_external_match(title, artist, entry.duration_ms)
        except mediaserver.LookupFailed as exc:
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


_BACKEND_META_KEY = "active_backend"


def note_backend_switch() -> bool:
    """Detect a change of media server, and invalidate what it invalidates.

    An external_tracks row is a pointer into someone else's library: a
    server item id and a path that mean nothing anywhere but the server that
    reported them. Point crate at a different server and every one of those
    pointers is stale, while still looking perfectly valid in the database.

    So a switch flags them all as missing rather than trusting them. Nothing
    is deleted and no playlist is emptied -- the rows stay, and the next pull
    re-resolves them against the new server (see reresolve_missing_external).

    Only a change between two *configured* backends counts. First-time setup
    and teardown are not switches: there was nothing being resolved before,
    or there is nothing resolving now.
    """
    current = mediaserver.active_name()
    with db.get_conn() as conn:
        previous = db.get_meta(conn, _BACKEND_META_KEY)
        db.set_meta(conn, _BACKEND_META_KEY, current)

        if not previous or previous == current:
            return False
        unconfigured = mediaserver.NullServer.name
        if previous == unconfigured or current == unconfigured:
            return False

        rows = db.list_external_tracks(conn)
        for row in rows:
            db.mark_external_missing(conn, row["id"])

    # Loud: until the next pull re-resolves them, every playlist entry that
    # points at the user's own library is pointing at the wrong server.
    log.error(
        "media server changed from %s to %s -- %d external track reference(s) are stale "
        "and will be re-resolved on the next sync of the playlists using them",
        previous,
        current,
        len(rows),
    )
    return True


def reresolve_missing_external() -> int:
    """Re-point stale external references at the current server.

    Purely additive, like every other matching path: a row that cannot be
    re-resolved is left flagged rather than deleted, and the track stays in
    the playlist. Worst case the server cannot resolve that one line, which
    is what was already happening.
    """
    server = mediaserver.active()
    if not server.match_capable():
        return 0

    with db.get_conn() as conn:
        rows = db.list_external_tracks(conn, missing_only=True)
    if not rows:
        return 0

    fixed = 0
    for row in rows:
        try:
            cand = find_external_match(row["title"], row["artist"], row["duration_ms"])
        except mediaserver.LookupFailed as exc:
            log.warning("could not re-resolve %r against %s: %s", row["title"], server.name, exc)
            continue
        if cand is None:
            continue
        with db.get_conn() as conn:
            db.repoint_external_track(
                conn, row["id"], server_item_id=cand.item_id, server_path=cand.server_path
            )
        fixed += 1

    log.info("re-resolved %d/%d external reference(s) against %s", fixed, len(rows), server.name)
    return fixed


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


def _sync_membership(slug: str, entries: list, external: dict[str, int] | None = None) -> int:
    """Rebuild a playlist's membership from the live source playlist order.

    Membership is derived from the source playlist, not from what happened
    to download this run -- that's what lets a song already sitting in the
    pool (fetched for some other playlist) join this one with no download
    at all.

    Entries crate can't resolve to anything are dropped from the playlist
    but leave the pool untouched.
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
        db.replace_playlist_items(conn, slug, items)
    return len(items)


def _gc_orphan_pool_tracks() -> int:
    """Delete pool files that no playlist references any more.

    This is deliberately the ONLY automatic deletion in crate, and it turns
    on a fact crate owns outright -- "nothing points at this row" -- rather
    than on any judgement about whether two songs are the same. That makes
    it categorically safer than v0.2's reconcile, which deleted based on a
    fuzzy title match. Still gated behind PRUNE_REMOVED, default off.
    """
    removed = 0
    with pool_lock():
        with db.get_conn() as conn:
            orphans = [
                row
                for row in db.list_pool_tracks(conn)
                if not db.playlists_referencing_video(conn, row["video_id"])
            ]
        for row in orphans:
            Path(row["path"]).unlink(missing_ok=True)
            remove_from_archive(row["video_id"])
            with db.get_conn() as conn:
                db.delete_pool_track(conn, row["video_id"])
            removed += 1
            log.info("pruned orphaned pool track %s (%s)", row["video_id"], row["path"])
    return removed


def _resolve_slug(conn, yt_id: str, title: str) -> str:
    existing = db.get_playlist_by_yt_id(conn, yt_id)
    if existing:
        return existing.slug
    slug = slugify(title)
    if db.slug_taken_by_other(conn, slug, yt_id):
        # Title collision between two different playlists -- disambiguate
        # with a short slice of the YouTube playlist id.
        slug = f"{slug}-{yt_id[-6:]}"
    return slug


def pull_playlist(
    url: str,
    *,
    mark_synced: bool = False,
    on_progress: Optional[ProgressCallback] = None,
    on_slug_resolved: Optional[Callable[[str], None]] = None,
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
    _require_migrated()
    info = probe_playlist(url)

    with db.get_conn() as conn:
        slug = _resolve_slug(conn, info.yt_id, info.title)
        db.upsert_playlist(conn, yt_id=info.yt_id, slug=slug, title=info.title, url=url)
        if mark_synced:
            db.set_synced(conn, slug, True)

    if on_slug_resolved:
        on_slug_resolved(slug)

    with _lock_for(slug):
        with db.get_conn() as conn:
            run_id = db.start_run(conn, slug)

        try:
            entries = list_playlist_entries(url)

            # Membership is rebuilt wholesale from this listing, so an empty
            # or truncated response would silently empty the playlist. A
            # transient YouTube failure must never look like "the user
            # deleted everything".
            with db.get_conn() as conn:
                existing_count = len(db.playlist_items_for(conn, slug))
            if not entries and existing_count:
                raise ValueError(
                    f"source playlist listed 0 entries but {slug!r} currently has "
                    f"{existing_count} -- refusing to empty it on a possibly transient failure"
                )

            # Anything left stale by a backend switch gets one more chance to
            # find itself on the new server before this playlist is rebuilt.
            reresolve_missing_external()

            # Ask the user's own library first. Anything it already has is
            # marked in the download archive so yt-dlp skips it entirely --
            # the playlist then points at their copy instead.
            external = _resolve_from_library(entries)

            with pool_lock():
                for video_id in external:
                    add_to_archive(video_id)
                batch = download_new_tracks(url, on_progress=on_progress)
                for track in batch.tracks:
                    apply_basic_tags(track)
                    enrich_with_musicbrainz(track)
                    mark_pool_track(track.path, track.video_id)
                replaygain.apply_replaygain([t.path for t in batch.tracks])
                _record_pool_tracks(batch.tracks)

            _sync_membership(slug, entries, external)
            if settings.prune_removed:
                _gc_orphan_pool_tracks()

            with db.get_conn() as conn:
                paths = [Path(r["path"]) for r in db.playlist_items_for(conn, slug) if r["path"]]
            write_playlist_cover(slug, paths)
            m3u.regenerate(slug)
            mediaserver.active().trigger_scan()
        except Exception as exc:  # noqa: BLE001 -- surfaced via run log / job status
            log.exception("pull failed for playlist %s", slug)
            with db.get_conn() as conn:
                db.finish_run(conn, run_id, error=str(exc))
                db.touch_last_checked(conn, slug)
            return RunResult(slug=slug, title=info.title, added=0, error=str(exc))

        with db.get_conn() as conn:
            db.finish_run(
                conn, run_id, added=len(batch.tracks), skipped=batch.skipped, failed=batch.failed
            )
            db.touch_last_checked(conn, slug)

    return RunResult(
        slug=slug,
        title=info.title,
        added=len(batch.tracks),
        skipped=batch.skipped,
        failed=batch.failed,
    )


def sync_check(slug: str, *, on_progress: Optional[ProgressCallback] = None) -> RunResult:
    """Force an out-of-band sync run for an already-known playlist."""
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
    if playlist is None:
        raise ValueError(f"No such playlist: {slug}")
    return pull_playlist(playlist.url, on_progress=on_progress)


def rescan(slug: str) -> None:
    """Regenerate the m3u + trigger a Jellyfin scan without downloading."""
    m3u.regenerate(slug)
    mediaserver.active().trigger_scan()


def rescan_all() -> None:
    with db.get_conn() as conn:
        playlists = db.list_playlists(conn)
    for p in playlists:
        m3u.regenerate(p.slug)
    mediaserver.active().trigger_scan()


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
        db.delete_playlist(conn, slug)

    settings.m3u_path(slug).unlink(missing_ok=True)
    settings.cover_path(slug).unlink(missing_ok=True)

    removed = _gc_orphan_pool_tracks() if purge else 0
    mediaserver.active().trigger_scan()
    return removed
