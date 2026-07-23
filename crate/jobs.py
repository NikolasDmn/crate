from __future__ import annotations

from typing import Optional

from . import core, db, events, views


def _summarize(result: core.RunResult) -> str:
    parts = [f"{result.added} new track(s)"]
    if result.skipped:
        parts.append(f"{result.skipped} already had")
    if result.deduped:
        parts.append(f"{result.deduped} deduped")
    if result.failed:
        parts.append(f"{result.failed} failed")
    return ", ".join(parts)


def _progress_reporter(job_id: str, slug: Optional[str] = None):
    def report(current: int, total: int, title: str) -> None:
        message = f"Downloading {current}/{total}: {title}"
        with db.get_conn() as conn:
            db.update_job(
                conn, job_id, status="running", message=message, current=current, total=total
            )
        events.broadcast(
            {
                "type": "job",
                "id": job_id,
                "slug": slug,
                "status": "running",
                "current": current,
                "total": total,
                "message": message,
            }
        )

    return report


def _finish(job_id: str, slug: str, status: str, message: str) -> None:
    with db.get_conn() as conn:
        db.update_job(conn, job_id, status=status, message=message)
        playlist = db.get_playlist_by_slug(conn, slug)
    events.broadcast({"type": "job", "id": job_id, "slug": slug, "status": status, "message": message})
    if playlist is not None:
        events.broadcast({"type": "playlist", **views.playlist_view(playlist)})


def run_pull_job(job_id: str, url: str) -> None:
    """Ad-hoc pull from a pasted url. The playlist (and its slug) aren't
    known until core.pull_playlist resolves them, so this attaches the job
    to its playlist -- and starts broadcasting slug-aware progress -- via
    on_slug_resolved as soon as that happens, rather than only at the very
    end. Without this, a reload mid-download (or a second tab) has no way
    to find the in-flight job for this playlist."""
    with db.get_conn() as conn:
        db.update_job(conn, job_id, status="running")

    resolved_slug: dict[str, Optional[str]] = {"value": None}

    def on_slug_resolved(slug: str) -> None:
        resolved_slug["value"] = slug
        with db.get_conn() as conn:
            db.set_job_slug(conn, job_id, slug)
            playlist = db.get_playlist_by_slug(conn, slug)
        events.broadcast(
            {"type": "job", "id": job_id, "slug": slug, "status": "running", "message": "downloading…"}
        )
        if playlist is not None:
            events.broadcast({"type": "playlist", **views.playlist_view(playlist)})

    def on_progress(current: int, total: int, title: str) -> None:
        _progress_reporter(job_id, resolved_slug["value"])(current, total, title)

    try:
        result = core.pull_playlist(url, on_progress=on_progress, on_slug_resolved=on_slug_resolved)
    except Exception as exc:  # noqa: BLE001
        with db.get_conn() as conn:
            db.update_job(conn, job_id, status="error", message=str(exc))
        events.broadcast({"type": "job", "id": job_id, "slug": None, "status": "error", "message": str(exc)})
        return
    if result.error:
        _finish(job_id, result.slug, "error", result.error)
        return
    _finish(job_id, result.slug, "success", f"{_summarize(result)} added to '{result.title}'")


def run_check_job(job_id: str, slug: str) -> None:
    """Sync check for an already-known playlist -- used by both the API's
    manual "check now" and the scheduler's background sync checks, so
    scheduler activity is just as visible (live progress + a playlist
    update broadcast) as anything the user triggers by hand."""
    with db.get_conn() as conn:
        db.update_job(conn, job_id, status="running")
    events.broadcast({"type": "job", "id": job_id, "slug": slug, "status": "running", "message": ""})
    try:
        result = core.sync_check(slug, on_progress=_progress_reporter(job_id, slug))
    except Exception as exc:  # noqa: BLE001
        with db.get_conn() as conn:
            db.update_job(conn, job_id, status="error", message=str(exc))
        events.broadcast({"type": "job", "id": job_id, "slug": slug, "status": "error", "message": str(exc)})
        return
    _finish(job_id, slug, "error" if result.error else "success", result.error or _summarize(result))
