"""Signing in and out (AUTH_MODE=server). The rules are in accounts.py."""

from __future__ import annotations

import logging
import time
from collections import defaultdict
from pathlib import Path

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse, RedirectResponse
from pydantic import BaseModel

from . import accounts, media

log = logging.getLogger(__name__)
router = APIRouter()

_PAGE = Path(__file__).parent / "web" / "templates" / "login.html"
# Failed tries per (address, name), to slow password guessing.
_MAX_FAILURES = 8
_WINDOW = 600
_failures: dict[tuple[str, str], list[float]] = defaultdict(list)


class Credentials(BaseModel):
    username: str
    password: str


def _secure(request: Request) -> bool:
    return (
        request.url.scheme == "https"
        or request.headers.get("x-forwarded-proto", "").split(",")[0].strip() == "https"
    )


@router.get("/login")
def login_page():
    if accounts.mode() != "server":
        return RedirectResponse("/", status_code=303)
    return FileResponse(_PAGE, media_type="text/html", headers={"Cache-Control": "no-store"})


@router.post("/auth/login")
def login(body: Credentials, request: Request):
    if accounts.mode() != "server":
        raise HTTPException(404, "not found")
    name = body.username.strip()
    key = (request.client.host if request.client else "", name.casefold())
    cutoff = time.monotonic() - _WINDOW
    for old in [k for k, tries in _failures.items() if not tries or tries[-1] <= cutoff]:
        del _failures[old]
    _failures[key] = [t for t in _failures[key] if t > cutoff]
    if len(_failures[key]) >= _MAX_FAILURES:
        raise HTTPException(429, "Too many tries. Wait ten minutes.")
    try:
        # Jellyfin allows users without a password; crate doesn't let them in.
        account = None
        if name and body.password:
            account = media.sign_in(name, body.password, accounts.private_playlist_ids)
    except media.LookupFailed as exc:
        log.warning("sign-in: %s", exc)
        raise HTTPException(502, "Couldn't sign in just now. Try again in a minute.")
    if account is None:
        _failures[key].append(time.monotonic())
        raise HTTPException(401, "Wrong name or password.")
    _failures.pop(key, None)
    accounts.forget_accounts()
    response = JSONResponse({"name": account.name})
    response.set_cookie(
        accounts.COOKIE,
        accounts.start_session(account),
        max_age=accounts._lifetime(),
        httponly=True,
        samesite="lax",
        secure=_secure(request),
    )
    return response


@router.post("/auth/logout")
def logout(request: Request):
    token = request.cookies.get(accounts.COOKIE)
    if token:
        accounts.end_session(token)
    response = JSONResponse({"status": "signed out"})
    response.delete_cookie(accounts.COOKIE)
    return response


@router.get("/auth/me")
def me(request: Request):
    who = accounts.viewer(request)
    return {"mode": accounts.mode(), "name": who.name, "admin": who.admin}
