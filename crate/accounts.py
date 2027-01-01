"""Who is asking, and what is theirs.

The music library and the download pool are shared by everyone. Playlists
belong to one person. A playlist's `owner` is that person's id on the media
server, and empty means the server's owner (JELLYFIN_USER_ID or
NAVIDROME_USERNAME), which is where every playlist from before accounts is.

With AUTH_MODE=off there are no accounts: every request sees everything.
Otherwise AccountsMiddleware refuses any request it can't name, and routes
check ownership through the Viewer it attaches.
"""

from __future__ import annotations

import hashlib
import ipaddress
import logging
import secrets
import threading
import time
from dataclasses import dataclass
from urllib.parse import urlsplit

import jwt

from fastapi import HTTPException, Request
from starlette.responses import JSONResponse, RedirectResponse

from . import db, media
from .config import settings

log = logging.getLogger(__name__)

COOKIE = "crate_session"
# Reachable without an account: the health check, the sign-in page and what
# it needs, and the files a phone fetches without cookies to install the app.
# /fingerprint/status is counts only, so monitoring can read it without signing in.
_PUBLIC = {"/health", "/fingerprint/status", "/login", "/auth/login", "/listen-sw.js", "/listen/manifest.webmanifest"}
# /app/api checks the phone's own key, or a link it signed, on its routes (see app_api.py).
# /guest is the page a phone's guests add songs on: its secret link is all they get (see guests.py).
_PUBLIC_PREFIXES = ("/static/", "/app/api/", "/guest/")
SERVICE_HEADER = "x-crate-service-token"
JWT_HEADER = "x-authentik-jwt"
# All a service token can do: GET these, seeing the server owner's playlists.
SERVICE_ROUTES = {"/playlists"}
_MIN_TOKEN = 24


@dataclass(frozen=True)
class Viewer:
    """The person behind a request. `owner` is None when accounts are off."""

    owner: str | None
    admin: bool
    name: str = ""
    user_id: str = ""

    def owns(self, owner: str) -> bool:
        return self.owner is None or self.owner == owner

    @property
    def new_owner(self) -> str:
        """The owner to record on something this person creates."""
        return self.owner or ""


EVERYONE = Viewer(owner=None, admin=True)


def mode() -> str:
    return settings.auth_mode.strip().lower() or "off"


def enabled() -> bool:
    return mode() != "off"


def _plain_id(value: str) -> str:
    # Jellyfin writes the same id with and without dashes.
    return value.replace("-", "").lower()


def is_server_owner(account: media.Account) -> bool:
    if settings.media_server.strip().lower() == "navidrome":
        return account.name.casefold() == settings.navidrome_username.casefold()
    return _plain_id(account.id) == _plain_id(settings.jellyfin_user_id)


def viewer_for(account: media.Account) -> Viewer:
    server_owner = is_server_owner(account)
    return Viewer(
        owner="" if server_owner else account.id,
        admin=server_owner or account.admin,
        name=account.name,
        user_id=account.id,
    )


def viewer(request: Request) -> Viewer:
    return getattr(request.state, "viewer", EVERYONE)


def require_admin(request: Request) -> Viewer:
    who = viewer(request)
    if not who.admin:
        raise HTTPException(403, "Only an admin can do that.")
    return who


def own_playlist(conn, who: Viewer, slug: str) -> db.Playlist:
    """The playlist, or 404. Someone else's looks exactly like none."""
    playlist = db.get_playlist_by_slug(conn, slug)
    if playlist is None or not who.owns(playlist.owner):
        raise HTTPException(404, "playlist not found")
    return playlist


# --- the accounts the media server has ----------------------------------------

_USERS_TTL = 60
_RETRY_AFTER = 10  # seconds, after the server couldn't be asked and nothing is cached
_users: dict = {"at": 0.0, "list": None, "failed": 0.0}
_users_lock = threading.Lock()


def server_accounts() -> list[media.Account]:
    """Enabled accounts, cached for a minute. One request refreshes while the
    rest use the last list, so a hung server can't stall them all. With no
    list at all, LookupFailed is raised."""
    cached = _users["list"]
    if cached is not None and time.monotonic() - _users["at"] < _USERS_TTL:
        return cached
    if cached is None and time.monotonic() - _users["failed"] < _RETRY_AFTER:
        raise media.LookupFailed("the music server didn't answer")
    if not _users_lock.acquire(blocking=cached is None):
        return cached
    try:
        _users.update(list=media.list_accounts(), at=time.monotonic())
    except media.LookupFailed:
        if cached is None:
            _users["failed"] = time.monotonic()
            raise
        _users["at"] = time.monotonic()  # try again in a minute
        log.warning("couldn't list the media server's users; using the last list")
    finally:
        _users_lock.release()
    return _users["list"]


