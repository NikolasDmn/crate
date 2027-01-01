"""The media-server seam: what the rest of crate may ask of the server that
plays its music, and the plain shapes the answers come back in.

crate talks to one server at a time, chosen by MEDIA_SERVER. Each backend is a
module (`jellyfin.py`, `navidrome.py`) with the functions listed on `MediaServer`. Everything
else imports this module, never a backend, so adding a server means writing
one module and registering it in `backend()`.

Backends translate; they never decide. What counts as the same recording,
what may be deleted and what proof is needed first all live in `matching.py`,
`core.py` and `reconcile.py` and behave the same on every server.
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
from types import ModuleType
from typing import Protocol

from .config import settings


class LookupFailed(Exception):
    """A lookup could not be completed.

    Deliberately distinct from "no candidates". Conflating the two is how
    v0.2.2 silently disabled itself: every lookup was failing, which read
    identically to "found no duplicates". Callers must treat this as
    "unknown" and never as "confirmed absent".
    """


@dataclass
class Candidate:
    """One audio item from an allowlisted external library.

    Construction is only possible from an allowlisted-library query, so a
    Candidate is by definition not one of crate's own files.
    """

    item_id: str
    server_path: str
    title: str
    artist: str | None
    duration_ms: int | None
    container: str | None


@dataclass
class Track:
    """A song on the server, for the listen page and playlist adds."""

    item_id: str
    path: str | None
    title: str
    artist: str | None
    album: str | None
    duration_ms: int | None
    # Id to ask for cover art with. Often the album's, not the song's.
    art_id: str


@dataclass
class Album:
    item_id: str
    title: str
    artist: str | None
    year: int | None
    art_id: str


@dataclass
class Artist:
    item_id: str
    name: str
    art_id: str


@dataclass
class Account:
    """A person with a login on the media server."""

    id: str
    name: str
    admin: bool = False


class MediaServer(Protocol):
    """The functions a backend module provides. Every network failure is
    raised as LookupFailed; "not found" is a return value (None or [])."""

    def scan_configured(self) -> bool:
        """Enough config to trigger a scan."""

    def is_configured(self) -> bool:
        """Enough config to search and list as well."""

    def trigger_scan(self) -> None:
        """Ask the server to pick up new files. Best effort, never raises."""

    def sign_in(self, name: str, password: str, private_ids) -> Account | None:
        """The account, or None if the name or password is wrong. Keeps
        neither. `private_ids(account)` lists the server playlists to hide
        from other people, for a server where only their user can."""

    def token_account(self, name: str, token: str, salt: str) -> Account | None:
        """Whose sign-in this is, or None if this server doesn't accept it.
        It is what the phone app holds instead of a password: a Jellyfin
        access token, or a salted Subsonic token (with `name` and `salt`)."""

    def list_accounts(self, include_disabled: bool = False) -> list[Account]:
        """The server's users."""

    def search_external(self, title: str, limit: int = 25) -> list[Candidate]:
        """Songs matching `title` in the user's OWN libraries only
        (EXTERNAL_LIBRARY_IDS), scoped server-side so crate's own files can
        never be in the answer."""

    def list_external_audio(self) -> list[Candidate]:
        """Every song in the user's own libraries, for the fingerprint
        index. All or nothing: a partial listing raises."""

    def get_track(self, item_id: str) -> Track | None:
        """One song, or None if the server doesn't have it."""

    def find_playlist_for_slug(self, slug: str) -> str | None:
        """The server's playlist id for crate's <slug>.m3u, once indexed."""

    def playlist_item_ids(self, playlist_id: str) -> list[str]:
        """Song ids the server currently resolves for a playlist."""

    def other_playlist_filenames(self, crate_slugs: set[str]) -> set[str]:
        """File names of every song on any playlist that crate does not
        manage (crate's own are the ones named in `crate_slugs`). Used to
        keep a pool file that someone put on a playlist by hand. All or
        nothing: a partial listing raises."""

    def favourite_filenames(self) -> set[str]:
        """File names of every song anyone has a heart on. All or nothing: a
        favourite that can't be seen raises."""

    def carry_favourites(self, filename: str, item_id: str) -> int:
        """Put a heart on `item_id` for everyone who has one on the song in
        the file `filename`. Returns how many people that is."""

    def search_listen(self, term: str, limit: int = 12) -> dict[str, list]:
        """{"songs": [Track], "albums": [Album], "artists": [Artist]},
        across everything the server has."""

    def album_detail(self, album_id: str) -> tuple[Album, list[Track]]:
        """An album and its songs in disc and track order."""

    async def open_stream(self, item_id: str, range_header: str | None):
        """Open the original audio for the browser. Returns (response,
        client); the caller closes both."""

    async def open_art(self, item_id: str, range_header: str | None):
        """Same, for cover art, sized for the listen page."""

    def stream_request(self, item_id: str) -> tuple[str, dict, dict]:
        """(url, headers, params) for a plain GET of the original audio,
        for the fingerprinter."""


