from __future__ import annotations

import logging
from pathlib import Path

import httpx

from ..config import settings
from .base import Candidate, LookupFailed, MediaServer

log = logging.getLogger(__name__)


class JellyfinServer(MediaServer):
    """Jellyfin, via its native Items API.

    Satisfies rule 1 of the adapter contract with server-side `ParentId`
    scoping: every candidate query names an allowlisted library, so crate's
    own library is not merely filtered out of the results, it is never in
    them.

    Rule 2 is satisfied for free -- Jellyfin reports the real path of every
    item, and Jellyfin resolves that same path from an m3u.

    Rule 4: RunTimeTicks are 100ns units, so durations are exact to the
    millisecond and `duration_precision_ms` stays 0.
    """

    name = "jellyfin"
    duration_precision_ms = 0

    def scan_capable(self) -> bool:
        """Deliberately looser than match_capable: scan-only setups with no
        JELLYFIN_USER_ID must keep working exactly as they always have."""
        return bool(settings.jellyfin_url and settings.jellyfin_api_key)

    def _user_scoped(self) -> bool:
        """Can address the user-scoped Items API at all.

        Sits between scan_capable and match_capable: the playlist lookups
        reconcile uses to verify a rewrite need a user id but no allowlist,
        since they ask about crate's own playlists rather than searching the
        user's library.
        """
        return self.scan_capable() and bool(settings.jellyfin_user_id)

    def match_capable(self) -> bool:
        """Additionally requires an allowlist of the user's own libraries,
        without which there is nothing safe to scope a search to -- and per
        rule 1, an unscoped search is not an option."""
        return self._user_scoped() and bool(settings.external_library_id_list)

    def unavailable_reason(self) -> str | None:
        if not settings.jellyfin_url or not settings.jellyfin_api_key:
            return "JELLYFIN_URL and JELLYFIN_API_KEY are not both set"
        if not settings.jellyfin_user_id:
            return "JELLYFIN_USER_ID is not set (the Items API is scoped to a user)"
        if not settings.external_library_id_list:
            return (
                "EXTERNAL_LIBRARY_IDS is empty -- crate will not search a library it "
                "has not been told is yours"
            )
        return None

    def translate_path(self, raw: str) -> Path:
        """Rewrite a Jellyfin-reported path through JELLYFIN_PATH_FROM/TO.

        Diagnostics only. Nothing safety-critical may depend on this: v0.2's
        two data-loss bugs were both prefix-math failures here. Ownership is
        decided by library id (see search_external), and m3u entries are
        written either relative (pool) or verbatim as Jellyfin reported them
        (external), so neither path needs translating.
        """
        if settings.jellyfin_path_from and raw.startswith(settings.jellyfin_path_from):
            raw = settings.jellyfin_path_to + raw[len(settings.jellyfin_path_from):]
        return Path(raw)

    def _parse_candidate(self, item: dict) -> Candidate | None:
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

    def search_external(self, title: str, limit: int = 25) -> list[Candidate]:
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
        if not self.match_capable():
            raise LookupFailed(self.unavailable_reason() or "Jellyfin not configured")

        base = settings.jellyfin_url.rstrip("/")
        url = f"{base}/Items"
        headers = {"X-Emby-Token": settings.jellyfin_api_key}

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
                cand = self._parse_candidate(item)
                if cand is not None:
                    results.append(cand)
        return results

    def get_item(self, item_id: str) -> dict | None:
        """Fetch one item by id. None means the server answered and does not
        have it; LookupFailed means we couldn't ask."""
        if not self._user_scoped():
            raise LookupFailed("Jellyfin not configured")
        base = settings.jellyfin_url.rstrip("/")
        try:
            with httpx.Client(timeout=15.0) as client:
                resp = client.get(
                    f"{base}/Users/{settings.jellyfin_user_id}/Items/{item_id}",
                    headers={"X-Emby-Token": settings.jellyfin_api_key},
                )
            if resp.status_code == 404:
                return None
            resp.raise_for_status()
            return resp.json()
        except httpx.HTTPError as exc:
            raise LookupFailed(f"Jellyfin item fetch failed: {exc}") from exc
        except ValueError as exc:
            raise LookupFailed(f"Jellyfin returned unparseable JSON: {exc}") from exc

    def playlist_item_ids(self, playlist_id: str) -> list[str]:
        """Ids of the tracks Jellyfin currently resolves for a playlist. Used
        to prove an m3u rewrite actually took effect before anything is
        deleted."""
        if not self._user_scoped():
            raise LookupFailed("Jellyfin not configured")
        base = settings.jellyfin_url.rstrip("/")
        try:
            with httpx.Client(timeout=20.0) as client:
                resp = client.get(
                    f"{base}/Playlists/{playlist_id}/Items",
                    headers={"X-Emby-Token": settings.jellyfin_api_key},
                    params={"userId": settings.jellyfin_user_id, "Limit": 2000},
                )
            resp.raise_for_status()
            return [i["Id"] for i in resp.json().get("Items", []) if i.get("Id")]
        except httpx.HTTPError as exc:
            raise LookupFailed(f"Jellyfin playlist fetch failed: {exc}") from exc
        except ValueError as exc:
            raise LookupFailed(f"Jellyfin returned unparseable JSON: {exc}") from exc

    def find_playlist_for_slug(self, slug: str) -> str | None:
        """The Jellyfin playlist item backed by <slug>.m3u, if it's indexed
        yet.

        Matched on the FILENAME, not the full path. Jellyfin reports its own
        namespace (/media/music-misc/...) while crate lives in another
        (/data/music-misc/...), and comparing those directly never matches --
        which silently made every verification time out. The basename is the
        one part both sides agree on.
        """
        if not self._user_scoped():
            raise LookupFailed("Jellyfin not configured")
        base = settings.jellyfin_url.rstrip("/")
        try:
            with httpx.Client(timeout=20.0) as client:
                resp = client.get(
                    f"{base}/Items",
                    headers={"X-Emby-Token": settings.jellyfin_api_key},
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

    def trigger_scan(self) -> None:
        """Kick off a Jellyfin library scan so newly-added tracks/playlists
        show up without waiting for the next scheduled scan. Best-effort: a
        failure here shouldn't fail the whole pull, since the scheduled
        Jellyfin scan will eventually pick the changes up anyway.
        """
        if not self.scan_capable():
            log.debug("Jellyfin not configured -- skipping scan trigger")
            return

        headers = {"X-Emby-Token": settings.jellyfin_api_key}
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
