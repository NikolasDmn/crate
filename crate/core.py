from __future__ import annotations

import logging
from dataclasses import dataclass
from typing import Optional

from . import db, jellyfin, m3u, replaygain
from .downloader import ProgressCallback, download_new_tracks, probe_playlist, slugify
from .tagging import (
    apply_basic_tags,
    enrich_with_musicbrainz,
    finalize_playlist_tags,
    write_folder_cover,
)

log = logging.getLogger(__name__)


@dataclass
class RunResult:
    slug: str
    title: str
    added: int
    error: str | None = None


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
    url: str, *, mark_synced: bool = False, on_progress: Optional[ProgressCallback] = None
) -> RunResult:
    """Run the full workflow: download -> tag -> enrich -> ReplayGain ->
    finalize album/cover -> m3u -> Jellyfin scan. Shared by the CLI, the
    API, and the scheduler. Idempotent -- safe to call repeatedly on the
    same playlist, since yt-dlp's download archive means already-pulled
    tracks are skipped.
    """
    info = probe_playlist(url)

    with db.get_conn() as conn:
        slug = _resolve_slug(conn, info.yt_id, info.title)
        db.upsert_playlist(conn, yt_id=info.yt_id, slug=slug, title=info.title, url=url)
        if mark_synced:
            db.set_synced(conn, slug, True)
        run_id = db.start_run(conn, slug)

    try:
        tracks = download_new_tracks(url, slug, on_progress=on_progress)
        for track in tracks:
            apply_basic_tags(track)
            enrich_with_musicbrainz(track)
        replaygain.apply_replaygain([t.path for t in tracks])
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
        db.finish_run(conn, run_id, added=len(tracks))
        db.touch_last_checked(conn, slug)

    return RunResult(slug=slug, title=info.title, added=len(tracks))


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
