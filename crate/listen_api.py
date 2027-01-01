"""HTTP surface of crate's web page, which looks after playlists (see listen.py).
Music is played in the app. What the page calls is under /listen/api. Sign-in is handled in
front of every route (accounts.py); routes naming a playlist check its owner."""

from __future__ import annotations

import hashlib
import logging
import re
from pathlib import Path
from urllib.parse import quote

import segno
from fastapi import APIRouter, BackgroundTasks, Depends, HTTPException, Request
from fastapi.responses import (
    FileResponse,
    HTMLResponse,
    RedirectResponse,
    Response,
)
from pydantic import BaseModel

from . import __version__, accounts, audiofile, db, devices, health, integrations, listen, maloja, media, trash, upgrade_actions, upgrades, ytmusic
from .config import settings

log = logging.getLogger(__name__)
router = APIRouter()

WEB_DIR = Path(__file__).parent / "web"
# Ids are opaque to crate. Only keep out anything that could change a URL path.
_ITEM_ID = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
_ALBUM_REF = re.compile(r"^(lib|jf|yt):[A-Za-z0-9_-]{1,128}$")


class NewPlaylist(BaseModel):
    title: str


class AddBody(BaseModel):
    # Exactly one: a song the music server has, or a YouTube video to fetch.
    item_id: str | None = None
    video_id: str | None = None
    # The video's name as the page showed it, for the Activity list.
    title: str | None = None


_asset_cache: dict = {"key": None, "version": __version__}


def asset_version() -> str:
    """A fingerprint of the page's CSS and JS, for the ?v= on their URLs.
    The release number alone is not enough: it stays the same across fixes,
    so a phone kept the old stylesheet next to new markup and showed a
    broken bottom bar."""
    files = [WEB_DIR / "static" / "listen" / n for n in ("app.js", "style.css")]
    key = tuple(f.stat().st_mtime_ns for f in files)
    if _asset_cache["key"] != key:
        digest = hashlib.sha1()
        for f in files:
            digest.update(f.read_bytes())
        _asset_cache.update(key=key, version=f"{__version__}-{digest.hexdigest()[:8]}")
    return _asset_cache["version"]


@router.get("/", response_class=HTMLResponse)
def page(request: Request):
    from .api import templates

    return templates.TemplateResponse(
        request, "listen.html", {"version": asset_version()}, headers={"Cache-Control": "no-cache"}
    )


@router.get("/listen")
def old_address():
    # The page used to live here; bookmarks and the installed app still point at it.
    return RedirectResponse("/", status_code=308)


@router.get("/listen-sw.js")
def service_worker():
    # Only for browsers that still have the page's old worker: this one removes it.
    return FileResponse(
        WEB_DIR / "static" / "listen" / "sw.js",
        media_type="text/javascript",
        headers={"Cache-Control": "no-cache"},
    )


@router.get("/listen/manifest.webmanifest")
def manifest():
    return FileResponse(
        WEB_DIR / "static" / "listen" / "manifest.json", media_type="application/manifest+json"
    )


@router.get("/listen/api/search")
def search(q: str = ""):
    term = q.strip()
    if len(term) < 2:
        return {"songs": [], "albums": [], "artists": [], "unavailable": []}
    return listen.search(term)


@router.get("/listen/api/album/{ref}")
def album(ref: str):
    # The id ends up in a server URL: nothing that could change the path.
    if not _ALBUM_REF.match(ref):
        raise HTTPException(404, "unknown album")
    if ref.startswith("yt:"):
        integrations.require_youtube()
    try:
        return listen.album(ref)
    except ValueError:
        raise HTTPException(404, "unknown album")
    except (media.LookupFailed, ytmusic.SearchFailed):
        raise HTTPException(502, "couldn't load that album")


def _own(request: Request, slug: str) -> db.Playlist:
    with db.get_conn() as conn:
        return accounts.own_playlist(conn, accounts.viewer(request), slug)


@router.get("/listen/api/playlists")
def playlists(request: Request):
    return listen.list_playlists(accounts.viewer(request).owner)


