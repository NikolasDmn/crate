from __future__ import annotations

from datetime import datetime, timezone
from pathlib import Path

from . import db
from .config import settings


def humanize(iso_ts: str | None) -> str:
    if not iso_ts:
        return "never checked"
    then = datetime.fromisoformat(iso_ts)
    delta = datetime.now(timezone.utc) - then
    seconds = delta.total_seconds()
    if seconds < 60:
        return "just now"
    if seconds < 3600:
        return f"{int(seconds // 60)}m ago"
    if seconds < 86400:
        return f"{int(seconds // 3600)}h ago"
    if seconds < 30 * 86400:
        return f"{int(seconds // 86400)}d ago"
    return then.strftime("%d %b %Y")


def cover_path(slug: str) -> Path | None:
    for ext in ("jpg", "jpeg", "png"):
        path = settings.playlist_dir(slug) / f"cover.{ext}"
        if path.exists():
            return path
    return None


def playlist_view(p: db.Playlist) -> dict:
    track_count = len(list(settings.playlist_dir(p.slug).glob("*.mp3")))
    with db.get_conn() as conn:
        run = db.last_run(conn, p.slug)
        active_job = db.latest_active_job(conn, p.slug)
    return {
        "slug": p.slug,
        "title": p.title,
        "url": p.url,
        "synced": p.synced,
        "last_checked": humanize(p.last_checked),
        "last_checked_iso": p.last_checked,
        "track_count": track_count,
        "last_run": run,
        "has_cover": cover_path(p.slug) is not None,
        "interval_hours": p.interval_hours,
        "active_job": active_job,
        "created_at": p.created_at,
    }
