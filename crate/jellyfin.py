from __future__ import annotations

import bisect
import logging
import time
from pathlib import Path

import httpx

from . import __version__, accounts, db
from .config import settings
from .media import Account, Album, Artist, Candidate, LookupFailed, Track

log = logging.getLogger(__name__)


def _auth_headers() -> dict[str, str]:
    """Jellyfin 10.11+ rejects X-Emby-Token and ?api_key= unless legacy
    authorization is switched back on; the Authorization header works on
    every version."""
    return {"Authorization": f'MediaBrowser Token="{settings.jellyfin_api_key}"'}


# --- accounts ------------------------------------------------------------------


def _account(user: dict) -> Account:
    policy = user.get("Policy") or {}
    return Account(id=user["Id"], name=user.get("Name") or "", admin=bool(policy.get("IsAdministrator")))


def list_accounts(include_disabled: bool = False) -> list[Account]:
    users = _get_json("/Users", {})
    return [
        _account(u)
        for u in users
        if u.get("Id") and (include_disabled or not (u.get("Policy") or {}).get("IsDisabled"))
    ]


def _open_to_anyone(user: dict) -> bool:
    """Whether this account has no password, so that its token proves nothing.
    Jellyfin's HasPassword is true for every account, so the only way to know is
    to try. Where failed tries lock an account, crate doesn't, and says yes."""
    if (user.get("Policy") or {}).get("LoginAttemptsBeforeLockout", -1) != -1:
        return True
    base = settings.jellyfin_url.rstrip("/")
    client_id = f'MediaBrowser Client="crate", Device="crate", DeviceId="crate-login", Version="{__version__}"'
    with httpx.Client(timeout=15.0) as client:
        resp = client.post(
            f"{base}/Users/AuthenticateByName",
            headers={"Authorization": client_id},
            json={"Username": user["Name"], "Pw": ""},
        )
        if resp.status_code in (400, 401, 403):
            return False
        resp.raise_for_status()
        client.post(
            f"{base}/Sessions/Logout",
            headers={"Authorization": f'{client_id}, Token="{resp.json()["AccessToken"]}"'},
        )
    return True


def token_account(name: str, token: str, salt: str) -> Account | None:
    if not token.isascii() or not token.isalnum():
        return None  # it goes inside a quoted header
    try:
        with httpx.Client(timeout=15.0) as client:
            resp = client.get(
                f"{settings.jellyfin_url.rstrip('/')}/Users/Me",
                headers={"Authorization": f'MediaBrowser Token="{token}"'},
            )
        # 400: a server's API key, which is nobody's.
        if resp.status_code in (400, 401, 403, 404):
            return None
        resp.raise_for_status()
        user = resp.json()
        return None if _open_to_anyone(user) else _account(user)
    except (httpx.HTTPError, ValueError, KeyError) as exc:
        raise LookupFailed(f"Jellyfin sign-in failed: {type(exc).__name__}") from None


def sign_in(name: str, password: str, private_ids) -> Account | None:
    """Check a password with Jellyfin. The token it hands back is only used
    here, to hide this person's older crate playlists (the API key can't
    change an existing playlist), and is logged out again."""
    base = settings.jellyfin_url.rstrip("/")
    client_id = f'MediaBrowser Client="crate", Device="crate", DeviceId="crate-login", Version="{__version__}"'
    try:
        with httpx.Client(timeout=15.0) as client:
            resp = client.post(
                f"{base}/Users/AuthenticateByName",
                headers={"Authorization": client_id},
                json={"Username": name, "Pw": password},
            )
            if resp.status_code in (400, 401, 403):
                return None
            resp.raise_for_status()
            body = resp.json()
            account = _account(body["User"])
            headers = {"Authorization": f'{client_id}, Token="{body["AccessToken"]}"'}
            try:
                for playlist_id in private_ids(account):
                    done = client.post(
                        f"{base}/Playlists/{playlist_id}", headers=headers, json={"IsPublic": False}
                    )
                    if done.status_code >= 400:
                        log.warning("couldn't make playlist %s private (%s)", playlist_id, done.status_code)
                    else:
                        accounts.mark_private(playlist_id)
            finally:
                client.post(f"{base}/Sessions/Logout", headers=headers)
    except (httpx.HTTPError, ValueError, KeyError) as exc:
        # The request carries the password: log the kind of failure only.
        raise LookupFailed(f"Jellyfin sign-in failed: {type(exc).__name__}") from None
    return account