@router.post("/listen/api/playlists")
def new_playlist(body: NewPlaylist, request: Request):
    try:
        return listen.create_playlist(body.title, accounts.viewer(request).new_owner)
    except listen.AddError as exc:
        raise HTTPException(400, str(exc))


@router.get("/listen/api/playlists/{slug}/tracks")
def playlist_tracks(slug: str, request: Request):
    _own(request, slug)
    try:
        return listen.playlist_tracks(slug)
    except KeyError:
        raise HTTPException(404, "playlist not found")


@router.post("/listen/api/playlists/{slug}/add")
def add(slug: str, body: AddBody, request: Request, background_tasks: BackgroundTasks):
    owner = _own(request, slug).owner
    if bool(body.item_id) == bool(body.video_id):
        raise HTTPException(400, "send either item_id or video_id")

    if body.item_id:
        if not _ITEM_ID.match(body.item_id):
            raise HTTPException(400, "bad item id")
        try:
            return listen.add_library_item(slug, body.item_id)
        except listen.AddError as exc:
            raise HTTPException(502, str(exc))

    integrations.require_youtube()
    if not listen.VIDEO_ID_RE.match(body.video_id or ""):
        raise HTTPException(400, "bad video id")
    with db.get_conn() as conn:
        # A second tap while the first is still working joins it.
        job = db.active_add_job(conn, slug, body.video_id)
        job_id = job["id"] if job else db.create_job(
            conn, url=f"{db.ADD_JOB_PREFIX}{body.video_id}", slug=slug, owner=owner,
            title=(body.title or "")[:300] or None,
        )
    if not job:
        background_tasks.add_task(listen.run_add_job, job_id, slug, body.video_id)
    return Response(
        content=f'{{"status":"queued","job_id":"{job_id}"}}',
        media_type="application/json",
        status_code=202,
    )


@router.post("/listen/api/playlists/{slug}/remove")
def remove(slug: str, body: AddBody, request: Request):
    _own(request, slug)
    if bool(body.item_id) == bool(body.video_id):
        raise HTTPException(400, "send either item_id or video_id")
    try:
        listen.remove_song(slug, video_id=body.video_id, item_id=body.item_id)
    except listen.AddError as exc:
        raise HTTPException(409, str(exc))
    return {"status": "removed"}


_ADMIN = [Depends(accounts.require_admin)]


@router.get("/listen/api/jobs", dependencies=_ADMIN)
def scheduled_jobs():
    """How the scheduled jobs went, and the songs the last swap left alone."""
    return health.overview()


@router.get("/listen/api/trash", dependencies=_ADMIN)
def trash_list():
    """Swapped and pruned songs that can still be brought back."""
    return trash.entries()


@router.post("/listen/api/trash/{entry_id}/restore", dependencies=_ADMIN)
def trash_restore(entry_id: int):
    try:
        return {"playlists": trash.restore(entry_id)}
    except trash.RestoreFailed as exc:
        raise HTTPException(409, str(exc))


@router.get("/listen/api/upgrades", dependencies=_ADMIN)
def upgrade_picks():
    """Songs you play a lot that are only MP3 here (the daily picks card)."""
    return upgrades.overview()


@router.post("/listen/api/upgrades/refresh", dependencies=_ADMIN)
def upgrade_refresh():
    try:
        upgrades.refresh()
    except maloja.MalojaError as exc:
        raise HTTPException(502, str(exc))
    return upgrades.overview()


@router.post("/listen/api/upgrades/{video_id}/snooze", dependencies=_ADMIN)
def upgrade_snooze(video_id: str):
    return upgrade_actions.decide(upgrades.snooze, video_id)


@router.post("/listen/api/upgrades/{video_id}/ignore", dependencies=_ADMIN)
def upgrade_ignore(video_id: str):
    return upgrade_actions.decide(upgrades.ignore, video_id)


@router.post("/listen/api/upgrades/{video_id}/restore", dependencies=_ADMIN)
def upgrade_restore(video_id: str):
    return upgrade_actions.decide(upgrades.restore, video_id)


@router.post("/listen/api/upgrades/{video_id}/get", dependencies=_ADMIN)
def upgrade_get(video_id: str, background_tasks: BackgroundTasks):
    """Get FLAC: ask Lidarr for the song's album. The lookup runs in the
    background; the page follows the song's status."""
    return upgrade_actions.get(video_id, background_tasks)


