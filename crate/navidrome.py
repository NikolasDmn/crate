"""Navidrome, through its Subsonic API. Same job as jellyfin.py: translate
crate's questions into API calls and the answers into the plain shapes in
media.py. It decides nothing.

Facts about Navidrome that shape this module:

* Search can be scoped server-side: search3 takes musicFolderId (a library
  id), so EXTERNAL_LIBRARY_IDS works the same way as on Jellyfin and crate's
  own pool must be its own Navidrome library.
* Song paths are real only when the player has "Report Real Path" on.
  Otherwise Navidrome invents `Artist/Album/NN - Title.ext`, which resolves
  to nothing if written into an m3u. Such candidates are dropped, never
  guessed at.
* Navidrome imports .m3u files found in its libraries as playlists of the
  user it runs the import for, named by the `#PLAYLIST:` line. crate writes
  that line, so playlists need no API calls of their own.
* Subsonic reports its own errors inside an HTTP 200, so the envelope is
  checked. A refused request must never read as "found nothing".
"""

from __future__ import annotations

import hashlib
import logging
import secrets

import httpx

from . import accounts, db
from .config import settings
from .media import Account, Album, Artist, Candidate, LookupFailed, Track
from .redact import redact

log = logging.getLogger(__name__)

_API_VERSION = "1.16.1"
_CLIENT = "crate"
_NOT_FOUND = 70  # Subsonic "data not found"
# Navidrome keeps "Report Real Path" on a player record it finds by client name
# AND user agent. httpx's default agent carries its version, so an upgrade
# would quietly create a new player with the setting off. A fixed agent keeps
# crate on the one player the user configured.
_HEADERS = {"User-Agent": "crate"}

REPORT_REAL_PATH_HINT = (
    "Navidrome is reporting made-up paths. In Navidrome open Settings > Players, "
    "find the 'crate' player and turn on 'Report Real Path'. Until then crate "
    "can't match songs against your library."
)

_warned_paths = False


class _NotFound(LookupFailed):
    """The server answered, and does not have it."""


def scan_configured() -> bool:
    return bool(
        settings.navidrome_url and settings.navidrome_username and settings.navidrome_password
    )


def is_configured() -> bool:
    return scan_configured()


def _auth_params() -> dict:
    """Token auth: a fresh salt per request and md5(password + salt), so the
    password itself never crosses the wire."""
    salt = secrets.token_hex(8)
    token = hashlib.md5((settings.navidrome_password + salt).encode("utf-8")).hexdigest()
    return {
        "u": settings.navidrome_username,
        "t": token,
        "s": salt,
        "v": _API_VERSION,
        "c": _CLIENT,
        "f": "json",
    }


def _url(endpoint: str) -> str:
    return f"{settings.navidrome_url.rstrip('/')}/rest/{endpoint}"


def _get(endpoint: str, params: dict | None = None, timeout: float = 15.0) -> dict:
    if not scan_configured():
        raise LookupFailed("Navidrome not configured")
    try:
        with httpx.Client(timeout=timeout, headers=_HEADERS) as client:
            resp = client.get(_url(endpoint), params={**_auth_params(), **(params or {})})
        resp.raise_for_status()
        body = resp.json().get("subsonic-response") or {}
    except httpx.HTTPError as exc:
        raise LookupFailed(f"Navidrome request to {endpoint} failed: {redact(exc)}") from None
    except ValueError as exc:
        raise LookupFailed(f"Navidrome returned unparseable JSON: {exc}") from exc
    if body.get("status") != "ok":
        error = body.get("error") or {}
        message = f"Navidrome refused {endpoint}: {error.get('message') or 'unknown error'}"
        if error.get("code") == _NOT_FOUND:
            raise _NotFound(message)
        raise LookupFailed(f"{message} (code {error.get('code')})")
    return body


# --- accounts ------------------------------------------------------------------
#
# Users and playlist owners aren't in the Subsonic API, so these use
# Navidrome's own API, signed in with the admin account crate already has.

_admin_token: str | None = None


def _login(name: str, password: str) -> dict | None:
    try:
        with httpx.Client(timeout=15.0, headers=_HEADERS) as client:
            resp = client.post(
                f"{settings.navidrome_url.rstrip('/')}/auth/login",
                json={"username": name, "password": password},
            )
        if resp.status_code in (401, 403, 422):
            return None
        resp.raise_for_status()
        return resp.json()
    except (httpx.HTTPError, ValueError) as exc:
        # The request carries the password: log the kind of failure only.
        raise LookupFailed(f"Navidrome sign-in failed: {type(exc).__name__}") from None


