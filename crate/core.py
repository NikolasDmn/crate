from __future__ import annotations

import logging
import shutil
import threading
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Optional

from mutagen.easyid3 import EasyID3

from . import db, m3u, mediaserver, replaygain
from .config import settings
from .matching import TrackMatch
from .downloader import (
    ProgressCallback,
    _flat_entry_ids,
    add_to_archive,
    download_new_tracks,
    list_playlist_entries,
    probe_playlist,
    remove_from_archive,
    slugify,
)
from .tagging import (
    apply_basic_tags,
    enrich_with_musicbrainz,
    finalize_playlist_tags,
    split_title,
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
    deduped: int = 0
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


def _heal_missing_external(slug: str) -> int:
    """If a dedupe-matched external file has since vanished (the user
    removed or moved that song in Jellyfin), clear the stale record so the
    video reverts to "unknown". The next steps in this same run
    (_dedupe_before_download, then download_new_tracks) naturally
    re-resolve it -- either to a new external match, or a real download,
    since it's no longer in the yt-dlp archive either."""
    with db.get_conn() as conn:
        rows = db.tracks_for_playlist(conn, slug)

    healed = 0
    for row in rows:
        if row["kind"] != "external" or Path(row["path"]).exists():
            continue
        remove_from_archive(settings.archive_path(slug), row["video_id"])
        with db.get_conn() as conn:
            db.delete_track(conn, slug, row["video_id"])
        healed += 1

    if healed:
        log.info("cleared %d stale external track record(s) for %s", healed, slug)
    return healed


def _own_audio_quality_kbps() -> int | None:
    try:
        return int(settings.audio_quality.lower().rstrip("k"))
    except ValueError:
        return None


def _pick_genuine_duplicate(
    candidates: list[TrackMatch], *, exclude_path: Path | None, music_root: Path
) -> TrackMatch | None:
    """Turn raw search results into an actual dedupe decision. This is
    deliberately conservative in two independent ways, because a match that
    merely *shows up in a search* is not enough evidence to skip a download
    or -- far more dangerously -- delete a local file:

    1. Verification: a candidate only counts if crate can see a real file
       at that path from its OWN filesystem view (match.exists()), and that
       file is confirmed to not already be one crate owns. The backend's
       reported path is untrusted input -- Jellyfin/Navidrome may mount the
       same underlying storage at a completely different in-container path
       than crate's own MUSIC_ROOT, so a self-match (crate finding its own
       freshly-downloaded, freshly-indexed file) can easily fail to look
       like "under MUSIC_ROOT" as a plain string. Comparing by device+inode
       (Path.samefile) catches that regardless of how different the two
       path strings look; the MUSIC_ROOT containment check on top of it
       catches a different-but-still-crate-managed file (e.g. another
       playlist's copy). Skipping unverifiable or self-owned candidates
       entirely is what actually closes the "wipe the whole playlist"
       failure mode -- everything below this is a second, independent
       layer of caution on top of that.

    2. Quality gate: even a verified, genuinely-different file is only
       "worth" skipping a download or deleting a local copy for if it's
       actually as good or better -- lossless, strictly higher bitrate than
       what crate would download itself, or corroborated by more than one
       independently-found copy (strong evidence it's a real, widely-held
       duplicate rather than one flaky/misresolved match).
    """
    verified: list[TrackMatch] = []
    for cand in candidates:
        if not cand.path.exists():
            continue
        if exclude_path is not None:
            try:
                if exclude_path.samefile(cand.path):
                    continue
            except OSError:
                pass
        resolved = cand.path.resolve()
        if resolved == music_root or music_root in resolved.parents:
            continue  # still crate's own file (self or another managed playlist)
        verified.append(cand)

    if not verified:
        return None

    own_kbps = _own_audio_quality_kbps()
    best = max(verified, key=lambda c: (c.lossless, c.bitrate_kbps or 0))
    quality_ok = best.lossless or (
        own_kbps is not None and best.bitrate_kbps is not None and best.bitrate_kbps > own_kbps
    )
    if quality_ok or len(verified) > 1:
        return best
    return None


def _dedupe_before_download(slug: str, url: str) -> int:
    """Before downloading, check the configured media server (Jellyfin or
    Navidrome -- see mediaserver.py) for each not-yet-seen entry and skip
    anything that already exists in the library at equal-or-better quality,
    pointing the eventual m3u at the existing file instead of downloading a
    duplicate. See _pick_genuine_duplicate for the verification + quality
    gate that decides whether a search hit actually counts."""
    if not settings.dedupe_enabled or not mediaserver.is_configured():
        return 0

    music_root = settings.music_root.resolve()
    with db.get_conn() as conn:
        known_ids = {t["video_id"] for t in db.tracks_for_playlist(conn, slug)}

    archive_path = settings.archive_path(slug)
    deduped = 0
    for entry in list_playlist_entries(url):
        if not entry.video_id or entry.video_id in known_ids:
            continue
        artist, title = split_title(entry.title)
        candidates = mediaserver.search_tracks(title, artist)
        match = _pick_genuine_duplicate(candidates, exclude_path=None, music_root=music_root)
        if match is None:
            continue
        add_to_archive(archive_path, entry.video_id)
        with db.get_conn() as conn:
            db.record_track(conn, slug, entry.video_id, str(match.path), kind="external", seq=entry.index)
        deduped += 1
    return deduped


def _reconcile_duplicates(slug: str) -> int:
    """Re-check every already-downloaded (local) track against the
    configured media server -- catches songs the user added to their own
    library after crate already downloaded them. On a genuine, verified,
    equal-or-better-quality match, delete crate's local copy and repoint
    the DB row at the library's copy instead. See _pick_genuine_duplicate
    for the safety checks that gate this."""
    if not settings.dedupe_enabled or not mediaserver.is_configured():
        return 0

    music_root = settings.music_root.resolve()
    with db.get_conn() as conn:
        rows = db.tracks_for_playlist(conn, slug)

    reconciled = 0
    for row in rows:
        if row["kind"] != "local":
            continue
        path = Path(row["path"])
        if not path.exists():
            continue
        try:
            tags = EasyID3(path)
            title = (tags.get("title") or [path.stem])[0]
            artist = (tags.get("artist") or [None])[0]
        except Exception:  # noqa: BLE001 -- best-effort, never blocks the run
            continue

        candidates = mediaserver.search_tracks(title, artist)
        match = _pick_genuine_duplicate(candidates, exclude_path=path, music_root=music_root)
        if match is None:
            continue

        path.unlink(missing_ok=True)
        remove_from_archive(settings.archive_path(slug), row["video_id"])
        with db.get_conn() as conn:
            db.mark_track_external(conn, slug, row["video_id"], str(match.path))
        reconciled += 1

    if reconciled:
        log.info("reconciled %d track(s) as duplicates found elsewhere for %s", reconciled, slug)
    return reconciled


def _heal_external_refs_into(playlist_dir: Path, purged_slug: str) -> int:
    """When purging a playlist, any other playlist that had deduped against
    a file physically inside this one's folder is about to have that file
    vanish out from under it. Clear those rows so the referencing playlist
    self-heals (re-downloads, or re-resolves to a new location) on its own
    next sync instead of silently losing the entry forever."""
    with db.get_conn() as conn:
        rows = db.tracks_with_path_prefix(conn, str(playlist_dir))

    healed = 0
    for row in rows:
        if row["slug"] == purged_slug:
            continue
        remove_from_archive(settings.archive_path(row["slug"]), row["video_id"])
        with db.get_conn() as conn:
            db.delete_track(conn, row["slug"], row["video_id"])
        healed += 1

    if healed:
        log.info("healed %d external reference(s) into purged playlist %s", healed, purged_slug)
    return healed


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
            _heal_missing_external(slug)
            deduped = _dedupe_before_download(slug, url)
            batch = download_new_tracks(url, slug, on_progress=on_progress)
            for track in batch.tracks:
                apply_basic_tags(track)
                enrich_with_musicbrainz(track)
            replaygain.apply_replaygain([t.path for t in batch.tracks])
            _record_new_tracks(slug, batch.tracks)
            deduped += _reconcile_duplicates(slug)
            if settings.prune_removed:
                _prune_removed_tracks(slug, url)
            finalize_playlist_tags(slug, info.title)
            write_folder_cover(slug)
            m3u.regenerate(slug)
            mediaserver.trigger_scan()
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
        deduped=deduped,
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
    mediaserver.trigger_scan()


def rescan_all() -> None:
    with db.get_conn() as conn:
        playlists = db.list_playlists(conn)
    for p in playlists:
        m3u.regenerate(p.slug)
    mediaserver.trigger_scan()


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
        playlist_dir = settings.playlist_dir(slug)
        _heal_external_refs_into(playlist_dir, slug)
        shutil.rmtree(playlist_dir, ignore_errors=True)
        (settings.playlists_dir / f"{slug}.m3u").unlink(missing_ok=True)
        settings.archive_path(slug).unlink(missing_ok=True)
        mediaserver.trigger_scan()