@router.post("/listen/api/upgrades/{video_id}/confirm", dependencies=_ADMIN)
def upgrade_confirm(video_id: str, body: upgrade_actions.Confirm, background_tasks: BackgroundTasks):
    return upgrade_actions.confirm(video_id, body.accept, background_tasks)


@router.post("/listen/api/upgrades/{video_id}/retry", dependencies=_ADMIN)
def upgrade_retry(video_id: str):
    return upgrade_actions.retry(video_id)


@router.get("/listen/api/adds")
def adds(request: Request):
    """Recent add jobs, so a reload still shows what's downloading."""
    who = accounts.viewer(request)
    with db.get_conn() as conn:
        return [
            listen.job_view(j, db.song_title(conn, j["url"][len(db.ADD_JOB_PREFIX):]))
            for j in db.recent_add_jobs(conn, owner=who.owner)
        ]


@router.get("/listen/api/art/{item_id}")
def art(item_id: str):
    """A cover from the music server, which a browser can't reach by itself."""
    if not _ITEM_ID.match(item_id):
        raise HTTPException(400, "bad item id")
    try:
        found = media.picture(item_id)
    except media.LookupFailed as exc:
        log.warning("listen: music server unreachable for %s: %s", item_id, exc)
        raise HTTPException(502, "The music server isn't reachable")
    if found is None:
        raise HTTPException(404, "not available")
    return Response(found[0], media_type=found[1], headers={"Cache-Control": "public, max-age=86400"})


@router.get("/listen/api/cover/{video_id}")
def pool_cover(video_id: str):
    if not listen.VIDEO_ID_RE.match(video_id):
        raise HTTPException(400, "bad video id")
    path = listen.pool_path(video_id)
    if path is None:
        raise HTTPException(404, "not in the pool")
    try:
        cover = audiofile.cover(path)
    except Exception:  # noqa: BLE001 -- no tags means no cover
        cover = None
    if cover is None:
        raise HTTPException(404, "no cover")
    return Response(cover[0], media_type=cover[1], headers={"Cache-Control": "public, max-age=86400"})


# --- phones and switches ---------------------------------------------------------


def _public_address(request: Request) -> str:
    """Where this browser reached crate, for the phone to use."""
    if settings.public_url.strip():
        return settings.public_url.strip().rstrip("/")
    scheme = request.headers.get("x-forwarded-proto", request.url.scheme).split(",")[0].strip()
    host = request.headers.get("x-forwarded-host", request.headers.get("host", "")).split(",")[0].strip()
    return f"{scheme if scheme in ('http', 'https') else 'https'}://{host}"


@router.get("/listen/api/devices")
def device_list(request: Request):
    return [
        {"id": d.id, "name": d.name, "at": d.created_at, "seen": d.seen_at}
        for d in devices.of(accounts.viewer(request))
    ]


@router.post("/listen/api/devices/code")
def device_code(request: Request):
    """A one-time code, and the same as a link and a QR picture for the app."""
    code = devices.new_code(accounts.viewer(request))
    address = _public_address(request)
    link = f"crate://connect?server={quote(address, safe='')}&code={code}"
    picture = segno.make(link, error="m").svg_data_uri(scale=6, border=3, dark="#000", light="#fff")
    return {"code": code, "address": address, "link": link, "qr": picture, "seconds": devices.CODE_SECONDS}


@router.delete("/listen/api/devices/{device_id}")
def device_forget(device_id: int, request: Request):
    if not devices.forget(accounts.viewer(request), device_id):
        raise HTTPException(404, "no such phone")
    return {"status": "forgotten"}


class Switch(BaseModel):
    on: bool


@router.get("/listen/api/integrations")
def integration_list():
    return integrations.overview()


@router.post("/listen/api/integrations/{name}", dependencies=_ADMIN)
def switch_integration(name: str, body: Switch):
    if not integrations.known(name):
        raise HTTPException(404, "no such extra")
    integrations.switch(name, body.on)
    return integration_list()
