from __future__ import annotations

import logging
from datetime import datetime, timedelta, timezone

from apscheduler.schedulers.background import BackgroundScheduler

from . import accounts, daily, db, fingerprint, jobs, lidarr, maloja, media, upgrade_requests, upgrades
from .config import settings

log = logging.getLogger(__name__)

_scheduler: BackgroundScheduler | None = None


def _run_check(playlist_slug: str, owner: str = "") -> None:
    with db.get_conn() as conn:
        job_id = db.create_job(conn, slug=playlist_slug, owner=owner)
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
        _run_check(playlist.slug, playlist.owner)


def _index_library() -> None:
    try:
        fingerprint.index_library()
    except Exception:  # noqa: BLE001 -- indexing must never take the scheduler down
        log.exception("fingerprint index run failed")


def _upgrade_picks() -> None:
    try:
        upgrades.run_daily()
    except Exception:  # noqa: BLE001 -- a bad refresh must never take the scheduler down
        log.exception("upgrade picks run failed")


def _follow_requests() -> None:
    try:
        upgrade_requests.poll()
    except Exception:  # noqa: BLE001
        log.exception("following FLAC requests failed")


def _auto_swap() -> None:
    try:
        upgrade_requests.auto_swap()
    except Exception:  # noqa: BLE001
        log.exception("auto swap failed")


def _assign_owners() -> None:
    """Navidrome imports a new .m3u when it next scans, as the admin's."""
    try:
        with db.get_conn() as conn:
            slugs = [p.slug for p in db.list_playlists(conn) if p.owner]
        for slug in slugs:
            media.assign_owner(slug)
    except Exception:  # noqa: BLE001
        log.exception("handing playlists to their owners failed")


def _local_timezone():
    try:
        from tzlocal import get_localzone

        return get_localzone()
    except Exception:  # noqa: BLE001 -- fall back to UTC
        return timezone.utc


DAILY_RETRY_HOURS = 2


def _run_daily(retry: bool = True) -> None:
    try:
        daily.run()
    except Exception:  # noqa: BLE001 -- a failed refresh must never take the scheduler down
        log.exception("daily mixes failed")
        if retry and _scheduler is not None:
            _scheduler.add_job(
                lambda: _run_daily(retry=False),
                "date",
                run_date=datetime.now(timezone.utc) + timedelta(hours=DAILY_RETRY_HOURS),
                id="daily_mixes_retry",
                replace_existing=True,
            )


def _fingerprinting_possible() -> bool:
    if not settings.fingerprint_enabled:
        return False
    if not fingerprint.available():
        log.warning("fingerprint matching disabled: fpcalc not found")
        return False
    return media.is_configured() and bool(settings.external_library_id_list)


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
    if accounts.enabled() and settings.media_server.strip().lower() == "navidrome":
        _scheduler.add_job(
            _assign_owners, "interval", minutes=2, id="playlist_owners",
            max_instances=1, coalesce=True,
        )
    fingerprint.allow_indexing()
    if _fingerprinting_possible():
        # First run starts right away; after that, only new items are
        # fingerprinted, so later runs are short. max_instances=1 keeps a
        # slow first pass from overlapping the next one.
        _scheduler.add_job(
            _index_library,
            "interval",
            hours=settings.fingerprint_index_interval_hours,
            id="fingerprint_index",
            max_instances=1,
            coalesce=True,
            next_run_time=datetime.now(timezone.utc),
        )
    if maloja.configured():
        # Daily at the configured local hour, plus once on start so the page
        # isn't empty until tomorrow.
        _scheduler.add_job(
            _upgrade_picks,
            "cron",
            hour=settings.upgrades_hour,
            minute=0,
            timezone=_local_timezone(),
            id="upgrade_picks",
            max_instances=1,
            coalesce=True,
        )
        _scheduler.add_job(
            _upgrade_picks,
            "date",
            run_date=datetime.now(timezone.utc) + timedelta(seconds=30),
            id="upgrade_picks_start",
        )
    if settings.auto_swap_enabled and _fingerprinting_possible():
        # Later than the index's own first run, so it has a head start.
        _scheduler.add_job(
            _auto_swap,
            "interval",
            hours=settings.auto_swap_interval_hours,
            id="auto_swap",
            max_instances=1,
            coalesce=True,
            next_run_time=datetime.now(timezone.utc) + timedelta(minutes=30),
        )
    if lidarr.configured():
        _scheduler.add_job(
            _follow_requests, "interval", minutes=15, id="flac_requests",
            max_instances=1, coalesce=True,
        )

    if settings.daily_enabled and settings.listenbrainz_user:
        from apscheduler.triggers.cron import CronTrigger

        hour, _, minute = settings.daily_time.partition(":")
        _scheduler.add_job(
            _run_daily,
            CronTrigger(hour=int(hour), minute=int(minute or 0), timezone=settings.daily_timezone),
            id="daily_mixes",
            max_instances=1,
            coalesce=True,
        )
        log.info("daily mixes at %s %s", settings.daily_time, settings.daily_timezone)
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
        fingerprint.stop_indexing()
        _scheduler.shutdown(wait=False)
        _scheduler = None
