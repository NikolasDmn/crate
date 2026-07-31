from __future__ import annotations

import logging
import shutil
import threading
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Optional

from . import db, jellyfin, m3u, replaygain
from .config import settings
from .downloader import (
    ProgressCallback,
    _flat_entry_ids,
    download_new_tracks,
    probe_playlist,
    remove_from_archive,
    slugify,
)
from .tagging import (
    apply_basic_tags,
    enrich_with_musicbrainz,
    finalize_playlist_tags,
    write_folder_cover,
)

log = logging.getLogger(__name__)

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


def _record_new_tracks(slug: str, tracks: list) -> None:
    with db.get_conn() as conn:
        for track in tracks:
            if track.video_id:
                db.record_track(conn, slug, track.video_id, str(track.path), seq=track.track_number)


def _prune_removed_tracks(slug: str, url: str) -> int:
    """If PRUNE_REMOVED is on, delete local tracks whose video id is no
    longer present in the live source playlist. Off by default -- resolves
    the design doc's open retention question in favor of add-only unless
    explicitly opted in."""
    live_ids = set(_flat_entry_ids(url))
    with db.get_conn() as conn:
        stored = db.tracks_for_playlist(conn, slug)

    removed = 0
    for row in stored:
        if row["video_id"] in live_ids:
            continue
        # kind == "external" rows point at a file crate never downloaded
        # (a dedupe match living in the user's own library) -- crate must
        # never delete a file it doesn't own, even under PRUNE_REMOVED.
        if row["kind"] == "local":
            Path(row["path"]).unlink(missing_ok=True)
        remove_from_archive(settings.archive_path(slug), row["video_id"])
        with db.get_conn() as conn:
            db.delete_track(conn, slug, row["video_id"])
        removed += 1

    if removed:
        log.info("pruned %d track(s) no longer in source playlist %s", removed, slug)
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
    """Run the full workflow: download -> tag -> enrich -> ReplayGain ->
    finalize album/cover -> m3u -> Jellyfin scan. Shared by the CLI, the
    API, and the scheduler. Idempotent -- safe to call repeatedly on the
    same playlist, since yt-dlp's download archive means already-pulled
    tracks are skipped.

    on_slug_resolved, if given, fires as soon as the slug is known -- before
    any downloading starts. Callers that create a job before the slug
    exists (an ad-hoc pull from a pasted url) use this to attach the job to
    its playlist right away, so a page reload mid-download can find it.
    """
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
            batch = download_new_tracks(url, slug, on_progress=on_progress)
            for track in batch.tracks:
                apply_basic_tags(track)
                enrich_with_musicbrainz(track)
            replaygain.apply_replaygain([t.path for t in batch.tracks])
            _record_new_tracks(slug, batch.tracks)
            if settings.prune_removed:
                _prune_removed_tracks(slug, url)
            finalize_playlist_tags(slug, info.title)
            write_folder_cover(slug)
            m3u.regenerate(slug)
            jellyfin.trigger_scan()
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
    jellyfin.trigger_scan()


def rescan_all() -> None:
    with db.get_conn() as conn:
        playlists = db.list_playlists(conn)
    for p in playlists:
        m3u.regenerate(p.slug)
    jellyfin.trigger_scan()


def remove_playlist(slug: str, *, purge: bool = False) -> None:
    """Stop tracking a playlist. By default this only drops it from the DB
    (and future sync checks) -- the downloaded tracks are left alone, since
    deleting media is exactly the kind of thing that shouldn't happen by
    accident. Pass purge=True to also delete the on-disk folder, m3u, and
    download archive.
    """
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
        if playlist is None:
            raise ValueError(f"No such playlist: {slug}")
        db.delete_playlist(conn, slug)

    if purge:
        shutil.rmtree(settings.playlist_dir(slug), ignore_errors=True)
        (settings.playlists_dir / f"{slug}.m3u").unlink(missing_ok=True)
        settings.archive_path(slug).unlink(missing_ok=True)
        jellyfin.trigger_scan()
