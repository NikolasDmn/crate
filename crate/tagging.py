from __future__ import annotations

import contextlib
import logging
import socket
from pathlib import Path

import musicbrainzngs
from mutagen.easyid3 import EasyID3
from mutagen.id3 import ID3, TXXX, ID3NoHeaderError
from mutagen.mp3 import MP3

from .config import settings
from .downloader import DownloadedTrack

log = logging.getLogger(__name__)

musicbrainzngs.set_useragent("crate", "0.1", settings.musicbrainz_contact)

_MB_MATCH_THRESHOLD = 85


def split_title(raw: str) -> tuple[str | None, str]:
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

    parsed_artist, parsed_title = split_title(track.title)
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

    parsed_artist, parsed_title = split_title(track.title)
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


def mark_pool_track(path: Path, video_id: str) -> None:
    """Stamp a pool file as crate-owned.

    Two separate jobs here. `albumartist` walls the pool off from the user's
    own library in Jellyfin's Artists/Albums views. The TXXX frames are the
    real ownership proof: Jellyfin ignores TXXX entirely (verified -- 0 of
    6205 items expose a non-empty Tags field), so they are a private channel
    that survives the DB being lost or rebuilt, and they let crate prove a
    file is its own before ever considering deleting it.

    Note what is NOT written: no `album`. A pooled file can belong to many
    playlists, so a playlist-derived album tag would be rewritten by each
    playlist in turn and flip-flop on every sync. Album stays whatever the
    source claimed; playlists are expressed as .m3u files, not fake albums.

    No MusicBrainz UFID either: enrichment picks recording-list[0] on a >=85
    score, which is demonstrably wrong at recording granularity, and a bogus
    id surfaced by Jellyfin as authoritative ProviderIds would manufacture
    false match confirmations later.
    """
    try:
        tags = EasyID3(path)
    except ID3NoHeaderError:
        tags = EasyID3()
        tags.save(path)
        tags = EasyID3(path)
    tags["albumartist"] = settings.playlist_albumartist
    tags.save(path)

    id3 = ID3(path)
    id3.setall("TXXX:CRATE_MANAGED", [TXXX(encoding=3, desc="CRATE_MANAGED", text="1")])
    id3.setall("TXXX:CRATE_VIDEO_ID", [TXXX(encoding=3, desc="CRATE_VIDEO_ID", text=video_id)])
    id3.save(path)


def read_audio_quality(path: Path) -> tuple[str | None, int | None]:
    """(container, bitrate_kbps) for a local file, for display only.

    Never used to decide anything -- v0.2 gated deletions on a bitrate
    comparison and a 320k VBR MP3 reports 321-330 kbps, i.e. better than
    itself. This exists so the UI can show what you are trading up from.
    """
    try:
        info = MP3(path).info
        return path.suffix.lstrip(".").lower(), int(info.bitrate / 1000) if info.bitrate else None
    except Exception:  # noqa: BLE001
        return path.suffix.lstrip(".").lower() or None, None


def read_file_metadata(path: Path) -> tuple[str | None, str | None, int | None]:
    """(title, artist, duration_ms) read back off a file on disk.

    Needed because matching requires artist and duration, and those are not
    always known from the context that created the pool row -- the storage
    migration, for one, only has a filename to go on. The tags and the MP3
    header have the real values, so read them from the file rather than
    leaving the row unmatchable forever.
    """
    title = artist = None
    duration_ms = None
    try:
        tags = EasyID3(path)
        title = (tags.get("title") or [None])[0]
        artist = (tags.get("artist") or [None])[0]
    except Exception:  # noqa: BLE001 -- missing/broken tags are not fatal
        pass
    try:
        duration = MP3(path).info.length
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
        id3 = ID3(path)
    except Exception:  # noqa: BLE001 -- unreadable is not ownership
        return False
    for frame in id3.getall("TXXX"):
        if frame.desc == "CRATE_MANAGED" and frame.text and frame.text[0] == "1":
            return True
    return False


def crate_video_id(path: Path) -> str | None:
    """The source video id crate recorded in the file itself, if any."""
    try:
        id3 = ID3(path)
    except Exception:  # noqa: BLE001
        return None
    for frame in id3.getall("TXXX"):
        if frame.desc == "CRATE_VIDEO_ID" and frame.text:
            return frame.text[0]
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
            id3 = ID3(path)
        except Exception:  # noqa: BLE001
            continue
        apics = id3.getall("APIC")
        if not apics:
            continue
        dest.write_bytes(apics[0].data)
        return