def _user_for_slug(slug: str) -> str:
    """The Jellyfin user a crate playlist belongs to."""
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
    return (playlist.owner if playlist else "") or settings.jellyfin_user_id


def _user_for_playlist(playlist_id: str) -> str:
    with db.get_conn() as conn:
        row = conn.execute(
            "SELECT p.owner FROM native_playlists n JOIN playlists p ON p.slug = n.slug "
            "WHERE n.server_id = ?",
            (playlist_id,),
        ).fetchone()
    return (row["owner"] if row else "") or settings.jellyfin_user_id


def scan_configured() -> bool:
    """Enough config present to trigger a scan (what trigger_scan itself has
    always required). Deliberately looser than is_configured() -- scan-only
    setups with no JELLYFIN_USER_ID must keep working exactly as before."""
    return bool(settings.jellyfin_url and settings.jellyfin_api_key)


def is_configured() -> bool:
    """Search-capable: jellyfin_user_id is additionally required, because
    the Items endpoint is scoped to a user."""
    return scan_configured() and bool(settings.jellyfin_user_id)


def translate_path(raw: str) -> Path:
    """Rewrite a Jellyfin-reported path through JELLYFIN_PATH_FROM/TO.

    Diagnostics only. Nothing safety-critical may depend on this: v0.2's two
    data-loss bugs were both prefix-math failures here. Ownership is decided
    by library id (see the search in matching/reconcile), and m3u entries are
    written either relative (pool) or verbatim as Jellyfin reported them
    (external), so neither path needs translating.
    """
    if settings.jellyfin_path_from and raw.startswith(settings.jellyfin_path_from):
        raw = settings.jellyfin_path_to + raw[len(settings.jellyfin_path_from):]
    return Path(raw)


