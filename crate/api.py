from __future__ import annotations

import asyncio
import json
import logging
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import BackgroundTasks, Depends, FastAPI, HTTPException, Request
from fastapi.responses import FileResponse, HTMLResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from fastapi.templating import Jinja2Templates
from pydantic import BaseModel

from . import (
    __version__,
    accounts,
    app_api,
    auth_api,
    core,
    db,
    events,
    fingerprint,
    integrations,
    jobs,
    listen_api,
    m3u,
    media,
    migration,
    reconcile,
    scheduler,
    views,
)
from .config import settings

logging.basicConfig(level=settings.log_level)
log = logging.getLogger(__name__)

WEB_DIR = Path(__file__).parent / "web"


@asynccontextmanager
async def lifespan(app: FastAPI):
    settings.ensure_dirs()
    accounts.check_config()
    db.init_db()
    with db.get_conn() as conn:
        db.fail_interrupted_jobs(conn)
    # Storage migration runs before anything can sync. On failure crate
    # stays up (so the UI can explain itself) but refuses to sync, rather
    # than serving empty playlists off an unmigrated pool and letting the
    # scheduler re-download the whole library.
    try:
        result = migration.run()
        if result["status"] == "migrated":
            log.warning(
                "storage migrated to the v3 pool: %d file(s), ledger at %s. "
                "Jellyfin will re-index these as new items, so play counts and "
                "favourites for them are reset.",
                result["pool_files_written"],
                result["ledger"],
            )
        core.backfill_pool_metadata()
        core.fix_hidden_pool_files()
        m3u.rewrite_missing_bom()
        core.backfill_pool_markers()
        core.adopt_unrecorded_downloads()
    except Exception as exc:  # noqa: BLE001 -- must not take the service down silently
        log.exception("storage migration failed")
        core.set_migration_error(str(exc))
    events.bind_loop(asyncio.get_running_loop())
    scheduler.start()
    yield
    scheduler.shutdown()


app = FastAPI(title="crate", lifespan=lifespan)
app.mount("/static", StaticFiles(directory=WEB_DIR / "static"), name="static")
templates = Jinja2Templates(directory=WEB_DIR / "templates")
app.include_router(listen_api.router)
app.include_router(auth_api.router)
app.include_router(app_api.router)
app.add_middleware(accounts.AccountsMiddleware)


class SubmitUrl(BaseModel):
    url: str


class SyncToggle(BaseModel):
    enabled: bool


class IntervalUpdate(BaseModel):
    hours: float | None = None


class ReconcileApply(BaseModel):
    plan_token: str
    video_ids: list[str]


@app.get("/classic", response_class=HTMLResponse)
def index(request: Request):
    with db.get_conn() as conn:
        playlists = db.list_playlists(conn, accounts.viewer(request).owner)
    return templates.TemplateResponse(
        request,
        "index.html",
        {
            "playlists": [views.playlist_view(p) for p in playlists],
            # Cache-bust CSS/JS per release, so an upgrade doesn't leave
            # browsers running the previous version's assets against the
            # new markup.
            "version": __version__,
            "admin": accounts.viewer(request).admin,
            "youtube": integrations.youtube(),
        },
    )


def _may_see(who: accounts.Viewer, event: dict) -> bool:
    """Events name playlists and songs, so each listener gets only theirs."""
    if who.owner is None:
        return True
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, event.get("slug") or "")
        if playlist is not None:
            return who.owns(playlist.owner)
        job = db.get_job(conn, event.get("job_id") or event.get("id") or "")
    return job is not None and who.owns(job["owner"])


@app.get("/events")
async def event_stream(request: Request):
    """Server-sent events: job progress + playlist updates, so background
    scheduler activity is visible live and a page reload mid-download can
    resume showing progress instead of the deck just vanishing."""
    who = accounts.viewer(request)
    queue = events.subscribe()

    async def gen():
        try:
            while True:
                if await request.is_disconnected():
                    break
                try:
                    event = await asyncio.wait_for(queue.get(), timeout=15)
                    if _may_see(who, event):
                        yield f"data: {json.dumps(event)}\n\n"
                except asyncio.TimeoutError:
                    yield ": keepalive\n\n"
        finally:
            events.unsubscribe(queue)

    return StreamingResponse(gen(), media_type="text/event-stream")


_YOUTUBE = [Depends(integrations.require_youtube)]


@app.post("/jobs", dependencies=_YOUTUBE)
def submit_job(payload: SubmitUrl, request: Request, background_tasks: BackgroundTasks):
    owner = accounts.viewer(request).new_owner
    with db.get_conn() as conn:
        job_id = db.create_job(conn, url=payload.url, owner=owner)
    background_tasks.add_task(jobs.run_pull_job, job_id, payload.url, owner)
    return {"id": job_id}


@app.get("/jobs/{job_id}")
def get_job(job_id: str, request: Request):
    with db.get_conn() as conn:
        job = db.get_job(conn, job_id)
    if job is None or not accounts.viewer(request).owns(job["owner"]):
        raise HTTPException(404, "job not found")
    return job


