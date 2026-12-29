"""What the phone app may ask of crate. Everything is under /app/api.

A reverse proxy that guards crate with its own login page has to let /app/api
through, so nothing here trusts the proxy: each request carries the phone's
own key (see devices.py). The one open route is /app/api/pair.
"""

from __future__ import annotations

import logging

from fastapi import APIRouter, BackgroundTasks, Depends, HTTPException, Request
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field

from . import __version__, accounts, auth_api, devices, downloader, integrations, keep, listen, listen_api, maloja, upgrades

log = logging.getLogger(__name__)
router = APIRouter(prefix="/app/api")


def _key(request: Request) -> str:
    scheme, _, key = request.headers.get("authorization", "").partition(" ")
    return key.strip() if scheme.lower() == "bearer" else ""


def phone(request: Request) -> accounts.Viewer:
    key = _key(request)
    who = devices.viewer(key) if key else None
    if who is None:
        raise HTTPException(401, "This phone isn't connected to crate any more.")
    return who


class Pair(BaseModel):
    code: str = Field(max_length=40)
    name: str = Field("", max_length=200)


@router.post("/pair")
def pair(body: Pair, request: Request):
    if not auth_api.take_try((auth_api.address(request), "phone code")):
        raise HTTPException(429, "Too many tries. Wait ten minutes.")
    key = devices.pair(body.code, body.name)
    if key is None:
        raise HTTPException(403, "That code is wrong or has run out. Make a new one in crate.")
    return {"key": key}


@router.get("/about")
def about(who: accounts.Viewer = Depends(phone)):
    """What this crate offers, so the app shows nothing that is switched off."""
    return {"version": __version__, "name": who.name, "youtube": integrations.youtube(), "upgrades": _sees_upgrades(who)}


def _sees_upgrades(who: accounts.Viewer) -> bool:
    return who.admin and maloja.configured()


@router.delete("/device")
def leave(request: Request, who: accounts.Viewer = Depends(phone)):
    devices.forget_key(_key(request))
    return {"status": "forgotten"}


_YOUTUBE = [Depends(phone), Depends(integrations.require_youtube)]


def _video(video_id: str) -> str:
    if not listen.VIDEO_ID_RE.match(video_id):
        raise HTTPException(400, "bad video id")
    return video_id


@router.get("/youtube/search", dependencies=_YOUTUBE)
def youtube_search(q: str = ""):
    """Songs on YouTube Music that the library doesn't have."""
    term = q.strip()
    if len(term) < 2:
        return {"songs": []}
    try:
        return {"songs": listen.youtube_songs(term)}
    except listen.AddError as exc:
        raise HTTPException(502, str(exc))


@router.post("/youtube/{video_id}/fetch", dependencies=_YOUTUBE)
def youtube_fetch(video_id: str):
    """Make a song playable. Ask again until it says ready."""
    state = listen.start_fetch(_video(video_id))
    return {k: v for k, v in state.items() if k != "src"}


@router.get("/youtube/{video_id}/audio", dependencies=_YOUTUBE)
def youtube_audio(video_id: str):
    cached = downloader.cached_audio(_video(video_id))
    path = cached or listen_api._pool_path(video_id)
    return FileResponse(path, media_type=listen_api._AUDIO_TYPES.get(path.suffix, "application/octet-stream"))


class Keep(BaseModel):
    title: str = Field("", max_length=300)
    artist: str = Field("", max_length=300)


@router.post("/youtube/{video_id}/keep", dependencies=_YOUTUBE)
def youtube_keep(video_id: str, body: Keep, background_tasks: BackgroundTasks):
    """Put a song in the library. The answer has `item_id`, the song's id on the
    music server, once the server has it. Ask again until then."""
    state = keep.state(_video(video_id), body.title, body.artist)
    if state["status"] == "idle":
        state = keep.begin(video_id)
        if state["status"] == "started":
            background_tasks.add_task(keep.run, video_id)
            state = {"status": "downloading"}
    return state


# --- FLAC upgrades: songs played a lot that are only from YouTube ---


def upgrader(who: accounts.Viewer = Depends(phone)) -> None:
    if not _sees_upgrades(who):
        raise HTTPException(404, "FLAC upgrades are switched off")


_UPGRADES = [Depends(upgrader)]


def _upgrades(view: dict) -> dict:
    def song(u: dict) -> dict:
        return {**{k: u[k] for k in ("video_id", "title", "artist", "quality", "status", "note")}, "plays": u["plays_all"]}

    return {
        "can_request": view["can_request"],
        "requests": [song(u) for u in view["requests"]],
        "songs": [song(u) for u in view["picks"] + view["candidates"]],
    }


@router.get("/upgrades", dependencies=_UPGRADES)
def upgrade_list():
    return _upgrades(upgrades.overview())


@router.post("/upgrades/{video_id}/get", dependencies=_UPGRADES)
def upgrade_get(video_id: str, background_tasks: BackgroundTasks):
    """Ask for the FLAC. How it goes shows in the song's `status`."""
    return _upgrades(listen_api.upgrade_get(video_id, background_tasks))


@router.post("/upgrades/{video_id}/confirm", dependencies=_UPGRADES)
def upgrade_confirm(video_id: str, body: listen_api.Confirm, background_tasks: BackgroundTasks):
    return _upgrades(listen_api.upgrade_confirm(video_id, body, background_tasks))


@router.post("/upgrades/{video_id}/retry", dependencies=_UPGRADES)
def upgrade_back_to_list(video_id: str):
    return _upgrades(listen_api.upgrade_retry(video_id))


@router.post("/upgrades/{video_id}/snooze", dependencies=_UPGRADES)
def upgrade_snooze(video_id: str):
    return _upgrades(listen_api.upgrade_snooze(video_id))


@router.post("/upgrades/{video_id}/restore", dependencies=_UPGRADES)
def upgrade_restore(video_id: str):
    return _upgrades(listen_api.upgrade_restore(video_id))