def _parse_candidate(item: dict) -> Candidate | None:
    path = item.get("Path")
    if not path or not item.get("Id"):
        return None
    artists = [a.get("Name") for a in item.get("ArtistItems", []) if a.get("Name")]
    ticks = item.get("RunTimeTicks")
    sources = item.get("MediaSources") or []
    return Candidate(
        item_id=item["Id"],
        server_path=path,
        title=item.get("Name") or "",
        # Full credit list, not just the first: the manual side commonly
        # lists several artists where crate's own tag has one.
        artist=", ".join(artists) if artists else item.get("AlbumArtist"),
        duration_ms=int(ticks // 10_000) if ticks else None,
        container=(sources[0].get("Container") if sources else None),
    )


def search_external(title: str, limit: int = 25) -> list[Candidate]:
    """Find audio items matching `title` in the user's OWN libraries.

    Scoped server-side to EXTERNAL_LIBRARY_IDS. crate's own library is
    never queried, so a self-match is not filtered out after the fact --
    it cannot occur. That is the whole point: v0.2 tried to recognise its
    own files from the paths in a global search result and got it wrong
    twice, in opposite directions.

    Raises LookupFailed on any transport or decode problem. An empty list
    means "searched successfully, found nothing"; it never means "couldn't
    ask".
    """
    library_ids = settings.external_library_id_list
    if not is_configured() or not library_ids:
        raise LookupFailed("no external libraries configured")

    base = settings.jellyfin_url.rstrip("/")
    url = f"{base}/Items"
    headers = _auth_headers()

    results: list[Candidate] = []
    for library_id in library_ids:
        params = {
            "userId": settings.jellyfin_user_id,
            "ParentId": library_id,
            "IncludeItemTypes": "Audio",
            "Recursive": "true",
            "searchTerm": title,
            "Fields": "Path,ArtistItems,MediaSources,RunTimeTicks",
            "Limit": limit,
        }
        try:
            with httpx.Client(timeout=15.0) as client:
                resp = client.get(url, headers=headers, params=params)
            resp.raise_for_status()
            items = resp.json().get("Items", [])
        except httpx.HTTPError as exc:
            raise LookupFailed(f"Jellyfin lookup failed: {exc}") from exc
        except ValueError as exc:  # malformed JSON
            raise LookupFailed(f"Jellyfin returned unparseable JSON: {exc}") from exc

        for item in items:
            cand = _parse_candidate(item)
            if cand is not None:
                results.append(cand)
    return results


def list_external_audio(page_size: int = 500) -> list[Candidate]:
    """Every audio item in the user's OWN libraries, for the fingerprint
    index. Same allowlist scoping as search_external, so crate's own files
    can never be indexed. Raises LookupFailed if any page can't be read: a
    partial listing would look like deleted items and drop them from the
    index."""
    library_ids = settings.external_library_id_list
    if not is_configured() or not library_ids:
        raise LookupFailed("no external libraries configured")

    url = f"{settings.jellyfin_url.rstrip('/')}/Items"
    results: list[Candidate] = []
    for library_id in library_ids:
        start = 0
        while True:
            params = {
                "userId": settings.jellyfin_user_id,
                "ParentId": library_id,
                "IncludeItemTypes": "Audio",
                "Recursive": "true",
                "Fields": "Path,ArtistItems,MediaSources,RunTimeTicks",
                "SortBy": "SortName",
                "StartIndex": start,
                "Limit": page_size,
            }
            try:
                with httpx.Client(timeout=60.0) as client:
                    resp = client.get(url, headers=_auth_headers(), params=params)
                resp.raise_for_status()
                data = resp.json()
            except httpx.HTTPError as exc:
                raise LookupFailed(f"Jellyfin listing failed: {exc}") from exc
            except ValueError as exc:
                raise LookupFailed(f"Jellyfin returned unparseable JSON: {exc}") from exc
            items = data.get("Items", [])
            for item in items:
                cand = _parse_candidate(item)
                if cand is not None:
                    results.append(cand)
            start += len(items)
            if not items or start >= int(data.get("TotalRecordCount") or 0):
                break
    return results


def _get_item(item_id: str) -> dict | None:
    """Fetch one raw item by id. None means the server answered and does not
    have it; LookupFailed means we couldn't ask."""
    if not is_configured():
        raise LookupFailed("Jellyfin not configured")
    base = settings.jellyfin_url.rstrip("/")
    try:
        with httpx.Client(timeout=15.0) as client:
            resp = client.get(
                f"{base}/Users/{settings.jellyfin_user_id}/Items/{item_id}",
                headers=_auth_headers(),
            )
        if resp.status_code == 404:
            return None
        resp.raise_for_status()
        return resp.json()
    except httpx.HTTPError as exc:
        raise LookupFailed(f"Jellyfin item fetch failed: {exc}") from exc
    except ValueError as exc:
        raise LookupFailed(f"Jellyfin returned unparseable JSON: {exc}") from exc


def get_track(item_id: str) -> Track | None:
    """One song, or None if the server doesn't have it (or it isn't a song
    with a file)."""
    item = _get_item(item_id)
    if item is None or item.get("Type") != "Audio" or not item.get("Path"):
        return None
    return _track(item)


def playlist_item_ids(playlist_item_id: str) -> list[str]:
    """Ids of the tracks Jellyfin currently resolves for a playlist. Used to
    prove an m3u rewrite actually took effect before anything is deleted."""
    if not is_configured():
        raise LookupFailed("Jellyfin not configured")
    base = settings.jellyfin_url.rstrip("/")
    try:
        with httpx.Client(timeout=20.0) as client:
            resp = client.get(
                f"{base}/Playlists/{playlist_item_id}/Items",
                headers=_auth_headers(),
                params={"userId": _user_for_playlist(playlist_item_id), "Limit": 2000},
            )
        resp.raise_for_status()
        return [i["Id"] for i in resp.json().get("Items", []) if i.get("Id")]
    except httpx.HTTPError as exc:
        raise LookupFailed(f"Jellyfin playlist fetch failed: {exc}") from exc
    except ValueError as exc:
        raise LookupFailed(f"Jellyfin returned unparseable JSON: {exc}") from exc


def other_playlist_filenames(crate_slugs: set[str]) -> set[str]:
    """File names of the songs on every playlist crate does not manage.

    Crate's own playlists are skipped on purpose: they are .m3u files that
    Jellyfin re-reads late, so a song just dropped from one would still show
    there and never get pruned. Everything else (playlists made in Jellyfin
    or any client) counts. Names, not paths, for the same reason as
    find_playlist_for_slug.
    """
    if not is_configured():
        raise LookupFailed("Jellyfin not configured")
    with db.get_conn() as conn:
        crate_native = db.native_server_ids(conn)
    names: set[str] = set()
    seen: set[str] = set()
    # A private playlist is only visible to its user, so ask as each of them.
    for user_id in _everyone():
        data = _get_json(
            "/Items",
            {
                "userId": user_id,
                "IncludeItemTypes": "Playlist",
                "Recursive": "true",
                "Fields": "Path",
                "Limit": 1000,
            },
            timeout=30.0,
        )
        for pl in data.get("Items", []):
            path = pl.get("Path") or ""
            if path.lower().endswith(".m3u") and Path(path).stem in crate_slugs:
                continue
            if pl.get("Id") in crate_native or pl.get("Id") in seen:
                continue
            seen.add(pl["Id"])
            start = 0
            while True:
                page = _get_json(
                    f"/Playlists/{pl['Id']}/Items",
                    {"userId": user_id, "Fields": "Path", "StartIndex": start, "Limit": 1000},
                    timeout=30.0,
                )
                items = page.get("Items", [])
                for item in items:
                    if item.get("Path"):
                        names.add(Path(item["Path"]).name)
                start += len(items)
                if not items or start >= page.get("TotalRecordCount", start):
                    break
    return names


def find_playlist_for_slug(slug: str) -> str | None:
    """The Jellyfin playlist item backed by <slug>.m3u, if it's indexed yet.

    Matched on the FILENAME, not the full path. Jellyfin reports its own
    namespace (/media/music-misc/...) while crate lives in another
    (/data/music-misc/...), and comparing those directly never matches --
    which silently made every verification time out. The basename is the
    one part both sides agree on.
    """
    if not is_configured():
        raise LookupFailed("Jellyfin not configured")
    if native_playlists():
        with db.get_conn() as conn:
            record = db.get_native_playlist(conn, slug)
        return record["server_id"] if record else None
    base = settings.jellyfin_url.rstrip("/")
    try:
        with httpx.Client(timeout=20.0) as client:
            resp = client.get(
                f"{base}/Items",
                headers=_auth_headers(),
                params={
                    "userId": settings.jellyfin_user_id,
                    "IncludeItemTypes": "Playlist",
                    "Recursive": "true",
                    "Fields": "Path",
                    "Limit": 500,
                },
            )
        resp.raise_for_status()
        suffix = f"/{slug}.m3u"
        for item in resp.json().get("Items", []):
            path = item.get("Path") or ""
            if path.endswith(suffix):
                return item["Id"]
        return None
    except httpx.HTTPError as exc:
        raise LookupFailed(f"Jellyfin playlist lookup failed: {exc}") from exc
    except ValueError as exc:
        raise LookupFailed(f"Jellyfin returned unparseable JSON: {exc}") from exc


def trigger_scan() -> None:
    """Kick off a Jellyfin library scan so newly-added tracks/playlists show
    up without waiting for the next scheduled scan. Best-effort: a failure
    here shouldn't fail the whole pull, since the scheduled Jellyfin scan
    will eventually pick the changes up anyway.
    """
    if not scan_configured():
        log.debug("Jellyfin not configured -- skipping scan trigger")
        return

    headers = _auth_headers()
    base = settings.jellyfin_url.rstrip("/")

    try:
        if settings.jellyfin_library_id:
            url = f"{base}/Items/{settings.jellyfin_library_id}/Refresh"
            params = {
                "Recursive": "true",
                "ImageRefreshMode": "Default",
                "MetadataRefreshMode": "Default",
            }
            with httpx.Client(timeout=10.0) as client:
                resp = client.post(url, headers=headers, params=params)
        else:
            url = f"{base}/Library/Refresh"
            with httpx.Client(timeout=10.0) as client:
                resp = client.post(url, headers=headers)
        resp.raise_for_status()
    except httpx.HTTPError as exc:
        log.warning("Jellyfin scan trigger failed: %s", exc)


def reread_tags(paths: list[Path]) -> int:
    """Make Jellyfin read these files' tags again; returns how many it
    couldn't be asked about. A library scan isn't enough: Jellyfin keeps the
    artist it already has unless told to replace a song's metadata. The item
    keeps its id, and with it play counts and playlist places. Raises
    LookupFailed if the library can't be listed."""
    if not scan_configured():
        return 0
    if not is_configured():
        raise LookupFailed("JELLYFIN_USER_ID isn't set, so the songs can't be looked up")
    ids = _audio_ids_by_name(fresh=True)
    params = {
        "MetadataRefreshMode": "FullRefresh",
        "ReplaceAllMetadata": "true",
        "ImageRefreshMode": "Default",
        "ReplaceAllImages": "false",
    }
    missed = failures_in_a_row = 0
    for path in paths:
        item_id = ids.get(path.name)
        if item_id is None or failures_in_a_row >= 3:
            missed += 1
            continue
        try:
            _send("POST", f"/Items/{item_id}/Refresh", params=params)
            failures_in_a_row = 0
        except LookupFailed as exc:
            log.warning("Jellyfin couldn't refresh %s: %s", path.name, exc)
            missed += 1
            failures_in_a_row += 1
    return missed


# --- favourites ----------------------------------------------------------------


def _favourite_names(user_id: str) -> set[str]:
    names: set[str] = set()
    start = 0
    while True:
        page = _get_json(
            "/Items",
            {
                "userId": user_id,
                "IncludeItemTypes": "Audio",
                "Recursive": "true",
                "Filters": "IsFavorite",
                "Fields": "Path",
                "StartIndex": start,
                "Limit": 1000,
            },
            timeout=30.0,
        )
        items = page.get("Items", [])
        names.update(Path(i["Path"]).name for i in items if i.get("Path"))
        start += len(items)
        if not items or start >= page.get("TotalRecordCount", start):
            return names


def _everyone() -> list[str]:
    users = [settings.jellyfin_user_id] + [a.id for a in list_accounts(include_disabled=True)]
    return list(dict.fromkeys(users))


def favourite_filenames() -> set[str]:
    return set().union(*(_favourite_names(user_id) for user_id in _everyone()))


def carry_favourites(filename: str, item_id: str) -> int:
    hearted = [user_id for user_id in _everyone() if filename in _favourite_names(user_id)]
    for user_id in hearted:
        _send("POST", f"/UserFavoriteItems/{item_id}", params={"userId": user_id})
    return len(hearted)


# --- the listen page: search, albums, streaming -------------------------------

_LISTEN_FIELDS = "Path,ArtistItems,AlbumArtist,Album,AlbumId,RunTimeTicks,ProductionYear"


class _NotFound(LookupFailed):
    """The server answered, and does not have it."""


def _get_json(path: str, params: dict, timeout: float = 15.0) -> dict:
    if not is_configured():
        raise LookupFailed("Jellyfin not configured")
    url = f"{settings.jellyfin_url.rstrip('/')}{path}"
    try:
        with httpx.Client(timeout=timeout) as client:
            resp = client.get(url, headers=_auth_headers(), params=params)
        if resp.status_code == 404:
            raise _NotFound(f"Jellyfin doesn't have {path}")
        resp.raise_for_status()
        return resp.json()
    except httpx.HTTPError as exc:
        raise LookupFailed(f"Jellyfin request failed: {exc}") from exc
    except ValueError as exc:
        raise LookupFailed(f"Jellyfin returned unparseable JSON: {exc}") from exc


def _ticks_to_ms(ticks: int | None) -> int | None:
    return int(ticks // 10_000) if ticks else None


def _track(item: dict) -> Track:
    artists = [a.get("Name") for a in item.get("ArtistItems", []) if a.get("Name")]
    return Track(
        item_id=item["Id"],
        path=item.get("Path"),
        title=item.get("Name") or "",
        artist=", ".join(artists) if artists else item.get("AlbumArtist"),
        album=item.get("Album"),
        duration_ms=_ticks_to_ms(item.get("RunTimeTicks")),
        art_id=item.get("AlbumId") or item["Id"],
    )


def _album(item: dict) -> Album:
    return Album(
        item_id=item["Id"],
        title=item.get("Name") or "",
        artist=item.get("AlbumArtist"),
        year=item.get("ProductionYear"),
        art_id=item["Id"],
    )


def search_listen(term: str, limit: int = 12) -> dict[str, list]:
    """Songs, albums and artists matching `term`.

    Not scoped to the external libraries: the listen page shows everything
    Jellyfin has, crate's own pool included, since a song crate downloaded
    is a song you own.
    """
    user = settings.jellyfin_user_id
    items = _get_json(
        "/Items",
        {
            "userId": user,
            "searchTerm": term,
            "IncludeItemTypes": "Audio,MusicAlbum",
            "Recursive": "true",
            "Fields": _LISTEN_FIELDS,
            "Limit": limit * 2,
        },
    ).get("Items", [])
    artists = _get_json(
        "/Artists", {"userId": user, "searchTerm": term, "Limit": 6}
    ).get("Items", [])
    return {
        "songs": [_track(i) for i in items if i.get("Type") == "Audio"][:limit],
        "albums": [_album(i) for i in items if i.get("Type") == "MusicAlbum"][:8],
        "artists": [Artist(item_id=i["Id"], name=i.get("Name") or "", art_id=i["Id"]) for i in artists],
    }


def album_detail(album_id: str) -> tuple[Album, list[Track]]:
    """An album and its songs, in disc and track order."""
    album = _get_json(f"/Users/{settings.jellyfin_user_id}/Items/{album_id}", {})
    songs = _get_json(
        "/Items",
        {
            "userId": settings.jellyfin_user_id,
            "ParentId": album_id,
            "IncludeItemTypes": "Audio",
            "Recursive": "true",
            "SortBy": "ParentIndexNumber,IndexNumber,SortName",
            "Fields": _LISTEN_FIELDS,
            "Limit": 500,
        },
    ).get("Items", [])
    return _album(album), [_track(i) for i in songs]


def stream_request(item_id: str) -> tuple[str, dict, dict]:
    """How to GET the original audio (no transcode) with plain httpx."""
    url = f"{settings.jellyfin_url.rstrip('/')}/Audio/{item_id}/stream"
    return url, _auth_headers(), {"static": "true"}


async def open_stream(item_id: str, range_header: str | None):
    return await _open_proxy(f"/Audio/{item_id}/stream", {"static": "true"}, range_header)


async def open_art(item_id: str, range_header: str | None):
    return await _open_proxy(
        f"/Items/{item_id}/Images/Primary", {"maxWidth": 600, "quality": 85}, range_header
    )


async def _open_proxy(path: str, params: dict | None, range_header: str | None):
    """Open a streaming GET to Jellyfin for the browser. Returns the
    response and its client; the caller must close both. The browser never
    sees Jellyfin's address or key -- both stay here."""
    if not scan_configured():
        raise LookupFailed("Jellyfin not configured")
    headers = _auth_headers()
    if range_header:
        headers["Range"] = range_header
    client = httpx.AsyncClient(timeout=httpx.Timeout(15.0, read=None))
    try:
        req = client.build_request(
            "GET", f"{settings.jellyfin_url.rstrip('/')}{path}", headers=headers, params=params
        )
        resp = await client.send(req, stream=True)
    except httpx.HTTPError as exc:
        await client.aclose()
        raise LookupFailed(f"Jellyfin request failed: {exc}") from exc
    return resp, client


# --- native playlists ---------------------------------------------------------
#
# Jellyfin can't edit a playlist that is an .m3u file, so crate keeps its
# playlists as real Jellyfin playlists and talks to them through the API.

_IDS_PER_CALL = 100
_PUBLISH_WAIT_SECONDS = 90
_NAME_IDS: dict = {"at": 0.0, "ids": {}}


def native_playlists() -> bool:
    return settings.jellyfin_native_playlists and is_configured()


def _send(method: str, path: str, *, params: dict | None = None, json_body: dict | None = None) -> httpx.Response:
    url = f"{settings.jellyfin_url.rstrip('/')}{path}"
    try:
        with httpx.Client(timeout=30.0) as client:
            resp = client.request(method, url, headers=_auth_headers(), params=params, json=json_body)
        resp.raise_for_status()
        return resp
    except httpx.HTTPError as exc:
        raise LookupFailed(f"Jellyfin request failed: {exc}") from exc


def _audio_ids_by_name(*, fresh: bool = False) -> dict[str, str]:
    """File name -> item id for every song the server has. Names, not paths,
    because the two sides mount the files at different places. Cached for a
    moment so a run of playlist updates asks once."""
    if not fresh and time.monotonic() - _NAME_IDS["at"] < 30:
        return _NAME_IDS["ids"]
    ids: dict[str, str] = {}
    start = 0
    while True:
        page = _get_json(
            "/Items",
            {
                "userId": settings.jellyfin_user_id,
                "IncludeItemTypes": "Audio",
                "Recursive": "true",
                "Fields": "Path",
                "StartIndex": start,
                "Limit": 5000,
            },
            timeout=60.0,
        )
        items = page.get("Items", [])
        for item in items:
            if item.get("Path"):
                ids[Path(item["Path"]).name] = item["Id"]
        start += len(items)
        if not items or start >= page.get("TotalRecordCount", start):
            break
    _NAME_IDS.update(at=time.monotonic(), ids=ids)
    return ids


def _visible(ids: list[str], user_id: str) -> list[str]:
    """The ids this user is allowed to see. Jellyfin leaves the others out of
    their playlists, which must not look like someone removing them."""
    if user_id == settings.jellyfin_user_id or not ids:
        return ids
    seen: set[str] = set()
    for i in range(0, len(ids), _IDS_PER_CALL):
        page = _get_json("/Items", {"userId": user_id, "ids": ",".join(ids[i : i + _IDS_PER_CALL])})
        seen.update(item["Id"] for item in page.get("Items", []))
    return [i for i in ids if i in seen]


def _playlist_entries(playlist_id: str, user_id: str) -> list[dict]:
    """(item id, entry id) for each row of a playlist, in order. Raises
    LookupFailed; a 404 means the playlist is gone."""
    out: list[dict] = []
    start = 0
    while True:
        page = _get_json(
            f"/Playlists/{playlist_id}/Items",
            {"userId": user_id, "StartIndex": start, "Limit": 1000},
            timeout=30.0,
        )
        items = page.get("Items", [])
        out.extend({"id": i["Id"], "entry": i.get("PlaylistItemId")} for i in items if i.get("Id"))
        start += len(items)
        if not items or start >= page.get("TotalRecordCount", start):
            return out


def _resolve_ids(rows: list[dict]) -> tuple[list[str], list[dict]]:
    """Server ids for a playlist's rows, in order, plus the pool rows the
    server doesn't know yet."""
    by_name = _audio_ids_by_name()
    ids: list[str] = []
    missing: list[dict] = []
    for row in rows:
        if row["source"] == "external":
            item_id = row.get("server_item_id")
        else:
            item_id = by_name.get(Path(row["path"]).name) if row.get("path") else None
        if item_id:
            if item_id not in ids:
                ids.append(item_id)
        elif row["source"] == "pool":
            missing.append(row)
    return ids, missing


def _add_entries(playlist_id: str, user_id: str, ids: list[str], position: int | None = None) -> None:
    for i in range(0, len(ids), _IDS_PER_CALL):
        params: dict = {"ids": ",".join(ids[i : i + _IDS_PER_CALL]), "userId": user_id}
        if position is not None:
            params["position"] = position + i
        _send("POST", f"/Playlists/{playlist_id}/Items", params=params)


def _remove_entries(playlist_id: str, entries: list[dict]) -> None:
    rows = list(dict.fromkeys(e["entry"] for e in entries if e["entry"]))
    for i in range(0, len(rows), _IDS_PER_CALL):
        _send(
            "DELETE",
            f"/Playlists/{playlist_id}/Items",
            params={"entryIds": ",".join(rows[i : i + _IDS_PER_CALL])},
        )


def _staying(current: list[str], wanted: list[str]) -> set[str]:
    """The songs that can stay where they are: the longest run of `current`
    that is already in the wanted order. A song listed twice never counts,
    because Jellyfin can only remove both."""
    place = {song: i for i, song in enumerate(wanted)}
    once = [s for s in current if s in place and current.count(s) == 1] if len(set(current)) < len(current) else [
        s for s in current if s in place
    ]
    tails: list[int] = []  # places, the smallest last place of a run of each length
    ends: list[int] = []  # the same as indexes into `once`
    previous = [-1] * len(once)
    for i, song in enumerate(once):
        at = bisect.bisect_left(tails, place[song])
        if at:
            previous[i] = ends[at - 1]
        tails[at:at + 1] = [place[song]]
        ends[at:at + 1] = [i]
    kept: set[str] = set()
    i = ends[-1] if ends else -1
    while i >= 0:
        kept.add(once[i])
        i = previous[i]
    return kept


def _rearrange(playlist_id: str, user_id: str, current: list[dict], ids: list[str]) -> None:
    """Turn a playlist into `ids` by changing only what differs, so that
    nobody finds it empty in between and a failure halfway costs little.
    Jellyfin lets only the owner move a song, so a moved one is taken off and
    put back in its new place."""
    stay = _staying([c["id"] for c in current], ids)
    _remove_entries(playlist_id, [c for c in current if c["id"] not in stay])
    at = 0
    while at < len(ids):
        end = at
        while end < len(ids) and ids[end] not in stay:
            end += 1
        last = end == len(ids)
        _add_entries(playlist_id, user_id, ids[at:end], None if last else at)
        at = end + 1

    # Jellyfin before 12 puts everything at the end. Then the part from the
    # first wrong song on is written again.
    now = _playlist_entries(playlist_id, user_id)
    same = 0
    while same < min(len(now), len(ids)) and now[same]["id"] == ids[same]:
        same += 1
    if same < len(now) or same < len(ids):
        _remove_entries(playlist_id, now[same:])
        _add_entries(playlist_id, user_id, ids[same:])


def sync_playlist(slug: str, title: str, rows: list[dict]) -> None:
    """Make the server's playlist for `slug` hold exactly `rows`, in order,
    creating it the first time. Songs crate just downloaded may not be in the
    library yet: a scan is started and we wait a little for them. Songs still
    unknown after that are left out until the next update."""
    ids, missing = _resolve_ids(rows)
    if missing:
        trigger_scan()
        deadline = time.monotonic() + _PUBLISH_WAIT_SECONDS
        while missing and time.monotonic() < deadline:
            time.sleep(5)
            _audio_ids_by_name(fresh=True)
            ids, missing = _resolve_ids(rows)
        if missing:
            log.warning("%s: %d song(s) not in Jellyfin yet, left out for now", slug, len(missing))

    user_id = _user_for_slug(slug)
    ids = _visible(ids, user_id)
    with db.get_conn() as conn:
        record = db.get_native_playlist(conn, slug)
    playlist_id = record["server_id"] if record else None
    old_ids = record["last_ids"] if record else []
    current: list[dict] = []
    if playlist_id:
        try:
            current = _playlist_entries(playlist_id, user_id)
        except _NotFound:
            # Deleted on the server: make it again. Any other failure is raised,
            # or a hiccup would leave the old one behind beside a second copy.
            playlist_id = None

    if playlist_id is None:
        body = {
            "Name": title,
            "Ids": ids[:_IDS_PER_CALL],
            "UserId": user_id,
            "MediaType": "Audio",
        }
        # Jellyfin makes a playlist public unless told otherwise.
        if accounts.enabled() or user_id != settings.jellyfin_user_id:
            body["IsPublic"] = False
        resp = _send("POST", "/Playlists", json_body=body)
        playlist_id = resp.json()["Id"]
        if body.get("IsPublic") is False:
            accounts.mark_private(playlist_id)
        with db.get_conn() as conn:
            db.set_native_playlist(conn, slug, playlist_id, [], settled=False)
        rest = ids[_IDS_PER_CALL:]
    elif [c["id"] for c in current] == ids:
        rest = []
    else:
        # Half-way through, the server's list is not what crate meant to put
        # there; flag it so nobody reads that as someone removing songs.
        with db.get_conn() as conn:
            db.set_native_playlist(conn, slug, playlist_id, old_ids, settled=False)
        _rearrange(playlist_id, user_id, current, ids)
        rest = []
    _add_entries(playlist_id, user_id, rest)
    with db.get_conn() as conn:
        db.set_native_playlist(conn, slug, playlist_id, ids)


def native_changes(slug: str) -> tuple[list[Track], list[Track]]:
    """(added, removed) since crate last updated the playlist: songs somebody
    put on it in Jellyfin, and songs crate put there that somebody took off.
    Removals are only reported when the last update finished, because a
    half-done one leaves songs missing that nobody removed."""
    with db.get_conn() as conn:
        record = db.get_native_playlist(conn, slug)
    if record is None:
        return [], []
    ours = _visible(record["last_ids"], _user_for_slug(slug))
    now = [e["id"] for e in _playlist_entries(record["server_id"], _user_for_slug(slug))]
    added = [t for t in (get_track(i) for i in now if i not in set(ours)) if t is not None]
    removed = []
    if record["settled"]:
        removed = [t for t in (get_track(i) for i in ours if i not in set(now)) if t is not None]
    return added, removed


def delete_native_playlist(slug: str) -> None:
    with db.get_conn() as conn:
        record = db.get_native_playlist(conn, slug)
        db.delete_native_playlist(conn, slug)
    if record is not None:
        try:
            _send("DELETE", f"/Items/{record['server_id']}")
        except LookupFailed as exc:
            log.warning("couldn't delete %s's Jellyfin playlist: %s", slug, exc)
