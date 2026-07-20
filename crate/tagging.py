from __future__ import annotations

import contextlib
import logging
import socket
from pathlib import Path

import musicbrainzngs
from mutagen.easyid3 import EasyID3
from mutagen.id3 import ID3NoHeaderError

from .config import settings
from .downloader import DownloadedTrack

log = logging.getLogger(__name__)

musicbrainzngs.set_useragent("crate", "0.1", settings.musicbrainz_contact)

_MB_MATCH_THRESHOLD = 85


def _split_title(raw: str) -> tuple[str | None, str]:
    """Best-effort 'Artist - Title' split. Falls back to the raw title."""
    for sep in (" - ", " – ", " — "):
        if sep in raw:
            left, right = raw.split(sep, 1)
            left, right = left.strip(), right.strip()
            if left and right:
                return left, right
    return None, raw


def apply_basic_tags(track: DownloadedTrack) -> None:
    """Quick-and-dirty ID3 pass: title, artist (parsed if needed), track number.

    Intentionally not a full library-grade tagging pass -- yt-dlp's own
    FFmpegMetadata postprocessor already wrote most of this; this just fills
    gaps and normalizes artist when yt-dlp only had a channel/uploader name.
    """
    try:
        tags = EasyID3(track.path)
    except ID3NoHeaderError:
        tags = EasyID3()
        tags.save(track.path)
        tags = EasyID3(track.path)

    parsed_artist, parsed_title = _split_title(track.title)
    artist = track.artist or parsed_artist or "Unknown Artist"
    title = parsed_title if parsed_artist else track.title

    tags["title"] = title
    tags["artist"] = artist
    if track.track_number:
        tags["tracknumber"] = str(track.track_number)
    tags.save(track.path)


@contextlib.contextmanager
def _timeout(seconds: float):
    old = socket.getdefaulttimeout()
    socket.setdefaulttimeout(seconds)
    try:
        yield
    finally:
        socket.setdefaulttimeout(old)


def enrich_with_musicbrainz(track: DownloadedTrack) -> None:
    """Best-effort MusicBrainz lookup to fill in artist/album/cover art.

    Silently no-ops on any failure or low-confidence match -- a lot of this
    content (rips, live sets, mix-only uploads) simply won't have a clean
    MusicBrainz entry, and that's fine; basic tags from apply_basic_tags
    already cover the baseline.
    """
    if not settings.musicbrainz_lookup:
        return

    parsed_artist, parsed_title = _split_title(track.title)
    artist = track.artist or parsed_artist
    query_title = parsed_title if parsed_artist else track.title

    try:
        with _timeout(settings.musicbrainz_timeout_seconds):
            result = musicbrainzngs.search_recordings(
                recording=query_title, artist=artist or "", limit=1
            )
    except Exception as exc:  # noqa: BLE001 -- best-effort, never blocks the batch
        log.debug("musicbrainz lookup failed for %r: %s", track.title, exc)
        return

    recordings = result.get("recording-list") or []
    if not recordings:
        return
    best = recordings[0]
    score = int(best.get("ext:score", 0))
    if score < _MB_MATCH_THRESHOLD:
        return

    mb_artist = None
    if best.get("artist-credit"):
        mb_artist = best["artist-credit"][0].get("artist", {}).get("name")
    if not mb_artist:
        return

    try:
        tags = EasyID3(track.path)
        tags["artist"] = mb_artist
        tags.save(track.path)
    except Exception as exc:  # noqa: BLE001
        log.debug("failed writing MB-enriched tags for %r: %s", track.path, exc)


def finalize_playlist_tags(slug: str, playlist_title: str) -> None:
    """Force a single, consistent album/albumartist across every track in a
    playlist folder.

    This runs last (after per-track MusicBrainz enrichment, which can only
    ever speak to one recording at a time) so Jellyfin's tag-based grouping
    sees one cohesive "album" named after the playlist, rather than a folder
    of tracks each claiming a different real album from a different match.
    It's a deliberately fake album -- the playlist itself is the real unit,
    this just gives Jellyfin's music view something coherent to group on.
    """
    playlist_dir = settings.playlist_dir(slug)
    for path in playlist_dir.glob("*.mp3"):
        try:
            tags = EasyID3(path)
        except ID3NoHeaderError:
            tags = EasyID3()
            tags.save(path)
            tags = EasyID3(path)
        tags["album"] = playlist_title
        tags["albumartist"] = settings.playlist_albumartist
        tags.save(path)


def write_folder_cover(slug: str) -> None:
    """Drop a cover.jpg into the playlist folder from the first track's
    embedded thumbnail, so Jellyfin has real local art for the fake album
    instead of guessing via an online metadata provider.

    Never overwrites an existing cover -- if you drop your own art in the
    folder, it sticks.
    """
    from mutagen.id3 import ID3  # local import: only needed for raw APIC access

    playlist_dir = settings.playlist_dir(slug)
    if any(playlist_dir.glob("cover.*")):
        return

    for path in sorted(playlist_dir.glob("*.mp3")):
        try:
            id3 = ID3(path)
        except Exception:  # noqa: BLE001
            continue
        apics = id3.getall("APIC")
        if not apics:
            continue
        ext = "png" if "png" in apics[0].mime else "jpg"
        (playlist_dir / f"cover.{ext}").write_bytes(apics[0].data)
        return
