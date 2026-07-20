from __future__ import annotations

import logging
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from pathlib import Path

from fastapi import BackgroundTasks, FastAPI, HTTPException, Request
from fastapi.responses import HTMLResponse
from fastapi.staticfiles import StaticFiles
from fastapi.templating import Jinja2Templates
from pydantic import BaseModel

from . import core, db, jellyfin, scheduler
from .config import settings

logging.basicConfig(level=settings.log_level)
log = logging.getLogger(__name__)

WEB_DIR = Path(__file__).parent / "web"


@asynccontextmanager
async def lifespan(app: FastAPI):
    settings.ensure_dirs()
    db.init_db()
    scheduler.start()
    yield
    scheduler.shutdown()


app = FastAPI(title="crate", lifespan=lifespan)
app.mount("/static", StaticFiles(directory=WEB_DIR / "static"), name="static")
templates = Jinja2Templates(directory=WEB_DIR / "templates")


class SubmitUrl(BaseModel):
    url: str


class SyncToggle(BaseModel):
    enabled: bool


def _progress_reporter(job_id: str):
    def report(current: int, total: int, title: str) -> None:
        with db.get_conn() as conn:
            db.update_job(
                conn,
                job_id,
                status="running",
                message=f"Downloading {current}/{total}: {title}",
                current=current,
                total=total,
            )

    return report


def _run_pull_job(job_id: str, url: str) -> None:
    with db.get_conn() as conn:
        db.update_job(conn, job_id, status="running")
    try:
        result = core.pull_playlist(url, on_progress=_progress_reporter(job_id))
    except Exception as exc:  # noqa: BLE001
        with db.get_conn() as conn:
            db.update_job(conn, job_id, status="error", message=str(exc))
        return
    if result.error:
        with db.get_conn() as conn:
            db.update_job(conn, job_id, status="error", message=result.error)
        return
    with db.get_conn() as conn:
        db.update_job(
            conn,
            job_id,
            status="success",
            message=f"{result.added} new track(s) added to '{result.title}'",
        )


def _run_check_job(job_id: str, slug: str) -> None:
    with db.get_conn() as conn:
        db.update_job(conn, job_id, status="running")
    try:
        result = core.sync_check(slug, on_progress=_progress_reporter(job_id))
    except Exception as exc:  # noqa: BLE001
        with db.get_conn() as conn:
            db.update_job(conn, job_id, status="error", message=str(exc))
        return
    with db.get_conn() as conn:
        db.update_job(
            conn,
            job_id,
            status="error" if result.error else "success",
            message=result.error or f"{result.added} new track(s)",
        )


def _humanize(iso_ts: str | None) -> str:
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


def _playlist_view(p: db.Playlist) -> dict:
    track_count = len(list(settings.playlist_dir(p.slug).glob("*.mp3")))
    with db.get_conn() as conn:
        run = db.last_run(conn, p.slug)
    return {
        "slug": p.slug,
        "title": p.title,
        "url": p.url,
        "synced": p.synced,
        "last_checked": _humanize(p.last_checked),
        "track_count": track_count,
        "last_run": run,
    }


@app.get("/", response_class=HTMLResponse)
def index(request: Request):
    with db.get_conn() as conn:
        playlists = db.list_playlists(conn)
    return templates.TemplateResponse(
        request, "index.html", {"playlists": [_playlist_view(p) for p in playlists]}
    )


@app.post("/jobs")
def submit_job(payload: SubmitUrl, background_tasks: BackgroundTasks):
    with db.get_conn() as conn:
        job_id = db.create_job(conn, url=payload.url)
    background_tasks.add_task(_run_pull_job, job_id, payload.url)
    return {"id": job_id}


@app.get("/jobs/{job_id}")
def get_job(job_id: str):
    with db.get_conn() as conn:
        job = db.get_job(conn, job_id)
    if job is None:
        raise HTTPException(404, "job not found")
    return job


@app.get("/playlists")
def list_playlists():
    with db.get_conn() as conn:
        playlists = db.list_playlists(conn)
    return [_playlist_view(p) for p in playlists]


@app.post("/playlists/{slug}/sync")
def set_sync(slug: str, payload: SyncToggle):
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
        if playlist is None:
            raise HTTPException(404, "playlist not found")
        db.set_synced(conn, slug, payload.enabled)
    return {"slug": slug, "synced": payload.enabled}


@app.post("/playlists/{slug}/check")
def check_now(slug: str, background_tasks: BackgroundTasks):
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
        if playlist is None:
            raise HTTPException(404, "playlist not found")
        job_id = db.create_job(conn, slug=slug)
    background_tasks.add_task(_run_check_job, job_id, slug)
    return {"id": job_id}


@app.post("/jellyfin/scan")
def manual_scan():
    jellyfin.trigger_scan()
    return {"status": "triggered"}


@app.get("/health")
def health():
    return {"status": "ok"}