def backend() -> ModuleType:
    # Imported here so a backend can import this module.
    name = settings.media_server.strip().lower()
    if name == "navidrome":
        from . import navidrome

        return navidrome
    if name in ("", "jellyfin"):
        from . import jellyfin

        return jellyfin
    raise ValueError(f"MEDIA_SERVER must be 'jellyfin' or 'navidrome', not {name!r}")


def scan_configured() -> bool:
    return backend().scan_configured()


def is_configured() -> bool:
    return backend().is_configured()


def trigger_scan() -> None:
    backend().trigger_scan()


def reread_tags(paths: list[Path]) -> int:
    """Have the server pick up changed tags in files it already knows. Returns
    how many it couldn't be asked about. Raises LookupFailed."""
    fn = getattr(backend(), "reread_tags", None)
    if fn:
        return fn(paths)
    trigger_scan()  # Navidrome sees a changed file when it scans
    return 0


def sign_in(name: str, password: str, private_ids) -> Account | None:
    return backend().sign_in(name, password, private_ids)


def token_account(name: str, token: str, salt: str) -> Account | None:
    return backend().token_account(name, token, salt)


def list_accounts(include_disabled: bool = False) -> list[Account]:
    return backend().list_accounts(include_disabled)


def assign_owner(slug: str) -> None:
    """Give crate's playlist to its owner on a server that can't be told when
    it is made (Navidrome, which imports the .m3u). Best effort."""
    fn = getattr(backend(), "assign_owner", None)
    if fn:
        fn(slug)


def forget_playlist(slug: str) -> None:
    """Drop a server's own copy of a playlist crate is removing, if it keeps
    one apart from the file."""
    fn = getattr(backend(), "forget_playlist", None)
    if fn:
        fn(slug)


def search_external(title: str, limit: int = 25) -> list[Candidate]:
    return backend().search_external(title, limit)


def list_external_audio() -> list[Candidate]:
    return backend().list_external_audio()


def get_track(item_id: str) -> Track | None:
    return backend().get_track(item_id)


def find_playlist_for_slug(slug: str) -> str | None:
    return backend().find_playlist_for_slug(slug)


def playlist_item_ids(playlist_id: str) -> list[str]:
    return backend().playlist_item_ids(playlist_id)


def other_playlist_filenames(crate_slugs: set[str]) -> set[str]:
    return backend().other_playlist_filenames(crate_slugs)


def favourite_filenames() -> set[str]:
    return backend().favourite_filenames()


def carry_favourites(filename: str, item_id: str) -> int:
    return backend().carry_favourites(filename, item_id)


def search_listen(term: str, limit: int = 12) -> dict[str, list]:
    return backend().search_listen(term, limit)


def album_detail(album_id: str) -> tuple[Album, list[Track]]:
    return backend().album_detail(album_id)


async def open_stream(item_id: str, range_header: str | None):
    return await backend().open_stream(item_id, range_header)


async def open_art(item_id: str, range_header: str | None):
    return await backend().open_art(item_id, range_header)


def stream_request(item_id: str) -> tuple[str, dict, dict]:
    return backend().stream_request(item_id)


# Native playlists: a backend that can keep playlists itself (Jellyfin) offers
# these; others keep reading crate's .m3u files.


def native_playlists() -> bool:
    fn = getattr(backend(), "native_playlists", None)
    return bool(fn and fn())


def sync_playlist(slug: str, title: str, rows: list[dict]) -> None:
    backend().sync_playlist(slug, title, rows)


def native_changes(slug: str) -> tuple[list[Track], list[Track]]:
    return backend().native_changes(slug)


def delete_native_playlist(slug: str) -> None:
    if native_playlists():
        backend().delete_native_playlist(slug)