def _native(method: str, path: str, **kwargs):
    global _admin_token
    for attempt in (1, 2):
        if _admin_token is None:
            body = _login(settings.navidrome_username, settings.navidrome_password)
            if not body or not body.get("token"):
                raise LookupFailed("Navidrome refused crate's own login")
            _admin_token = body["token"]
        try:
            with httpx.Client(timeout=20.0, headers=_HEADERS) as client:
                resp = client.request(
                    method,
                    f"{settings.navidrome_url.rstrip('/')}{path}",
                    headers={"X-ND-Authorization": f"Bearer {_admin_token}"},
                    **kwargs,
                )
            if resp.status_code == 401 and attempt == 1:
                _admin_token = None
                continue
            resp.raise_for_status()
            return resp.json() if resp.content else None
        except (httpx.HTTPError, ValueError) as exc:
            raise LookupFailed(f"Navidrome request to {path} failed: {redact(exc)}") from None


def sign_in(name: str, password: str, private_ids) -> Account | None:
    body = _login(name, password)
    if not body or not body.get("id"):
        return None
    return Account(id=body["id"], name=body.get("username") or name, admin=bool(body.get("isAdmin")))


def token_account(name: str, token: str, salt: str) -> Account | None:
    if not (name and token and salt):
        return None
    try:
        with httpx.Client(timeout=15.0, headers=_HEADERS) as client:
            resp = client.post(
                f"{settings.navidrome_url.rstrip('/')}/rest/ping.view",
                data={"u": name, "t": token, "s": salt, "v": "1.16.1", "c": "crate", "f": "json"},
            )
        resp.raise_for_status()
        if resp.json()["subsonic-response"]["status"] != "ok":
            return None
    except (httpx.HTTPError, ValueError, KeyError) as exc:
        # The request carries the sign-in: log the kind of failure only.
        raise LookupFailed(f"Navidrome sign-in failed: {type(exc).__name__}") from None
    return next((a for a in list_accounts() if a.name.casefold() == name.casefold()), None)


def list_accounts(include_disabled: bool = False) -> list[Account]:
    users = _native("GET", "/api/user", params={"_start": 0, "_end": 1000})
    return [
        Account(id=u["id"], name=u.get("userName") or "", admin=bool(u.get("isAdmin")))
        for u in users
        if u.get("id")
    ]


def _imported(slugs: set[str]) -> dict[str, dict]:
    """Navidrome's imports of crate's own .m3u files, by slug. Names repeat
    across people and file names across folders, so all three must agree:
    a `playlists` folder, the file name and the title crate wrote. Two that
    do are ambiguous, and neither counts."""
    with db.get_conn() as conn:
        titles = {p.slug: p.title.strip() for p in db.list_playlists(conn) if p.slug in slugs}
    found: dict[str, list[dict]] = {}
    folder = settings.playlists_dir.name
    for item in _native("GET", "/api/playlist", params={"_start": 0, "_end": 5000}):
        parts = (item.get("path") or "").replace("\\", "/").split("/")
        if len(parts) < 2 or parts[-2] != folder or not parts[-1].lower().endswith(".m3u"):
            continue
        slug = parts[-1][:-4]
        if slug in slugs and item.get("name") == titles.get(slug, item.get("name")):
            found.setdefault(slug, []).append(item)
    return {slug: items[0] for slug, items in found.items() if len(items) == 1}


def assign_owner(slug: str) -> None:
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
    if playlist is None or not accounts.enabled():
        return
    try:
        item = _imported({slug}).get(slug)
        if not item:
            return
        if playlist.owner:
            owner = playlist.owner
            wrong = item.get("ownerId") != owner or item.get("public")
            change = {"ownerId": owner, "public": False}
        else:
            # A reused file name can still carry the last person's ownership.
            # Public or not is left as the server owner set it.
            admin = settings.navidrome_username.casefold()
            owner = next((a.id for a in list_accounts() if a.name.casefold() == admin), None)
            wrong = owner is not None and item.get("ownerId") != owner
            change = {"ownerId": owner, "public": False}
        if wrong:
            _native("PUT", f"/api/playlist/{item['id']}", json=change)
    except LookupFailed as exc:
        log.warning("couldn't give %s to its owner yet: %s", slug, exc)


def forget_playlist(slug: str) -> None:
    """Delete Navidrome's copy, which outlives the .m3u and keeps its owner."""
    if not accounts.enabled():
        return
    try:
        item = _imported({slug}).get(slug)
        if item:
            _native("DELETE", f"/api/playlist/{item['id']}")
    except LookupFailed as exc:
        log.warning("couldn't remove %s from Navidrome: %s", slug, exc)


def _ms(seconds) -> int | None:
    # Subsonic gives whole seconds, so durations are 1s coarse. The matcher's
    # tolerances (2s to delete, 3s to match) are wide enough to absorb that.
    return int(seconds) * 1000 if seconds else None


