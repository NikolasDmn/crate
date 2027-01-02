"""A page where a phone's guests add songs to its queue.

The guests have no account and no app. The phone opens a session and gets a
secret link; what a guest asks there is held until the phone fetches it, and the
phone's answer is shown to the guest. Crate keeps no songs and decides nothing:
the phone searches, counts and queues. The page is the one thing here that
anyone can reach, so it is built by crate from plain fields, runs no script, and
ends with the session. Sessions live in memory; after a restart the phone opens
the same one again, so a code that was already scanned keeps working.

A phone also opens a session of its own, without a guest page, while it can take
songs for its queue. Those come from the web page, from the person signed in
there, and only for a phone of the same account.
"""

from __future__ import annotations

import asyncio
import html
import secrets
import time
from urllib.parse import parse_qs, quote_plus

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import HTMLResponse, RedirectResponse, Response
from pydantic import BaseModel, Field

from . import accounts
from .app_api import _key, phone

LASTS = 12 * 3600
# A phone that has not asked for this long is not coming back. Until then it may just be in a tunnel.
IDLE = 30 * 60
# It asks again at once, so one that has been quiet for longer is not there to answer.
QUIET = 40
POLL = 25
ANSWER = 15
MOST_SESSIONS = 50
MOST_WAITING = 20
MOST_A_MINUTE = 40
MOST_A_MINUTE_IN_ALL = 300
COOKIE = "crate_guest"
MOST_SENT = 2048

router = APIRouter()


class Session:
    def __init__(self, owner: str, person: str, own: bool = False):
        self.owner = owner
        # Whose phone it is, and whether the session is theirs alone: then there is no page for guests.
        self.person = person
        self.own = own
        self.made = self.seen = time.monotonic()
        self.asks: asyncio.Queue[dict] = asyncio.Queue()
        self.waiting: dict[str, asyncio.Future] = {}
        self.listening: asyncio.Task | None = None
        self.guests: dict[str, list[float]] = {}
        self.recent: list[float] = []
        # What each guest was shown last, to show again after adding one of them.
        self.shown: dict[str, tuple[str, Answer]] = {}


_sessions: dict[str, Session] = {}


def _live(token: str) -> Session | None:
    now = time.monotonic()
    for old in [t for t, s in _sessions.items() if now - s.made > LASTS or now - s.seen > IDLE]:
        del _sessions[old]
    return _sessions.get(token)


def _mine(token: str, request: Request) -> Session:
    session = _live(token)
    if session is None or session.owner != _key(request):
        raise HTTPException(404, "not found")
    session.seen = time.monotonic()
    return session


class Opening(BaseModel):
    # The phone opens the page it had before, when crate or the phone was restarted.
    token: str = Field("", pattern=r"^([A-Za-z0-9_-]{20,64})?$")
    # For songs from the web page instead of from guests.
    own: bool = False


@router.post("/app/api/guests")
async def open_session(body: Opening, request: Request, who: accounts.Viewer = Depends(phone)):
    owner = _key(request)
    there = _live(body.token)
    if there is not None:
        if there.owner != owner or there.own != body.own:
            raise HTTPException(409, "taken")
        there.seen = time.monotonic()
        return {"token": body.token}
    for token in [t for t, s in _sessions.items() if s.owner == owner and s.own == body.own]:
        del _sessions[token]
    if len(_sessions) >= MOST_SESSIONS:
        raise HTTPException(429, "Too many guest pages are open.")
    token = body.token or secrets.token_urlsafe(16)
    _sessions[token] = Session(owner, who.user_id, body.own)
    return {"token": token}


@router.get("/app/api/guests/{token}/next")
async def next_asks(token: str, request: Request, who: accounts.Viewer = Depends(phone)):
    session = _mine(token, request)
    # A phone that changed networks asks again while its old request still hangs here. That one must not take the answer.
    if session.listening is not None:
        session.listening.cancel()
    mine = session.listening = asyncio.ensure_future(session.asks.get())
    await asyncio.wait({mine}, timeout=POLL)
    if session.listening is mine:
        session.listening = None
    if not mine.done():
        mine.cancel()
    asks = []
    if mine.done() and not mine.cancelled():
        asks.append(mine.result())
        while not session.asks.empty():
            asks.append(session.asks.get_nowait())
    session.seen = time.monotonic()
    # Whoever stopped waiting was told that it didn't work, so it must not happen later after all.
    return {"asks": [ask for ask in asks if ask["id"] in session.waiting]}