def forget_accounts() -> None:
    _users.update(at=0.0, list=None, failed=0.0)


def private_playlist_ids(account: media.Account) -> list[str]:
    """This person's crate playlists on the server, made before accounts
    and so possibly public."""
    owner = viewer_for(account).new_owner
    with db.get_conn() as conn:
        rows = conn.execute(
            "SELECT n.server_id FROM native_playlists n JOIN playlists p ON p.slug = n.slug "
            "WHERE p.owner = ? AND 'private:' || n.server_id NOT IN (SELECT key FROM meta)",
            (owner,),
        ).fetchall()
    return [r["server_id"] for r in rows]


def mark_private(server_id: str) -> None:
    """Remember it, so a playlist its owner later shares stays shared."""
    with db.get_conn() as conn:
        conn.execute(
            "INSERT OR IGNORE INTO meta (key, value) VALUES (?, '1')", (f"private:{server_id}",)
        )


# --- sessions -----------------------------------------------------------------


def _hash(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


def _lifetime() -> int:
    return settings.auth_session_days * 86400


def start_session(account: media.Account) -> str:
    token = secrets.token_urlsafe(32)
    with db.get_conn() as conn:
        conn.execute("DELETE FROM sessions WHERE expires_at < ?", (time.time(),))
        conn.execute(
            "INSERT INTO users (id, name, admin) VALUES (?, ?, ?) "
            "ON CONFLICT(id) DO UPDATE SET name = excluded.name, admin = excluded.admin",
            (account.id, account.name, int(account.admin)),
        )
        conn.execute(
            "INSERT INTO sessions (token_hash, user_id, expires_at) VALUES (?, ?, ?)",
            (_hash(token), account.id, time.time() + _lifetime()),
        )
    return token


def end_session(token: str) -> None:
    with db.get_conn() as conn:
        conn.execute("DELETE FROM sessions WHERE token_hash = ?", (_hash(token),))


def session_viewer(token: str) -> Viewer | None:
    with db.get_conn() as conn:
        row = conn.execute(
            "SELECT u.id, u.name, u.admin FROM sessions s JOIN users u ON u.id = s.user_id "
            "WHERE s.token_hash = ? AND s.expires_at > ?",
            (_hash(token), time.time()),
        ).fetchone()
    if row is None:
        return None
    account = media.Account(id=row["id"], name=row["name"], admin=bool(row["admin"]))
    # Someone removed or disabled on the media server is signed out.
    try:
        current = next((a for a in server_accounts() if a.id == account.id), None)
    except media.LookupFailed:
        current = account  # server down: don't sign everybody out
    return viewer_for(current) if current else None


# --- the reverse proxy --------------------------------------------------------


def _trusted_networks():
    return [
        ipaddress.ip_network(part.strip(), strict=False)
        for part in settings.auth_trusted_proxies.split(",")
        if part.strip()
    ]


def from_trusted_proxy(peer: str | None) -> bool:
    try:
        address = ipaddress.ip_address(peer or "")
    except ValueError:
        return False
    mapped = getattr(address, "ipv4_mapped", None)
    address = mapped or address
    return any(address in net for net in _trusted_networks())


def _jwt_settings() -> tuple[str, str, str]:
    return (
        settings.auth_jwt_secret.strip(),
        settings.auth_jwt_issuer.strip(),
        settings.auth_jwt_audience.strip(),
    )


def token_user(token: str | None) -> str | None:
    """The user name inside a genuine, current token for crate, or None."""
    secret, issuer, audience = _jwt_settings()
    if not token or not secret:
        return None
    try:
        claims = jwt.decode(
            token,
            secret,
            # authentik's proxy providers only sign with the client secret.
            algorithms=["HS256"],
            issuer=issuer,
            audience=audience,
            leeway=60,
            options={"require": ["exp", "iss", "aud"]},
        )
    except jwt.InvalidTokenError as exc:
        # The reason only: the token itself is a credential.
        log.warning("accounts: refused a sign-in token: %s", exc)
        return None
    name = claims.get("preferred_username")
    return name if isinstance(name, str) else None


def proxy_viewer(peer: str | None, name: str | None, token: str | None = None) -> Viewer | None:
    """The account our proxy vouches for, or None.

    With a token configured the name comes from inside it and the name header
    is ignored; a trusted-proxy list, if also set, still has to match."""
    if _jwt_settings()[0]:
        name = token_user(token)
        if settings.auth_trusted_proxies.strip() and not from_trusted_proxy(peer):
            return None
    elif not from_trusted_proxy(peer):
        return None
    if not name:
        return None
    account = next(
        (a for a in server_accounts() if a.name.casefold() == name.strip().casefold()), None
    )
    return viewer_for(account) if account else None


def service_viewer(method: str, path: str, token: str | None) -> Viewer | None:
    expected = settings.auth_service_token.strip()
    if not expected or not token or method != "GET" or path not in SERVICE_ROUTES:
        return None
    if not secrets.compare_digest(token.encode(), expected.encode()):
        return None
    return Viewer(owner="", admin=False, name="service")


# --- the gate -----------------------------------------------------------------


def check_config() -> None:
    """Refuse to start half-configured: a wrong guess here shows one person
    another's playlists."""
    current = mode()
    if current == "off":
        return
    if current not in ("server", "proxy"):
        raise RuntimeError(f"AUTH_MODE must be off, server or proxy, not {current!r}")
    if not media.is_configured():
        raise RuntimeError("AUTH_MODE needs Jellyfin or Navidrome to be configured")
    if settings.media_server.strip().lower() != "navidrome" and not settings.jellyfin_native_playlists:
        raise RuntimeError(
            "AUTH_MODE needs JELLYFIN_NATIVE_PLAYLISTS=true: everyone can see .m3u playlists"
        )
    token = settings.auth_service_token.strip()
    if token and len(token) < _MIN_TOKEN:
        raise RuntimeError(f"AUTH_SERVICE_TOKEN needs at least {_MIN_TOKEN} characters")
    jwt_settings = _jwt_settings()
    if current == "proxy" and any(jwt_settings) and not all(jwt_settings):
        raise RuntimeError(
            "Set all of AUTH_JWT_SECRET, AUTH_JWT_ISSUER and AUTH_JWT_AUDIENCE, or none"
        )
    if current == "proxy" and jwt_settings[0] and len(jwt_settings[0]) < 32:
        raise RuntimeError("AUTH_JWT_SECRET needs at least 32 characters")
    # Parsed even with a token set, so a typo stops the start, not each request.
    if current == "proxy" and not _trusted_networks() and not all(jwt_settings):
        raise RuntimeError("AUTH_MODE=proxy needs AUTH_JWT_SECRET or AUTH_TRUSTED_PROXIES")


def _cross_site(request: Request) -> bool:
    origin = request.headers.get("origin")
    if not origin or request.method in ("GET", "HEAD", "OPTIONS"):
        return False
    # Some proxies replace Host and keep the public name in X-Forwarded-Host.
    hosts = {
        name.strip().lower()
        for h in ("host", "x-forwarded-host")
        for name in request.headers.get(h, "").split(",")
    }
    return urlsplit(origin).netloc.lower() not in hosts - {""}


class AccountsMiddleware:
    """Plain ASGI, so streamed audio and server-sent events pass untouched.
    Everything not listed as public needs an account."""

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or not enabled():
            return await self.app(scope, receive, send)
        request = Request(scope)
        path = scope["path"]
        # A guest's form carries no one's account, and some browsers hide where it was sent from.
        if not path.startswith("/guest/") and _cross_site(request):
            return await JSONResponse({"detail": "cross-site request"}, 403)(scope, receive, send)
        if path in _PUBLIC or path.startswith(_PUBLIC_PREFIXES):
            return await self.app(scope, receive, send)

        from starlette.concurrency import run_in_threadpool

        service = service_viewer(request.method, path, request.headers.get(SERVICE_HEADER))
        if service is not None:
            scope.setdefault("state", {})["viewer"] = service
            return await self.app(scope, receive, send)

        try:
            if mode() == "proxy":
                who = await run_in_threadpool(
                    proxy_viewer,
                    scope["client"][0] if scope.get("client") else None,
                    request.headers.get(settings.auth_proxy_header),
                    request.headers.get(JWT_HEADER),
                )
            else:
                token = request.cookies.get(COOKIE)
                who = await run_in_threadpool(session_viewer, token) if token else None
        except media.LookupFailed:
            return await JSONResponse({"detail": "The music server isn't reachable"}, 502)(
                scope, receive, send
            )

        if who is None:
            if mode() == "proxy":
                response = JSONResponse(
                    {"detail": "Your sign-in has no account on the music server."}, 403
                )
            elif request.method == "GET" and "text/html" in request.headers.get("accept", ""):
                response = RedirectResponse("/login", status_code=303)
            else:
                response = JSONResponse({"detail": "Sign in first."}, 401)
            return await response(scope, receive, send)
        scope.setdefault("state", {})["viewer"] = who
        await self.app(scope, receive, send)