def _is_real_path(path: str) -> bool:
    global _warned_paths
    if path.startswith("/"):
        return True
    if not _warned_paths:
        _warned_paths = True
        log.warning(REPORT_REAL_PATH_HINT)
    return False


def _candidate(song: dict) -> Candidate | None:
    path = song.get("path")
    if not song.get("id") or not path or not _is_real_path(path):
        return None
    return Candidate(
        item_id=song["id"],
        server_path=path,
        title=song.get("title") or "",
        artist=song.get("artist") or song.get("albumArtist"),
        duration_ms=_ms(song.get("duration")),
        container=(song.get("suffix") or "").lower() or None,
    )


def _search(params: dict, timeout: float = 15.0) -> dict:
    return _get("search3.view", params, timeout).get("searchResult3") or {}


def search_external(title: str, limit: int = 25) -> list[Candidate]:
    """Songs matching `title` in the user's OWN libraries. Scoped by
    musicFolderId, so crate's own library is never searched."""
    library_ids = settings.external_library_id_list
    if not is_configured() or not library_ids:
        raise LookupFailed("no external libraries configured")
    result = _search(
        {
            "query": title,
            "songCount": limit,
            "albumCount": 0,
            "artistCount": 0,
            "musicFolderId": library_ids,
        }
    )
    return [c for c in map(_candidate, result.get("song") or []) if c is not None]


def list_external_audio(page_size: int = 500) -> list[Candidate]:
    """Every song in the user's own libraries, for the fingerprint index.
    All or nothing: a failed page raises, so a partial listing can't make
    items look deleted."""
    library_ids = settings.external_library_id_list
    if not is_configured() or not library_ids:
        raise LookupFailed("no external libraries configured")
    results: list[Candidate] = []
    for library_id in library_ids:
        offset = 0
        while True:
            # An empty query lists everything in the library.
            songs = _search(
                {
                    "query": "",
                    "songCount": page_size,
                    "songOffset": offset,
                    "albumCount": 0,
                    "artistCount": 0,
                    "musicFolderId": library_id,
                },
                timeout=60.0,
            ).get("song") or []
            results.extend(c for c in map(_candidate, songs) if c is not None)
            offset += len(songs)
            if len(songs) < page_size:
                break
    return results


def _track(song: dict) -> Track:
    return Track(
        item_id=song["id"],
        path=song.get("path"),
        title=song.get("title") or "",
        artist=song.get("artist") or song.get("albumArtist"),
        album=song.get("album"),
        duration_ms=_ms(song.get("duration")),
        art_id=song.get("coverArt") or song.get("albumId") or song["id"],
    )


def _album(item: dict) -> Album:
    return Album(
        item_id=item["id"],
        title=item.get("name") or item.get("title") or "",
        artist=item.get("artist"),
        year=item.get("year"),
        art_id=item.get("coverArt") or item["id"],
    )


def get_track(item_id: str) -> Track | None:
    try:
        song = _get("getSong.view", {"id": item_id}).get("song")
    except _NotFound:
        return None
    if not song or not song.get("id") or not song.get("path") or song.get("isDir"):
        return None
    if not _is_real_path(song["path"]):
        # The song exists, but its path is made up: written into an m3u it
        # would resolve to nothing. Unknown, not gone, so callers neither add
        # it nor treat a linked song as deleted.
        raise LookupFailed(REPORT_REAL_PATH_HINT)
    return _track(song)


def find_playlist_for_slug(slug: str) -> str | None:
    """The Navidrome playlist imported from <slug>.m3u, once it has been
    scanned. Matched by name: crate writes `#PLAYLIST:<title>` and Navidrome
    names the playlist from it."""
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
    if accounts.enabled():
        # By file: two people may both have a playlist called "Chill".
        item = _imported({slug}).get(slug)
        return item["id"] if item else None
    names = {slug, playlist.title} if playlist else {slug}
    body = _get("getPlaylists.view", timeout=20.0)
    for item in (body.get("playlists") or {}).get("playlist") or []:
        if item.get("name") in names and item.get("id"):
            return item["id"]
    return None


def playlist_item_ids(playlist_id: str) -> list[str]:
    body = _get("getPlaylist.view", {"id": playlist_id}, timeout=20.0)
    return [e["id"] for e in (body.get("playlist") or {}).get("entry") or [] if e.get("id")]


