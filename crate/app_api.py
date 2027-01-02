"""What the phone app may ask of crate. Everything is under /app/api.

A reverse proxy that guards crate with its own login page has to let /app/api
through, so nothing here trusts the proxy: each request carries the phone's
own key (see devices.py). The open routes are the ones that hand out a key,
/app/api/sign-in and /app/api/pair, and /app/api/hello. A speaker can't send a
key, so a YouTube song's audio also opens with a link the phone signed, for that
one song and for a few hours.
"""

from __future__ import annotations

import logging
import time

from fastapi import APIRouter, BackgroundTasks, Depends, HTTPException, Query, Request
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field

from . import __version__, accounts, auth_api, devices, downloader, integrations, keep, listen, maloja, media, upgrade_actions, upgrades
from .config import settings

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


@router.get("/hello")
def hello():
    """Lets the app see that this is crate, and which kind of music server it
    uses, before it sends a sign-in here."""
    return {"crate": True, "server": settings.media_server.strip().lower() if media.is_configured() else None}


class SignIn(BaseModel):
    """What the app holds for the music server. Never a password."""

    user: str = Field(min_length=1, max_length=200)
    token: str = Field(min_length=1, max_length=500)
    salt: str = Field("", max_length=200)
    name: str = Field("", max_length=200)


@router.post("/sign-in")
def sign_in(body: SignIn, request: Request):
    """A key for a phone that is signed in to crate's own music server."""
    if not media.is_configured():
        raise HTTPException(404, "not found")
    tries = (auth_api.address(request), f"phone:{body.user.casefold()}")
    if not auth_api.take_try(tries):
        raise HTTPException(429, "Too many tries. Wait ten minutes.")
    try:
        account = media.token_account(body.user, body.token, body.salt)
    except media.LookupFailed as exc:
        log.warning("phone sign-in: %s", exc)
        raise HTTPException(502, "Crate couldn't reach your music server. Try again in a minute.")
    if account is None:
        raise HTTPException(403, "Crate couldn't confirm this account with its music server. Use a code instead.")
    # With accounts off every phone may do everything, so only an admin's can walk in.
    if not accounts.enabled() and not accounts.viewer_for(account).admin:
        raise HTTPException(403, "Only an admin's account can connect by itself here. Use a code instead.")
    auth_api.forget_tries(tries)
    accounts.forget_accounts()
    log.info("phone sign-in: a phone was connected")
    return {"key": devices.sign_in(account, body.name)}


@router.get("/about")
def about(who: accounts.Viewer = Depends(phone)):
    """What this crate offers, so the app shows nothing that is switched off."""
    return {"version": __version__, "name": who.name, "youtube": integrations.youtube(), "cast": True, "guests": True, "queue": True, "upgrades": _sees_upgrades(who)}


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
    return listen.start_fetch(_video(video_id))


_AUDIO_TYPES = {".wav": "audio/wav", ".m4a": "audio/mp4", ".mp4": "audio/mp4", ".webm": "audio/webm",
                ".opus": "audio/ogg", ".ogg": "audio/ogg", ".mp3": "audio/mpeg"}

# How long a speaker is kept waiting for a song that is not here yet.
CAST_WAIT_SECONDS = 45


@router.get("/youtube/{video_id}/audio", dependencies=[Depends(integrations.require_youtube)])
def youtube_audio(video_id: str, request: Request, phone_id: str = Query("", alias="phone"),
                  until: int = 0, sig: str = ""):
    """The song, for the phone itself (by its key) or for a speaker (by a link
    the phone signed, which is good for this one song)."""
    _video(video_id)
    if sig:
        if devices.cast_viewer(phone_id, video_id, until, sig) is None:
            raise HTTPException(401, "This link has run out.")
        _fetch_and_wait(video_id)
    else:
        phone(request)
    path = listen.playable(video_id)
    if path is None:
        raise HTTPException(404, "not fetched yet")
    return FileResponse(path, media_type=_AUDIO_TYPES.get(path.suffix, "application/octet-stream"))


def _fetch_and_wait(video_id: str) -> None:
    """A speaker asks once and can't poll, so the answer waits for the song."""
    end = time.monotonic() + CAST_WAIT_SECONDS
    state = listen.start_fetch(video_id)
    while state["status"] == "fetching" and time.monotonic() < end:
        time.sleep(0.5)
        state = listen.fetch_status(video_id)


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
    return _upgrades(upgrade_actions.get(video_id, background_tasks))


@router.post("/upgrades/{video_id}/confirm", dependencies=_UPGRADES)
def upgrade_confirm(video_id: str, body: upgrade_actions.Confirm, background_tasks: BackgroundTasks):
    return _upgrades(upgrade_actions.confirm(video_id, body.accept, background_tasks))


@router.post("/upgrades/{video_id}/retry", dependencies=_UPGRADES)
def upgrade_back_to_list(video_id: str):
    return _upgrades(upgrade_actions.retry(video_id))


@router.post("/upgrades/{video_id}/snooze", dependencies=_UPGRADES)
def upgrade_snooze(video_id: str):
    return _upgrades(upgrade_actions.decide(upgrades.snooze, video_id))


@router.post("/upgrades/{video_id}/restore", dependencies=_UPGRADES)
def upgrade_restore(video_id: str):
    return _upgrades(upgrade_actions.decide(upgrades.restore, video_id))
