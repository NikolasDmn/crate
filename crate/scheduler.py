from __future__ import annotations

import logging
from datetime import datetime, timedelta, timezone

from apscheduler.schedulers.background import BackgroundScheduler

from . import accounts, daily, db, fingerprint, health, integrations, jobs, lidarr, maloja, media, trash, upgrade_requests, upgrades
from .config import settings

log = logging.getLogger(__name__)

_scheduler: BackgroundScheduler | None = None


def _run_check(playlist_slug: str, owner: str = "") -> bool:
    with db.get_conn() as conn:
        job_id = db.create_job(conn, slug=playlist_slug, owner=owner)
    try:
        # Routed through jobs.run_check_job (not core.pull_playlist
        # directly) so a scheduler-triggered sync is exactly as visible
        # -- live progress + a playlist broadcast -- as a manual check.
        jobs.run_check_job(job_id, playlist_slug)
    except Exception:  # noqa: BLE001 -- one bad playlist shouldn't kill the loop/batch
        log.exception("sync check failed for %s", playlist_slug)
        return False
    with db.get_conn() as conn:
        job = db.get_job(conn, job_id)
    return job is None or job["status"] != "error"


def _check_due_playlists() -> None:
    if not integrations.youtube():
        return
    with db.get_conn() as conn:
        due = db.due_for_sync(conn, settings.sync_interval_hours)
    for playlist in due:
        log.info("sync check due for %s", playlist.slug)
        _run_check(playlist.slug, playlist.owner)
    if due:
        _record_sync()


def _record_sync() -> None:
    """Judged on every synced playlist's last run, not just this batch, so one
    that keeps failing stays red while the others succeed. Counts only: with
    accounts on, the names are other people's."""
    with db.get_conn() as conn:
        runs = [db.last_run(conn, p.slug) for p in db.list_playlists(conn) if p.synced]
    errors = [r["error"] for r in runs if r and r["error"]]
    if errors:
        many = f"{len(errors)} synced playlists" if len(errors) > 1 else "1 synced playlist"
        health.record("sync", False, f"{many} couldn't sync.")
    else:
        health.record("sync", True)


def _index_library() -> None:
    try:
        fingerprint.index_library()
    except Exception as exc:  # noqa: BLE001 -- indexing must never take the scheduler down
        log.exception("fingerprint index run failed")
        health.record("index", False, str(exc))
    else:
        health.record("index", True)


def _upgrade_picks() -> None:
    if not maloja.configured():
        return  # switched off
    try:
        problem = upgrades.run_daily()
    except Exception as exc:  # noqa: BLE001 -- a bad refresh must never take the scheduler down
        log.exception("upgrade picks run failed")
        health.record("upgrades", False, str(exc))
    else:
        health.record("upgrades", not problem, problem or "")


def _follow_requests() -> None:
    if not lidarr.configured():
        return
    try:
        upgrade_requests.poll()
    except Exception as exc:  # noqa: BLE001
        log.exception("following FLAC requests failed")
        health.record("requests", False, str(exc))
    else:
        health.record("requests", True)


def _auto_swap() -> None:
    if not integrations.active(integrations.SWAP):
        return
    try:
        result = upgrade_requests.auto_swap()
    except Exception as exc:  # noqa: BLE001
        log.exception("auto swap failed")
        health.record("swap", False, str(exc))
    else:
        # A skipped run says nothing new, so the last real one stays.
        if "skipped" not in result:
            health.record("swap", True, f"{result['swapped']} swapped, {result['held']} held",
                          held=result.get("held_songs", []))


def _empty_trash() -> None:
    try:
        trash.empty_expired()
    except Exception:  # noqa: BLE001
        log.exception("emptying the trash failed")


def _assign_owners() -> None:
    """Navidrome imports a new .m3u when it next scans, as the admin's."""
    try:
        with db.get_conn() as conn:
            slugs = [p.slug for p in db.list_playlists(conn)]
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
    if not (integrations.youtube() and integrations.active(integrations.LISTENBRAINZ)):
        return  # the mixes' new songs come from there
    try:
        daily.run()
        health.record("daily", not daily.last_errors(), daily.last_errors())
    except Exception as exc:  # noqa: BLE001 -- a failed refresh must never take the scheduler down
        log.exception("daily mixes failed")
        health.record("daily", False, str(exc))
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


def _add_sync() -> None:
    _scheduler.add_job(
        _check_due_playlists,
        "interval",
        minutes=settings.scheduler_poll_minutes,
        id="sync_check_poll",
    )


def _add_owners() -> None:
    if accounts.enabled() and settings.media_server.strip().lower() == "navidrome":
        _scheduler.add_job(
            _assign_owners, "interval", minutes=2, id="playlist_owners",
            max_instances=1, coalesce=True,
        )


def _add_trash() -> None:
    _scheduler.add_job(
        _empty_trash, "interval", hours=6, id="empty_trash",
        max_instances=1, coalesce=True, next_run_time=datetime.now(timezone.utc),
    )


def _add_fingerprints() -> None:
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


def _add_upgrade_picks() -> None:
    if integrations.available(integrations.MALOJA):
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


def _add_auto_swap() -> None:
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


def _add_requests() -> None:
    if integrations.available(integrations.LIDARR):
        _scheduler.add_job(
            _follow_requests, "interval", minutes=15, id="flac_requests",
            max_instances=1, coalesce=True,
        )


def _add_daily() -> None:
    if integrations.available(integrations.LISTENBRAINZ):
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


def start() -> BackgroundScheduler:
    global _scheduler
    if _scheduler is not None:
        return _scheduler
    _scheduler = BackgroundScheduler(timezone="UTC")
    for add in (
        _add_sync, _add_owners, _add_trash, _add_fingerprints,
        _add_upgrade_picks, _add_auto_swap, _add_requests, _add_daily,
    ):
        # A wrong setting for one extra must not stop crate, or the others.
        try:
            add()
        except Exception:  # noqa: BLE001
            log.exception("a scheduled job is off because of its settings (%s)", add.__name__.removeprefix("_add_"))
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