class Found(BaseModel):
    id: str = Field(max_length=200)
    title: str = Field(max_length=300)
    artist: str = Field("", max_length=300)
    youtube: bool = False


class Answer(BaseModel):
    id: str = Field(max_length=40)
    songs: list[Found] = Field(default_factory=list, max_length=60)
    said: str = Field("", max_length=20)


@router.post("/app/api/guests/{token}/answer")
async def answer(token: str, body: Answer, request: Request, who: accounts.Viewer = Depends(phone)):
    waiting = _mine(token, request).waiting.get(body.id)
    if waiting is not None and not waiting.done():
        waiting.set_result(body)
    return {"status": "ok"}


@router.delete("/app/api/guests/{token}")
async def close_session(token: str, request: Request, who: accounts.Viewer = Depends(phone)):
    _mine(token, request)
    del _sessions[token]
    return {"status": "closed"}


# --- what guests see ----------------------------------------------------------

_SAID = {
    "added": "Added to the queue.",
    "wait": "That is a lot of songs. Try again in a minute.",
    "full": "Guests have added all they can for now.",
    "gone": "That song is not there any more.",
    "already": "That song is already coming up.",
}
_HEADERS = {
    "Cache-Control": "no-store",
    # Not "no-referrer": browsers then send the form as if it came from nowhere.
    "Referrer-Policy": "same-origin",
    "X-Content-Type-Options": "nosniff",
    "X-Robots-Tag": "noindex",
    "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'",
}


def _page(body: str, status: int = 200) -> HTMLResponse:
    return HTMLResponse(
        f"""<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>Add a song</title><style>
body{{font:16px system-ui,sans-serif;background:#161412;color:#f4f1ea;margin:0 auto;max-width:32rem;padding:16px}}
input,button{{font:inherit;border:0;border-radius:20px;padding:10px 16px}}
button{{background:#f4f1ea;color:#161412;font-weight:600}}
.find{{display:flex;gap:8px}}.find input{{flex:1;min-width:0;background:#2a2623;color:inherit}}
a{{color:inherit}}ul{{list-style:none;padding:0}}li form{{display:flex;align-items:center;gap:12px;padding:8px 0}}li div{{flex:1;min-width:0}}span{{opacity:.7}}
</style></head><body><h1>Add a song</h1>{body}</body></html>""",
        status,
        headers=_HEADERS,
    )


def _ended() -> HTMLResponse:
    return _page("<p>This link has ended.</p>", 404)


def _guest(request: Request) -> str:
    """Tells guests apart by a cookie. At a party they all share one address."""
    known = request.cookies.get(COOKIE, "")
    return known if len(known) == 32 and known.isalnum() else secrets.token_hex(16)


def _named(response: Response, guest: str) -> Response:
    response.set_cookie(COOKIE, guest, max_age=LASTS, path="/guest/", httponly=True, samesite="lax")
    return response


async def _ask(session: Session, guest: str, what: dict) -> Answer | None:
    """Puts a guest's question to the phone and waits for what it says."""
    now = time.monotonic()
    if now - session.seen > QUIET:
        return None
    recent = [t for t in session.guests.get(guest, []) if now - t < 60]
    session.recent = [t for t in session.recent if now - t < 60]
    # Whoever throws the cookie away is a new guest each time, so there is a limit for all of them too.
    if len(recent) >= MOST_A_MINUTE or len(session.recent) >= MOST_A_MINUTE_IN_ALL or len(session.waiting) >= MOST_WAITING:
        return Answer(id="", said="wait")
    session.recent.append(now)
    if len(session.guests) > 500:
        session.guests.clear()
        session.shown.clear()
    session.guests[guest] = recent + [now]
    ident = secrets.token_hex(8)
    waiting = session.waiting[ident] = asyncio.get_running_loop().create_future()
    session.asks.put_nowait({**what, "id": ident, "guest": guest})
    try:
        return await asyncio.wait_for(waiting, ANSWER)
    except asyncio.TimeoutError:
        return None
    finally:
        session.waiting.pop(ident, None)


