from __future__ import annotations

import contextlib
import logging
import socket
import unicodedata
from pathlib import Path

import musicbrainzngs

from . import audiofile, matching
from .config import settings
from .downloader import DownloadedTrack

log = logging.getLogger(__name__)

musicbrainzngs.set_useragent("crate", "0.1", settings.musicbrainz_contact)


def split_title(raw: str) -> tuple[str | None, str]:
    """Best-effort 'Artist - Title' split. Falls back to the raw title."""
    for sep in (" - ", " – ", " — "):
        if sep in raw:
            left, right = raw.split(sep, 1)
            left, right = left.strip(), right.strip()
            if left and right:
                return left, right
    return None, raw


def spelling_key(name: str) -> str:
    """A name without case, punctuation, spacing or Latin accents. Keeps every
    script, unlike matching.normalize."""
    decomposed = unicodedata.normalize("NFKD", name)
    return "".join(c for c in decomposed.casefold() if c.isalnum() and not "\u0300" <= c <= "\u036f")


def apply_basic_tags(track: DownloadedTrack) -> None:
    """Quick-and-dirty tag pass: title, artist, track number.

    The artist is the one YouTube credits, else the uploading channel, else
    the one an "Artist - Title" title names. The title's first part never
    outranks the channel: it is as often "Nightcore", an album or the song.
    The choice is left on `track.artist`, so the database records what the
    file says.
    """
    parsed_artist, parsed_title = split_title(track.title)
    if track.credited:
        artist = track.credited
        # A dash is only an "Artist - " prefix if it names this artist;
        # otherwise it belongs to the title ("Song - Remastered").
        prefixed = parsed_artist and (
            spelling_key(parsed_artist) == spelling_key(artist)
            or matching.artists_overlap(parsed_artist, artist)
        )
    else:
        artist = track.artist or parsed_artist
        prefixed = bool(parsed_artist)
    title = parsed_title if prefixed else track.title
    track.artist = artist

    tags = {audiofile.TITLE: title, audiofile.ARTIST: artist or "Unknown Artist"}
    if track.track_number:
        tags[audiofile.TRACK] = str(track.track_number)
    audiofile.write_tags(track.path, **tags)


@contextlib.contextmanager
def _timeout(seconds: float):
    old = socket.getdefaulttimeout()
    socket.setdefaulttimeout(seconds)
    try:
        yield
    finally:
        socket.setdefaulttimeout(old)


def enrich_with_musicbrainz(track: DownloadedTrack) -> None:
    """Take MusicBrainz's spelling of the artist, if it is the same artist.

    Never a different one: the search matches any of its words, and the top
    hit always scores 100 however poor it is, so it may be another song or a
    cover. Silently does nothing on any failure.
    """
    if not settings.musicbrainz_lookup or not track.artist:
        return

    parsed_artist, parsed_title = split_title(track.title)
    query_title = parsed_title if parsed_artist else track.title

    try:
        with _timeout(settings.musicbrainz_timeout_seconds):
            result = musicbrainzngs.search_recordings(
                recording=query_title, artist=track.artist, limit=1
            )
    except Exception as exc:  # noqa: BLE001 -- best-effort, never blocks the batch
        log.debug("musicbrainz lookup failed for %r: %s", track.title, exc)
        return

    recordings = result.get("recording-list") or []
    credits = recordings[0].get("artist-credit") if recordings else None
    if not credits:
        return
    mb_artist = credits[0].get("artist", {}).get("name")
    if not mb_artist or spelling_key(mb_artist) != spelling_key(track.artist):
        return

    try:
        audiofile.write_tags(track.path, artist=mb_artist)
    except Exception as exc:  # noqa: BLE001
        log.debug("failed writing MB-enriched tags for %r: %s", track.path, exc)
        return
    track.artist = mb_artist


