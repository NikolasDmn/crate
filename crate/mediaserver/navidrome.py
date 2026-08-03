"""Navidrome, via the Subsonic API.

Two things about Navidrome shape this adapter, both verified against its
source rather than assumed:

**Search can be scoped server-side.** `search3` accepts `musicFolderId`,
which Navidrome turns into a `library_id` filter on the query
(`server/subsonic/searching.go`). That is the same structural guarantee
Jellyfin's `ParentId` gives, so rule 1 of the adapter contract is satisfied
the same way on both backends, and crate's pool simply must be its own
Navidrome library. Multiple libraries require Navidrome >= 0.58.

**Paths are fake by default.** `server/subsonic/helpers.go` reports
`mf.AbsolutePath()` only when the *player* has "Report Real Path" enabled;
otherwise it synthesises `AlbumArtist/Album/NN - Title.suffix` from tags. A
synthesised path resolves to nothing, and writing one into an m3u would
produce a playlist entry that silently disappears. Rule 2 says an adapter
that cannot obtain a real path drops the candidate rather than guessing, so
that is what this does -- and the test is simply whether the path is
absolute, since the fake form never is.
"""

from __future__ import annotations

import hashlib
import logging
import secrets

import httpx

from ..config import settings
from .base import Candidate, LookupFailed, MediaServer

log = logging.getLogger(__name__)

_API_VERSION = "1.16.1"
_CLIENT_NAME = "crate"

REPORT_REAL_PATH_HINT = (
    "Navidrome is reporting synthesised paths instead of real ones. In Navidrome, "
    "open Settings -> Players, find the 'crate' player and enable 'Report Real Path'. "
    "Until then crate will not match tracks against your library, because it cannot "
    "write a playlist entry Navidrome would resolve."
)