_BUSY = "<p>The phone that plays the music did not answer. Try again in a moment.</p>"


@router.get("/guest/{token}", response_class=HTMLResponse)
async def guest_page(token: str, request: Request, q: str = "", said: str = ""):
    session = _live(token)
    if session is None or session.own:
        return _ended()
    q = q.strip()[:80]
    rows = ""
    guest = _guest(request)
    if q:
        before, found = session.shown.get(guest, ("", None))
        if not said or before != q or found is None:
            found = await _ask(session, guest, {"kind": "search", "q": q})
            if found is not None and found.songs:
                session.shown[guest] = (q, found)
        if found is None:
            rows = _BUSY
        elif found.said in _SAID:
            rows = f"<p>{_SAID[found.said]}</p>"
        elif not found.songs:
            rows = "<p>Nothing found.</p>"
        else:
            rows = "<ul>" + "".join(
                f'<li><form method="post" action="{html.escape(token)}">'
                f'<input type="hidden" name="id" value="{html.escape(song.id)}">'
                f'<input type="hidden" name="q" value="{html.escape(q)}">'
                f"<div><b>{html.escape(song.title)}</b><br><span>{html.escape(song.artist)}"
                f"{' (YouTube)' if song.youtube else ''}</span></div><button>Add</button></form></li>"
                for song in found.songs
            ) + "</ul>"
    message = f"<p>{_SAID[said]}</p>" if said in _SAID else ""
    return _named(_page(
        f'{message}<form class="find" action="{html.escape(token)}">'
        f'<input name="q" value="{html.escape(q)}" placeholder="Song, artist or album" aria-label="Search" maxlength="80">'
        f"<button>Search</button></form>{rows}"
    ), guest)


@router.post("/guest/{token}")
async def guest_adds(token: str, request: Request):
    session = _live(token)
    if session is None or session.own:
        return _ended()
    sent = b""
    async for chunk in request.stream():
        sent += chunk
        if len(sent) > MOST_SENT:
            return _page("<p>Too much was sent.</p>", 413)
    form = parse_qs(sent.decode("utf-8", "replace"))
    wanted = form.get("id", [""])[0][:200]
    guest = _guest(request)
    answered = await _ask(session, guest, {"kind": "add", "song": wanted})
    q = form.get("q", [""])[0][:80]
    if answered is None:
        return _named(_page(f'{_BUSY}<p><a href="{html.escape(token)}?q={quote_plus(q)}&amp;said=-">Back</a></p>', 503), guest)
    # Sent back to the results, so that reloading the page adds nothing.
    return _named(RedirectResponse(f"{token}?q={quote_plus(q)}&said={quote_plus(answered.said)}", status_code=303), guest)


# --- songs from the web page --------------------------------------------------


class Wanted(BaseModel):
    # Exactly one: a song the music server has, or one from YouTube. The rest is how the page showed it.
    item_id: str | None = Field(None, pattern=r"^[A-Za-z0-9_-]{1,64}$")
    video_id: str | None = Field(None, pattern=r"^[A-Za-z0-9_-]{11}$")
    title: str = Field("", max_length=300)
    artist: str = Field("", max_length=300)
    duration_ms: int = Field(0, ge=0)


@router.post("/listen/api/queue")
async def add_to_queue(body: Wanted, request: Request):
    """Puts a song on the queue of this person's phone. Needs a sign-in, like the rest of the web page."""
    if bool(body.item_id) == bool(body.video_id):
        raise HTTPException(400, "Give one song.")
    person = accounts.viewer(request).user_id
    now = time.monotonic()
    there = [s for t, s in list(_sessions.items()) if _live(t) and s.own and s.person == person and now - s.seen <= QUIET]
    if not there:
        raise HTTPException(409, _NO_PHONE)
    # With two phones it goes to the one that was opened last.
    answered = await _ask(max(there, key=lambda s: s.made), "", {"kind": "add", "song": body.item_id, "video": body.video_id, **body.model_dump(include={"title", "artist", "duration_ms"})})
    if answered is None:
        raise HTTPException(409, _NO_PHONE)
    if answered.said != "added":
        raise HTTPException(409, _SAID["already"] if answered.said == "already" else "Your phone can't play that song.")
    return {"status": "added"}


_NO_PHONE = "Your phone didn't answer. Open crate on it and try again."
