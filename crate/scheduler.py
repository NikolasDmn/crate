from __future__ import annotations

import logging

from apscheduler.schedulers.background import BackgroundScheduler

from . import db, jobs, mediaserver
from .config import settings

log = logging.getLogger(__name__)

_scheduler: BackgroundScheduler | None = None


def _run_check(playlist_slug: str) -> None:
    with db.get_conn() as conn:
        job_id = db.create_job(conn, slug=playlist_slug)
    try:
        # Routed through jobs.run_check_job (not core.pull_playlist
        # directly) so a scheduler-triggered sync is exactly as visible
        # -- live progress + a playlist broadcast -- as a manual check.
        jobs.run_check_job(job_id, playlist_slug)
    except Exception:  # noqa: BLE001 -- one bad playlist shouldn't kill the loop/batch
        log.exception("sync check failed for %s", playlist_slug)


def _check_due_playlists() -> None:
    with db.get_conn() as conn:
        due = db.due_for_sync(conn, settings.sync_interval_hours)
    for playlist in due:
        log.info("sync check due for %s", playlist.slug)
        _run_check(playlist.slug)


def _migrate_all_playlists() -> None:
    """One-off, run at most once per backend switch: re-check every known
    playlist against the newly active media server backend right away,
    instead of waiting for each playlist's normal sync schedule to come
    around. This is what makes swapping JELLYFIN_* env vars for NAVIDROME_*
    (or back) "just work" -- previously-downloaded tracks get reconciled
    against the new backend, and the new backend gets a scan trigger,
    within moments of the service starting back up."""
    with db.get_conn() as conn:
        playlists = db.list_playlists(conn)
    log.info(
        "media server backend switched to %s -- eagerly re-syncing %d playlist(s)",
        mediaserver.active_backend_name(),
        len(playlists),
    )
    for playlist in playlists:
        _run_check(playlist.slug)


def start() -> BackgroundScheduler:
    global _scheduler
    if _scheduler is not None:
        return _scheduler
    _scheduler = BackgroundScheduler(timezone="UTC")
    _scheduler.add_job(
        _check_due_playlists,
        "interval",
        minutes=settings.scheduler_poll_minutes,
        id="sync_check_poll",
    )

    with db.get_conn() as conn:
        switched = mediaserver.check_and_record_backend_switch(conn)
    if switched:
        # No trigger= means "run once, as soon as possible" -- on the
        # scheduler's own worker thread, so this never blocks startup.
        _scheduler.add_job(_migrate_all_playlists, id="backend_switch_migration")

    _scheduler.start()
    log.info(
        "scheduler started: polling every %.1f min for playlists due (default interval %.1fh)",
        settings.scheduler_poll_minutes,
        settings.sync_interval_hours,
    )
    return _scheduler


def shutdown() -> None:
    global _scheduler
    if _scheduler is not None:
        _scheduler.shutdown(wait=False)
        _scheduler = None
