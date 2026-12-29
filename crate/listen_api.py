"""HTTP surface of the listen page (see listen.py). The page itself lives at
/listen; everything it calls is under /listen/api. Sign-in is handled in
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
    StreamingResponse,
)
from mutagen.id3 import ID3
from pydantic import BaseModel

from . import __version__, accounts, db, devices, downloader, health, integrations, listen, maloja, media, trash, upgrade_requests, upgrades, ytmusic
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
    # Served from the root (not /static/) so its scope can cover /listen.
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


@router.get("/listen/api/playlists/{slug}/recommendations", dependencies=[Depends(integrations.require_youtube)])
def recommendations(slug: str, request: Request, refresh: bool = False):
    _own(request, slug)
    try:
        return listen.recommend(slug, refresh)
    except KeyError:
        raise HTTPException(404, "playlist not found")
    except listen.AddError as exc:
        raise HTTPException(502, str(exc))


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


def _decide(action, video_id: str):
    if not listen.VIDEO_ID_RE.match(video_id):
        raise HTTPException(400, "bad video id")
    try:
        action(video_id)
    except upgrades.UnknownSong:
        raise HTTPException(404, "not an upgrade candidate")
    except upgrades.Busy as exc:
        raise HTTPException(409, str(exc))
    return upgrades.overview()


@router.post("/listen/api/upgrades/{video_id}/snooze", dependencies=_ADMIN)
def upgrade_snooze(video_id: str):
    return _decide(upgrades.snooze, video_id)


@router.post("/listen/api/upgrades/{video_id}/ignore", dependencies=_ADMIN)
def upgrade_ignore(video_id: str):
    return _decide(upgrades.ignore, video_id)


@router.post("/listen/api/upgrades/{video_id}/restore", dependencies=_ADMIN)
def upgrade_restore(video_id: str):
    return _decide(upgrades.restore, video_id)


class Confirm(BaseModel):
    accept: bool


def _request_action(video_id: str, action):
    if not listen.VIDEO_ID_RE.match(video_id):
        raise HTTPException(400, "bad video id")
    try:
        action()
    except upgrades.UnknownSong:
        raise HTTPException(404, "not an upgrade candidate")
    except upgrade_requests.RequestRefused as exc:
        raise HTTPException(409, str(exc))


@router.post("/listen/api/upgrades/{video_id}/get", dependencies=_ADMIN)
def upgrade_get(video_id: str, background_tasks: BackgroundTasks):
    """Get FLAC: ask Lidarr for the song's album. The lookup runs in the
    background; the page follows the song's status."""
    _request_action(video_id, lambda: upgrade_requests.start(video_id))
    background_tasks.add_task(upgrade_requests.run, video_id)
    return upgrades.overview()


@router.post("/listen/api/upgrades/{video_id}/confirm", dependencies=_ADMIN)
def upgrade_confirm(video_id: str, body: Confirm, background_tasks: BackgroundTasks):
    _request_action(video_id, lambda: upgrade_requests.confirm(video_id, body.accept))
    if body.accept:
        background_tasks.add_task(upgrade_requests.run, video_id, confirmed=True)
    return upgrades.overview()


@router.post("/listen/api/upgrades/{video_id}/retry", dependencies=_ADMIN)
def upgrade_retry(video_id: str):
    _request_action(video_id, lambda: upgrade_requests.retry(video_id))
    return upgrades.overview()


@router.get("/listen/api/adds")
def adds(request: Request):
    """Recent add jobs, so a reload still shows what's downloading."""
    who = accounts.viewer(request)
    with db.get_conn() as conn:
        return [
            listen.job_view(j, db.song_title(conn, j["url"][len(db.ADD_JOB_PREFIX):]))
            for j in db.recent_add_jobs(conn, owner=who.owner)
        ]