def other_playlist_filenames(crate_slugs: set[str]) -> set[str]:
    """File names of the songs on every playlist crate does not manage.
    Crate's own playlists are matched by name, as in find_playlist_for_slug."""
    if accounts.enabled():
        crate_ids = {item["id"] for item in _imported(set(crate_slugs)).values()}
        crate_names: set[str] = set()
    else:
        crate_ids = set()
        with db.get_conn() as conn:
            crate_names = set(crate_slugs) | {p.title for p in db.list_playlists(conn)}
    names: set[str] = set()
    body = _get("getPlaylists.view", timeout=20.0)
    for item in (body.get("playlists") or {}).get("playlist") or []:
        if item.get("name") in crate_names or item.get("id") in crate_ids or not item.get("id"):
            continue
        detail = _get("getPlaylist.view", {"id": item["id"]}, timeout=20.0)
        for entry in (detail.get("playlist") or {}).get("entry") or []:
            if entry.get("path"):
                if not _is_real_path(entry["path"]):
                    # Invented names would match no pool file, so every song
                    # would look unused.
                    raise LookupFailed(REPORT_REAL_PATH_HINT)
                names.add(entry["path"].replace("\\", "/").rsplit("/", 1)[-1])
    return names


def _favourite_names() -> set[str]:
    body = _get("getStarred2.view", timeout=30.0)
    names: set[str] = set()
    for song in (body.get("starred2") or {}).get("song") or []:
        if not song.get("path"):
            continue
        if not _is_real_path(song["path"]):
            raise LookupFailed(REPORT_REAL_PATH_HINT)
        names.add(song["path"].replace("\\", "/").rsplit("/", 1)[-1])
    return names


def favourite_filenames() -> set[str]:
    """Navidrome tells nobody, not even an admin, what other people have a
    heart on. With more than one account the answer would be incomplete."""
    if len(list_accounts()) > 1:
        raise LookupFailed("Navidrome doesn't show crate the favourites of its other users")
    return _favourite_names()


def carry_favourites(filename: str, item_id: str) -> int:
    """Only for crate's own account, see favourite_filenames."""
    if filename not in _favourite_names():
        return 0
    _get("star.view", {"id": item_id})
    return 1


def trigger_scan() -> None:
    """Best effort: Navidrome rescans on its own schedule anyway."""
    if not scan_configured():
        log.debug("Navidrome not configured -- skipping scan trigger")
        return
    try:
        _get("startScan.view", timeout=10.0)
    except LookupFailed as exc:
        log.warning("Navidrome scan trigger failed: %s", exc)


# --- the listen page: search, albums, streaming -------------------------------


def search_listen(term: str, limit: int = 12) -> dict[str, list]:
    """Songs, albums and artists across everything Navidrome has for this
    user, crate's own pool included."""
    result = _search(
        {"query": term, "songCount": limit, "albumCount": 8, "artistCount": 6}
    )
    return {
        "songs": [_track(s) for s in result.get("song") or []],
        "albums": [_album(a) for a in result.get("album") or []],
        "artists": [
            Artist(item_id=a["id"], name=a.get("name") or "", art_id=a.get("coverArt") or a["id"])
            for a in result.get("artist") or []
        ],
    }


def album_detail(album_id: str) -> tuple[Album, list[Track]]:
    album = _get("getAlbum.view", {"id": album_id}).get("album") or {}
    if not album.get("id"):
        raise LookupFailed("Navidrome returned no album")
    songs = sorted(
        album.get("song") or [],
        key=lambda s: (s.get("discNumber") or 1, s.get("track") or 0),
    )
    return _album(album), [_track(s) for s in songs]


def stream_request(item_id: str) -> tuple[str, dict, dict]:
    """How to GET the original audio (format=raw, no transcode) with httpx.
    Subsonic carries auth in the query string."""
    return _url("stream.view"), dict(_HEADERS), {**_auth_params(), "id": item_id, "format": "raw"}


async def _open(endpoint: str, params: dict, range_header: str | None):
    """A streaming GET for the browser. Returns (response, client); the
    caller closes both. The browser never sees Navidrome's address or login."""
    if not scan_configured():
        raise LookupFailed("Navidrome not configured")
    headers = {**_HEADERS, "Range": range_header} if range_header else dict(_HEADERS)
    client = httpx.AsyncClient(timeout=httpx.Timeout(15.0, read=None))
    try:
        req = client.build_request(
            "GET", _url(endpoint), headers=headers, params={**_auth_params(), **params}
        )
        resp = await client.send(req, stream=True)
    except httpx.HTTPError as exc:
        await client.aclose()
        raise LookupFailed(f"Navidrome request failed: {redact(exc)}") from None
    return resp, client


async def open_stream(item_id: str, range_header: str | None):
    return await _open("stream.view", {"id": item_id, "format": "raw"}, range_header)


async def open_art(item_id: str, range_header: str | None):
    return await _open("getCoverArt.view", {"id": item_id, "size": 600}, range_header)