def mark_pool_track(path: Path, video_id: str) -> None:
    """Stamp a pool file as crate-owned.

    Two separate jobs here. `albumartist` walls the pool off from the user's
    own library in Jellyfin's Artists/Albums views. The marks are the
    real ownership proof: Jellyfin ignores such fields (verified for MP3 -- 0 of
    6205 items expose a non-empty Tags field), so they are a private channel
    that survives the DB being lost or rebuilt, and they let crate prove a
    file is its own before ever considering deleting it.

    Note what is NOT written: no `album`. A pooled file can belong to many
    playlists, so a playlist-derived album tag would be rewritten by each
    playlist in turn and flip-flop on every sync. Album stays whatever the
    source claimed; playlists are expressed as .m3u files, not fake albums.

    No MusicBrainz UFID either: enrichment takes the top search hit, which is
    often the wrong recording, and a bogus
    id surfaced by Jellyfin as authoritative ProviderIds would manufacture
    false match confirmations later.
    """
    audiofile.write_tags(path, albumartist=settings.playlist_albumartist)
    audiofile.write_marks(path, {"CRATE_MANAGED": "1", "CRATE_VIDEO_ID": video_id})


def read_audio_quality(path: Path) -> tuple[str | None, int | None]:
    """(container, bitrate_kbps) for a local file, for display only.

    Never used to decide anything -- v0.2 gated deletions on a bitrate
    comparison and a 320k VBR MP3 reports 321-330 kbps, i.e. better than
    itself. This exists so the UI can show what you are trading up from.
    """
    try:
        _, bitrate = audiofile.info(path)
        return path.suffix.lstrip(".").lower(), bitrate // 1000 or None
    except Exception:  # noqa: BLE001
        return path.suffix.lstrip(".").lower() or None, None


def read_file_metadata(path: Path) -> tuple[str | None, str | None, int | None]:
    """(title, artist, duration_ms) read back off a file on disk.

    Needed because matching requires artist and duration, and those are not
    always known from the context that created the pool row -- the storage
    migration, for one, only has a filename to go on. The tags and the
    file itself have the real values, so read them from the file rather than
    leaving the row unmatchable forever.
    """
    title = artist = None
    duration_ms = None
    try:
        title, artist = audiofile.read_tags(path)
    except Exception:  # noqa: BLE001 -- missing/broken tags are not fatal
        pass
    try:
        duration, _ = audiofile.info(path)
        if duration:
            duration_ms = int(duration * 1000)
    except Exception:  # noqa: BLE001
        pass
    return title, artist, duration_ms


def is_crate_managed(path: Path) -> bool:
    """Whether this exact file carries crate's ownership marker. One of the
    three independent conditions reconcile requires before deleting
    anything (the others being a pool_tracks row and residing under
    pool_dir). Any error reading it means "not proven", never "yes"."""
    try:
        return audiofile.read_mark(path, "CRATE_MANAGED") == "1"
    except Exception:  # noqa: BLE001 -- unreadable is not ownership
        return False


def crate_video_id(path: Path) -> str | None:
    """The source video id crate recorded in the file itself, if any."""
    try:
        return audiofile.read_mark(path, "CRATE_VIDEO_ID")
    except Exception:  # noqa: BLE001
        return None


def write_playlist_cover(slug: str, track_paths: list[Path]) -> None:
    """Write a playlist's cover from the first track that has embedded art.

    Lives in .crate/covers/, deliberately outside the media library: with a
    flat pool there is no per-playlist folder to hold a cover.jpg, and a
    cover dropped into the pool would be read by Jellyfin as album art for
    everything in it. Never overwrites an existing cover.
    """
    dest = settings.cover_path(slug)
    if dest.exists():
        return
    dest.parent.mkdir(parents=True, exist_ok=True)

    for path in track_paths:
        try:
            cover = audiofile.cover(path)
        except Exception:  # noqa: BLE001
            continue
        if cover is None:
            continue
        dest.write_bytes(cover[0])
        return