async def _proxy(request: Request, opener, item_id: str, *, cache: str | None = None):
    try:
        resp, client = await opener(item_id, request.headers.get("range"))
    except media.LookupFailed as exc:
        log.warning("listen: music server unreachable for %s: %s", item_id, exc)
        raise HTTPException(502, "The music server isn't reachable")

    async def close():
        await resp.aclose()
        await client.aclose()

    async def body():
        # Closing in finally: a listener who skips on mid-song drops the
        # connection, and the upstream one must not be left open.
        try:
            async for chunk in resp.aiter_raw():
                yield chunk
        finally:
            await close()

    if resp.status_code >= 400:
        log.warning("listen: Jellyfin answered %s for %s", resp.status_code, item_id)
        await close()
        raise HTTPException(404 if resp.status_code == 404 else 502, "not available")
    headers = {
        h: resp.headers[h]
        for h in ("content-length", "content-range", "accept-ranges", "etag")
        if h in resp.headers
    }
    if cache:
        headers["cache-control"] = cache
    return StreamingResponse(
        body(),
        status_code=resp.status_code,
        media_type=resp.headers.get("content-type"),
        headers=headers,
    )


@router.get("/listen/api/stream/{item_id}")
async def stream(item_id: str, request: Request):
    if not _ITEM_ID.match(item_id):
        raise HTTPException(400, "bad item id")
    return await _proxy(request, media.open_stream, item_id)


@router.get("/listen/api/art/{item_id}")
async def art(item_id: str, request: Request):
    if not _ITEM_ID.match(item_id):
        raise HTTPException(400, "bad item id")
    return await _proxy(request, media.open_art, item_id, cache="public, max-age=86400")


def _pool_path(video_id: str) -> Path:
    if not listen.VIDEO_ID_RE.match(video_id):
        raise HTTPException(400, "bad video id")
    with db.get_conn() as conn:
        row = db.get_pool_track(conn, video_id)
    path = Path(row["path"]) if row else None
    if path is None or not path.exists():
        raise HTTPException(404, "not in the pool")
    return path


_AUDIO_TYPES = {".wav": "audio/wav", ".m4a": "audio/mp4", ".mp4": "audio/mp4", ".webm": "audio/webm",
                ".opus": "audio/ogg", ".ogg": "audio/ogg", ".mp3": "audio/mpeg"}


@router.post("/listen/api/fetch/{video_id}", dependencies=[Depends(integrations.require_youtube)])
def fetch(video_id: str):
    """Start making a YouTube song playable (or join a fetch already running)."""
    try:
        return listen.start_fetch(video_id)
    except listen.AddError as exc:
        raise HTTPException(400, str(exc))


@router.get("/listen/api/fetch/{video_id}", dependencies=[Depends(integrations.require_youtube)])
def fetch_status(video_id: str):
    """Where a fetch stands: idle, fetching, ready (with `src`) or error."""
    try:
        return listen.fetch_status(video_id)
    except listen.AddError as exc:
        raise HTTPException(400, str(exc))


@router.get("/listen/api/cached/{video_id}")
def cached(video_id: str):
    if not listen.VIDEO_ID_RE.match(video_id):
        raise HTTPException(400, "bad video id")
    path = downloader.cached_audio(video_id)
    if path is None:
        raise HTTPException(404, "not fetched yet")
    return FileResponse(path, media_type=_AUDIO_TYPES.get(path.suffix, "application/octet-stream"))


@router.get("/listen/api/file/{video_id}")
def pool_file(video_id: str):
    return FileResponse(_pool_path(video_id), media_type="audio/mpeg")


@router.get("/listen/api/cover/{video_id}")
def pool_cover(video_id: str):
    path = _pool_path(video_id)
    try:
        apics = ID3(path).getall("APIC")
    except Exception:  # noqa: BLE001 -- no tags means no cover
        apics = []
    if not apics:
        raise HTTPException(404, "no cover")
    return Response(
        apics[0].data,
        media_type=apics[0].mime or "image/jpeg",
        headers={"Cache-Control": "public, max-age=86400"},
    )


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
    return {"youtube": integrations.youtube()}


@router.post("/listen/api/integrations/youtube", dependencies=_ADMIN)
def switch_youtube(body: Switch):
    integrations.switch(integrations.YOUTUBE, body.on)
    return integration_list()