class NavidromeServer(MediaServer):
    name = "navidrome"
    #: Subsonic reports whole seconds (`child.Duration = int32(mf.Duration)`),
    #: truncated. Core subtracts this from every duration bound, so Navidrome
    #: matches strictly less than Jellyfin rather than more.
    duration_precision_ms = 1000

    def __init__(self) -> None:
        # One warning per process, not one per track. A missing Report Real
        # Path setting would otherwise produce a line per pool file per run.
        self._warned_about_paths = False

    def scan_capable(self) -> bool:
        return bool(
            settings.navidrome_url
            and settings.navidrome_username
            and settings.navidrome_password
        )

    def match_capable(self) -> bool:
        """Additionally requires the library allowlist: without it there is
        nothing to scope a search to, and per rule 1 an unscoped search is
        not an option."""
        return self.scan_capable() and bool(settings.external_library_id_list)

    def unavailable_reason(self) -> str | None:
        if not settings.navidrome_url:
            return "NAVIDROME_URL is not set"
        if not settings.navidrome_username or not settings.navidrome_password:
            return "NAVIDROME_USERNAME and NAVIDROME_PASSWORD are not both set"
        if not settings.external_library_id_list:
            return (
                "EXTERNAL_LIBRARY_IDS is empty -- set it to the Navidrome library ids "
                "holding your own music (crate's pool must be a separate library)"
            )
        return None

    def _auth_params(self) -> dict:
        """Standard Subsonic token auth: a fresh salt per request, and
        md5(password + salt) so the password never crosses the wire."""
        salt = secrets.token_hex(8)
        token = hashlib.md5(
            (settings.navidrome_password + salt).encode("utf-8")
        ).hexdigest()
        return {
            "u": settings.navidrome_username,
            "t": token,
            "s": salt,
            "v": _API_VERSION,
            "c": _CLIENT_NAME,
            "f": "json",
        }

    def _get(self, endpoint: str, params: dict, timeout: float = 15.0) -> dict:
        """One Subsonic call, returning the `subsonic-response` body.

        Subsonic reports its own errors inside an HTTP 200, so a naive
        `raise_for_status()` reads a refused request as a successful one that
        found nothing. That is exactly the conflation rule 3 forbids, and
        exactly what silently disabled dedupe for the whole of v0.2.2, so the
        envelope is checked explicitly.
        """
        url = f"{settings.navidrome_url.rstrip('/')}/rest/{endpoint}"
        try:
            with httpx.Client(timeout=timeout) as client:
                resp = client.get(url, params={**self._auth_params(), **params})
            resp.raise_for_status()
            body = resp.json().get("subsonic-response") or {}
        except httpx.HTTPError as exc:
            raise LookupFailed(f"Navidrome request to {endpoint} failed: {exc}") from exc
        except ValueError as exc:
            raise LookupFailed(f"Navidrome returned unparseable JSON: {exc}") from exc

        if body.get("status") != "ok":
            error = body.get("error") or {}
            raise LookupFailed(
                f"Navidrome refused {endpoint}: "
                f"{error.get('message') or 'unknown error'} (code {error.get('code')})"
            )
        return body

    def _parse_song(self, song: dict) -> Candidate | None:
        item_id = song.get("id")
        path = song.get("path")
        if not item_id or not path:
            return None

        if not path.startswith("/"):
            # A synthesised path. Dropping the candidate is the only safe
            # move: it cannot be verified and cannot be written to an m3u.
            if not self._warned_about_paths:
                self._warned_about_paths = True
                log.warning(REPORT_REAL_PATH_HINT)
            return None

        duration = song.get("duration")
        return Candidate(
            item_id=item_id,
            server_path=path,
            title=song.get("title") or "",
            artist=song.get("artist") or song.get("albumArtist"),
            duration_ms=int(duration) * 1000 if duration else None,
            container=(song.get("suffix") or "").lower() or None,
        )

    def search_external(self, title: str, limit: int = 25) -> list[Candidate]:
        """Songs matching `title` in the user's OWN libraries.

        Scoped server-side by musicFolderId, so crate's own library is never
        searched and a self-match cannot be returned to be filtered out
        afterwards.
        """
        if not self.match_capable():
            raise LookupFailed(self.unavailable_reason() or "Navidrome not configured")

        body = self._get(
            "search3.view",
            {
                "query": title,
                "songCount": limit,
                "albumCount": 0,
                "artistCount": 0,
                # Repeated once per library; httpx expands the list into
                # musicFolderId=A&musicFolderId=B.
                "musicFolderId": settings.external_library_id_list,
            },
        )

        songs = (body.get("searchResult3") or {}).get("song") or []
        results = []
        for song in songs:
            cand = self._parse_song(song)
            if cand is not None:
                results.append(cand)
        return results

    def find_playlist_for_slug(self, slug: str) -> str | None:
        """The Navidrome playlist imported from <slug>.m3u, if it has been
        indexed yet.

        Matched on name. crate writes `#PLAYLIST:<slug>` into every m3u and
        Navidrome's parser takes the name from that directive verbatim
        (`core/playlists/parse_m3u.go`), so the name is crate's to set rather
        than something to infer from a path.
        """
        if not self.scan_capable():
            raise LookupFailed("Navidrome not configured")

        body = self._get("getPlaylists.view", {}, timeout=20.0)
        playlists = (body.get("playlists") or {}).get("playlist") or []
        for playlist in playlists:
            if playlist.get("name") == slug and playlist.get("id"):
                return playlist["id"]
        return None

    def playlist_item_ids(self, playlist_id: str) -> list[str]:
        if not self.scan_capable():
            raise LookupFailed("Navidrome not configured")

        body = self._get("getPlaylist.view", {"id": playlist_id}, timeout=20.0)
        entries = (body.get("playlist") or {}).get("entry") or []
        return [e["id"] for e in entries if e.get("id")]

    def trigger_scan(self) -> None:
        """Best-effort rescan nudge. Navidrome picks new files up on its own
        schedule anyway, so a failure here must not fail a pull."""
        if not self.scan_capable():
            log.debug("Navidrome not configured -- skipping scan trigger")
            return
        try:
            self._get("startScan.view", {}, timeout=10.0)
        except LookupFailed as exc:
            log.warning("Navidrome scan trigger failed: %s", exc)