@app.get("/playlists")
def list_playlists(request: Request):
    with db.get_conn() as conn:
        playlists = db.list_playlists(conn, accounts.viewer(request).owner)
    return [views.playlist_view(p) for p in playlists]


@app.post("/playlists/{slug}/interval")
def set_interval(slug: str, payload: IntervalUpdate, request: Request):
    with db.get_conn() as conn:
        accounts.own_playlist(conn, accounts.viewer(request), slug)
        db.set_interval(conn, slug, payload.hours)
    return {"slug": slug, "interval_hours": payload.hours}


@app.get("/playlists/{slug}/runs")
def playlist_runs(slug: str, request: Request, limit: int = 20):
    with db.get_conn() as conn:
        accounts.own_playlist(conn, accounts.viewer(request), slug)
        return db.recent_runs(conn, slug, limit=limit)


@app.delete("/playlists/{slug}")
def delete_playlist(slug: str, request: Request, purge: bool = False):
    with db.get_conn() as conn:
        accounts.own_playlist(conn, accounts.viewer(request), slug)
    if purge:
        accounts.require_admin(request)
    try:
        core.remove_playlist(slug, purge=purge)
    except ValueError:
        raise HTTPException(404, "playlist not found")
    return {"slug": slug, "purged": purge}


@app.get("/playlists/{slug}/cover")
def playlist_cover(slug: str, request: Request):
    with db.get_conn() as conn:
        accounts.own_playlist(conn, accounts.viewer(request), slug)
    path = views.cover_path(slug)
    if path is None:
        raise HTTPException(404, "no cover art for this playlist")
    return FileResponse(path)


@app.post("/playlists/{slug}/sync", dependencies=_YOUTUBE)
def set_sync(slug: str, payload: SyncToggle, request: Request):
    with db.get_conn() as conn:
        playlist = accounts.own_playlist(conn, accounts.viewer(request), slug)
        if playlist.local and payload.enabled:
            raise HTTPException(409, "this playlist has no YouTube source to sync")
        db.set_synced(conn, slug, payload.enabled)
    return {"slug": slug, "synced": payload.enabled}


@app.post("/playlists/{slug}/check", dependencies=_YOUTUBE)
def check_now(slug: str, request: Request, background_tasks: BackgroundTasks):
    with db.get_conn() as conn:
        playlist = accounts.own_playlist(conn, accounts.viewer(request), slug)
        if playlist.local:
            raise HTTPException(409, "this playlist has no YouTube source to check")
        job_id = db.create_job(conn, slug=slug, owner=playlist.owner)
    background_tasks.add_task(jobs.run_check_job, job_id, slug)
    return {"id": job_id}


# Reconcile, fingerprinting and scans work on the shared library: admins only.
_ADMIN = [Depends(accounts.require_admin)]


def _hide_others(report: dict, who: accounts.Viewer) -> dict:
    """Reconcile reports which playlists use a song. Don't name other people's."""
    if who.owner is None:
        return report
    with db.get_conn() as conn:
        mine = {p.slug for p in db.list_playlists(conn, who.owner)}

    def clean(value):
        if isinstance(value, dict):
            return {
                k: [s for s in v if s in mine] if k == "playlists" else clean(v)
                for k, v in value.items()
            }
        return [clean(v) for v in value] if isinstance(value, list) else value

    return clean(report)


@app.get("/reconcile/preview", dependencies=_ADMIN)
def reconcile_preview(request: Request):
    """What could be reclaimed. Mutates nothing the user can see."""
    return _hide_others(reconcile.preview(), accounts.viewer(request))


@app.post("/reconcile/apply", dependencies=_ADMIN)
def reconcile_apply(payload: ReconcileApply, request: Request):
    """Apply selected proposals. Deliberately reachable only from an
    explicit user action -- never the scheduler, never a sync."""
    try:
        result = reconcile.apply(payload.plan_token, payload.video_ids)
    except ValueError as exc:
        raise HTTPException(409, str(exc))
    return _hide_others(result, accounts.viewer(request))


@app.get("/fingerprint/status")
def fingerprint_status():
    """Progress of the library fingerprint index."""
    status = fingerprint.index_status()
    # Open without sign-in, and an error message can name files.
    if accounts.enabled() and status["last_error"]:
        status["last_error"] = "see the crate log"
    return status


@app.post("/fingerprint/index", dependencies=_ADMIN)
def fingerprint_index(background_tasks: BackgroundTasks):
    """Look for new library songs to fingerprint now, instead of waiting
    for the next scheduled pass. A no-op if a pass is already running."""
    background_tasks.add_task(fingerprint.index_library)
    return {"status": "started"}


@app.post("/jellyfin/scan", dependencies=_ADMIN)
def manual_scan():
    """Trigger a Jellyfin library scan."""
    media.trigger_scan()
    return {"status": "triggered"}


@app.get("/health")
def health():
    return {"status": "ok", "version": __version__}
