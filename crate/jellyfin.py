from __future__ import annotations

import logging
from pathlib import Path

import httpx

from .config import settings
from .media import Album, Artist, Candidate, LookupFailed, Track

log = logging.getLogger(__name__)


def _auth_headers() -> dict[str, str]:
    """Jellyfin 10.11+ rejects X-Emby-Token and ?api_key= unless legacy
    authorization is switched back on; the Authorization header works on
    every version."""
    return {"Authorization": f'MediaBrowser Token="{settings.jellyfin_api_key}"'}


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
                params={"userId": settings.jellyfin_user_id, "Limit": 2000},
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
    data = _get_json(
        "/Items",
        {
            "userId": settings.jellyfin_user_id,
            "IncludeItemTypes": "Playlist",
            "Recursive": "true",
            "Fields": "Path",
            "Limit": 1000,
        },
        timeout=30.0,
    )
    names: set[str] = set()
    for pl in data.get("Items", []):
        path = pl.get("Path") or ""
        if path.lower().endswith(".m3u") and Path(path).stem in crate_slugs:
            continue
        start = 0
        while True:
            page = _get_json(
                f"/Playlists/{pl['Id']}/Items",
                {
                    "userId": settings.jellyfin_user_id,
                    "Fields": "Path",
                    "StartIndex": start,
                    "Limit": 1000,
                },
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


# --- the listen page: search, albums, streaming -------------------------------

_LISTEN_FIELDS = "Path,ArtistItems,AlbumArtist,Album,AlbumId,RunTimeTicks,ProductionYear"


def _get_json(path: str, params: dict, timeout: float = 15.0) -> dict:
    if not is_configured():
        raise LookupFailed("Jellyfin not configured")
    url = f"{settings.jellyfin_url.rstrip('/')}{path}"
    try:
        with httpx.Client(timeout=timeout) as client:
            resp = client.get(url, headers=_auth_headers(), params=params)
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
