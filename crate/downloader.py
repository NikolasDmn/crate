from __future__ import annotations

import logging
import re
import shutil
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Optional

import yt_dlp

ProgressCallback = Callable[[int, int, str], None]

from .config import settings
from .matching import strip_channel_suffix

log = logging.getLogger(__name__)

_SLUG_RE = re.compile(r"[^a-z0-9]+")


def slugify(title: str) -> str:
    slug = _SLUG_RE.sub("-", title.lower()).strip("-")
    return slug or "playlist"


def unhidden_name(name: str) -> str:
    """Drop leading dots so a title like "...Baby One More Time" doesn't
    become a hidden dotfile, which Jellyfin ignores (the track would silently
    vanish from playlists). Keeps the "[video_id]" suffix intact."""
    stripped = name.lstrip(". ")
    return stripped or name.replace(".", "_")


def unhide_file(path: Path) -> Path:
    """Rename `path` if its name starts with a dot; return the final path."""
    new_name = unhidden_name(path.name)
    if new_name == path.name:
        return path
    target = path.with_name(new_name)
    if target.exists():
        return path
    path.rename(target)
    return target


@dataclass
class PlaylistInfo:
    yt_id: str
    title: str
    url: str


@dataclass
class DownloadedTrack:
    path: Path
    title: str
    artist: str | None
    track_number: int | None
    video_id: str
    # Duration is the single strongest disambiguator crate has when asking
    # "is this the same song?" -- title+artist alone matches four unrelated
    # tracks called "So What" in a real 6k-track library.
    duration_ms: int | None = None
    # The artist when YouTube itself names one (see credited_artist). `artist`
    # may only be whoever uploaded the video.
    credited: str | None = None


@dataclass
class BatchResult:
    tracks: list[DownloadedTrack]
    skipped: int
    failed: int


@dataclass
class PlaylistEntry:
    video_id: str
    title: str
    index: int
    duration_ms: int | None = None
    # The uploading channel, as a fallback artist. YouTube Music playlists
    # list bare titles ("Loser", not "Artist - Loser"), so without this the
    # library match has no artist and rejects every track.
    artist: str | None = None


# One lock for every mutation of the shared pool: the download archive is a
# read-all/rewrite-all file and the pool is global, so two playlists syncing
# concurrently would otherwise interleave an append with a rewrite and
# truncate it -- which reads as "nothing downloaded yet" and re-downloads
# the entire library.
_pool_lock = threading.Lock()


def pool_lock() -> threading.Lock:
    return _pool_lock


def _read_archive_ids(archive_path: Path) -> set[str]:
    if not archive_path.exists():
        return set()
    ids = set()
    for line in archive_path.read_text().splitlines():
        parts = line.strip().split()
        if parts:
            ids.add(parts[-1])
    return ids


def add_to_archive(video_id: str, extractor: str = "youtube") -> None:
    """Mark a video id as already-downloaded without downloading it, so a
    later download_new_tracks call skips it. Used when a track is satisfied
    from the user's own library instead of downloaded. Idempotent.

    Caller must hold pool_lock()."""
    archive_path = settings.archive_path
    if video_id in _read_archive_ids(archive_path):
        return
    archive_path.parent.mkdir(parents=True, exist_ok=True)
    with archive_path.open("a") as f:
        f.write(f"{extractor} {video_id}\n")


def remove_from_archive(video_id: str) -> None:
    """Drop one id from the download archive, so that if it reappears it
    gets re-downloaded rather than being treated as already-pulled forever.

    Caller must hold pool_lock()."""
    archive_path = settings.archive_path
    if not archive_path.exists():
        return
    lines = archive_path.read_text().splitlines()
    kept = [line for line in lines if line.strip().split()[-1:] != [video_id]]
    # In one step: cut off halfway, it would read as if nothing had been downloaded yet.
    fresh = archive_path.with_name(archive_path.name + ".new")
    fresh.write_text("\n".join(kept) + ("\n" if kept else ""))
    fresh.replace(archive_path)


def unique_names(artist: str | None) -> str | None:
    """"A, A, B" becomes "A, B". Anything without a repeat is returned as is."""
    if not artist:
        return artist
    parts = [part.strip() for part in artist.split(",")]
    kept = {part.casefold(): part for part in reversed(parts)}
    if len(kept) == len(parts):
        return artist
    return ", ".join(dict.fromkeys(kept[part.casefold()] for part in parts))


def credited_artist(e: dict) -> str | None:
    """The artist according to YouTube: its music metadata, or a channel that
    is the artist's own ("Artist - Topic", "ArtistVEVO")."""
    artists = e.get("artists")
    named = e.get("artist") or (artists[0] if isinstance(artists, list) and artists else None)
    if named:
        return unique_names(strip_channel_suffix(named))
    channel = e.get("channel") or e.get("uploader")
    stripped = strip_channel_suffix(channel)
    return stripped if stripped != channel else None


def channel_artist(e: dict) -> str | None:
    """Best guess at an entry's artist from yt-dlp's metadata."""
    return credited_artist(e) or strip_channel_suffix(e.get("channel") or e.get("uploader"))


def list_playlist_entries(url: str) -> list[PlaylistEntry]:
    """Cheap metadata-only listing of every entry's id/raw-title/position,
    with no download. Used for the pre-download dedupe pass, which needs a
    title to guess artist/title from before any real download/tagging has
    happened."""
    opts = {"quiet": True, "no_warnings": True, "extract_flat": "in_playlist", "skip_download": True}
    with yt_dlp.YoutubeDL(opts) as ydl:
        info = ydl.extract_info(url, download=False)
    if info is None:
        return []
    entries = info.get("entries") if "entries" in info else [info]
    result = []
    for i, e in enumerate(entries or [], start=1):
        if not e or not e.get("id"):
            continue
        duration = e.get("duration")
        result.append(
            PlaylistEntry(
                video_id=e["id"],
                title=e.get("title") or "",
                index=e.get("playlist_index") or i,
                duration_ms=int(duration * 1000) if duration else None,
                artist=channel_artist(e),
            )
        )
    return result


def _flat_entry_ids(url: str) -> list[str]:
    """Every entry id -- used only to work out accurate skipped/failed
    counts when the real download call returns None (which happens when
    everything in it was already fully archived)."""
    return [e.video_id for e in list_playlist_entries(url)]


def lookup_credit(video_id: str) -> str | None:
    """Who YouTube credits for one video, asked afresh. None if it only knows
    the uploader. Raises if the video can't be looked up."""
    opts = {"quiet": True, "no_warnings": True, "skip_download": True, "noplaylist": True, "socket_timeout": 20}
    with yt_dlp.YoutubeDL(opts) as ydl:
        info = ydl.extract_info(f"https://music.youtube.com/watch?v={video_id}", download=False, process=False)
    return credited_artist(info)


def probe_playlist(url: str) -> PlaylistInfo:
    """Cheap metadata-only lookup (no download) to get playlist id/title."""
    opts = {
        "quiet": True,
        "no_warnings": True,
        "extract_flat": "in_playlist",
        "skip_download": True,
    }
    with yt_dlp.YoutubeDL(opts) as ydl:
        info = ydl.extract_info(url, download=False)
    if info is None:
        raise ValueError(f"Could not resolve playlist: {url}")
    yt_id = info.get("id") or info.get("playlist_id") or url
    title = info.get("title") or yt_id
    return PlaylistInfo(yt_id=yt_id, title=title, url=url)


def _audio_choice() -> tuple[str, dict]:
    """(yt-dlp format, extraction step) for AUDIO_FORMAT.

    YouTube has each song as AAC and as Opus. Both are copied into a plain
    file as they are; only "mp3" makes a new, slightly worse encode.
    """
    extract = {"key": "FFmpegExtractAudio", "preferredquality": settings.audio_quality.lower().rstrip("k")}
    if settings.audio_format == "mp3":
        return "bestaudio/best", {**extract, "preferredcodec": "mp3"}
    first = "bestaudio[acodec=opus]" if settings.audio_format == "opus" else "bestaudio[ext=m4a]"
    # By the kind of file that came: these keep the audio, anything rare becomes an MP3.
    return f"{first}/bestaudio/best", {**extract, "preferredcodec": "m4a>m4a/mp4>m4a/webm>opus/opus>opus/mp3"}


def _download_opts(on_progress: Optional[ProgressCallback]) -> dict:
    pool_dir = settings.pool_dir
    pool_dir.mkdir(parents=True, exist_ok=True)
    archive_path = settings.archive_path
    wanted, extract = _audio_choice()

    def _hook(d: dict) -> None:
        if not on_progress or d.get("status") != "finished":
            return
        info = d.get("info_dict") or {}
        total = info.get("n_entries") or 1
        current = info.get("playlist_index") or 1
        on_progress(current, total, info.get("title") or "")

    return {
        "quiet": True,
        "no_warnings": True,
        "ignoreerrors": True,
        "format": wanted,
        # The video id in the filename is what makes a FLAT pool safe: titles
        # collide constantly across playlists (and every playlist has a
        # "001 - "), but the id is unique per source video.
        "outtmpl": str(pool_dir / "%(title)s [%(id)s].%(ext)s"),
        "download_archive": str(archive_path),
        "writethumbnail": True,
        "progress_hooks": [_hook],
        "postprocessors": [
            extract,
            # The cover goes in last: ffmpeg can't copy one along inside Opus.
            {"key": "FFmpegMetadata", "add_metadata": True},
            {"key": "EmbedThumbnail"},
        ],
        "postprocessor_args": {},
    }


def _batch_from_entries(entries: list, previously_archived: set[str]) -> BatchResult:
    tracks: list[DownloadedTrack] = []
    skipped = 0
    failed = 0
    for idx, entry in enumerate(entries or [], start=1):
        if not entry:
            # ignoreerrors swallowed an extraction failure -- entry is None.
            failed += 1
            continue
        requested = entry.get("requested_downloads")
        if not requested:
            # No new file produced: either already in the archive from a
            # previous run (skipped, expected) or this entry's download
            # failed for some other reason (counted as failed).
            if entry.get("id") in previously_archived:
                skipped += 1
            else:
                failed += 1
            continue
        filepath = requested[0].get("filepath")
        if not filepath or not Path(filepath).exists():
            failed += 1
            continue
        path = unhide_file(Path(filepath))
        duration = entry.get("duration")
        tracks.append(
            DownloadedTrack(
                duration_ms=int(duration * 1000) if duration else None,
                path=path,
                title=entry.get("track") or entry.get("title") or path.stem,
                artist=channel_artist(entry),
                credited=credited_artist(entry),
                track_number=entry.get("playlist_index") or idx,
                video_id=entry.get("id") or "",
            )
        )
    return BatchResult(tracks=tracks, skipped=skipped, failed=failed)


def download_new_tracks(url: str, on_progress: Optional[ProgressCallback] = None) -> BatchResult:
    """Download every track from `url` that isn't already in the pool.

    Downloads land in the flat pool, not a per-playlist folder, and are
    gated by ONE global download archive. That is what makes a song shared
    across N playlists get fetched exactly once -- it is a structural
    property of the layout, not a duplicate check that can mis-fire.

    Idempotent, so sync checks reuse this exact function. If given,
    on_progress(current, total, title) fires once per track as its raw
    download completes (ahead of audio-extraction/tagging).

    Caller must hold pool_lock().
    """
    previously_archived = _read_archive_ids(settings.archive_path)

    with yt_dlp.YoutubeDL(_download_opts(on_progress)) as ydl:
        info = ydl.extract_info(url, download=True)

    if info is None:
        # A lone already-archived video (not a playlist) makes yt-dlp return
        # None entirely rather than a dict with a skipped entry -- there's
        # nothing to inspect, so fall back to a cheap flat probe just to
        # count this correctly as skipped vs failed.
        flat_ids = _flat_entry_ids(url)
        skipped = sum(1 for vid in flat_ids if vid in previously_archived)
        failed = len(flat_ids) - skipped
        return BatchResult(tracks=[], skipped=skipped, failed=failed)

    entries = info.get("entries") if "entries" in info else [info]
    return _batch_from_entries(entries or [], previously_archived)


def download_videos(video_ids: list[str], on_progress: Optional[ProgressCallback] = None) -> BatchResult:
    """Download these videos if they are not in the pool already. Same
    archive, same files and same caller duties as download_new_tracks, for a
    list of ids instead of one playlist url.

    Caller must hold pool_lock().
    """
    previously_archived = _read_archive_ids(settings.archive_path)
    entries: list = []
    with yt_dlp.YoutubeDL(_download_opts(on_progress)) as ydl:
        for vid in video_ids:
            info = ydl.extract_info(f"https://music.youtube.com/watch?v={vid}", download=True)
            if info is None:
                # Already in the archive (yt-dlp returns nothing), or failed.
                info = {"id": vid} if vid in previously_archived else None
            entries.append(info)
    return _batch_from_entries(entries, previously_archived)


_CACHE_KEEP = 60
_fetch_locks: dict[str, threading.Lock] = {}
_fetch_guard = threading.Lock()


def cache_dir() -> Path:
    return settings.state_dir / "cache"


def cached_audio(video_id: str) -> Path | None:
    """A previously fetched play-only copy of a video, if still on disk."""
    return _audio_in(cache_dir(), video_id)


def _audio_in(folder: Path, video_id: str) -> Path | None:
    for path in folder.glob(f"{video_id}.*"):
        # A second suffix is a file yt-dlp was still working on, such as "id.temp.m4a".
        if path.stem == video_id and path.suffix not in (".part", ".ytdl", ".json") and path.stat().st_size > 0:
            return path
    return None


def _prune_cache() -> None:
    files = sorted(
        (p for p in cache_dir().glob("*.*") if p.is_file()),
        key=lambda p: p.stat().st_mtime,
        reverse=True,
    )
    for old in files[_CACHE_KEEP:]:
        old.unlink(missing_ok=True)


def fetch_audio(video_id: str) -> Path:
    """Fetch a song's audio for listening only: no tagging, no archive, no
    pool. m4a when YouTube has it, since every phone plays that. Kept in a
    small cache so replays and skips back are instant. One fetch per video
    at a time; a second caller waits for the first and reuses its file."""
    with _fetch_guard:
        lock = _fetch_locks.setdefault(video_id, threading.Lock())
    with lock:
        hit = cached_audio(video_id)
        if hit:
            hit.touch()
            return hit
        # yt-dlp rewrites the file once it is complete. It works in a folder of its
        # own, so nobody is given a song that is only half written.
        work = cache_dir() / "fetching" / video_id
        shutil.rmtree(work, ignore_errors=True)
        work.mkdir(parents=True)
        opts = {
            "quiet": True,
            "no_warnings": True,
            "noplaylist": True,
            # Never hang on a stalled connection: fail so the page can say so.
            "socket_timeout": 20,
            "retries": 2,
            "fragment_retries": 2,
            "format": "bestaudio[ext=m4a]/bestaudio/best",
            "outtmpl": str(work / "%(id)s.%(ext)s"),
        }
        url = f"https://www.youtube.com/watch?v={video_id}"
        try:
            try:
                with yt_dlp.YoutubeDL(opts) as ydl:
                    ydl.extract_info(url, download=True)
            except yt_dlp.utils.DownloadError as exc:
                # YouTube hands out the occasional 403 on a media URL that works
                # a second later with a fresh one.
                if "403" not in str(exc):
                    raise
                log.info("fetch of %s hit a 403, retrying once", video_id)
                with yt_dlp.YoutubeDL(opts) as ydl:
                    ydl.extract_info(url, download=True)
            done = _audio_in(work, video_id)
            if done is None:
                raise ValueError("YouTube gave no audio for that song")
            path = done.replace(cache_dir() / done.name)
        finally:
            shutil.rmtree(work, ignore_errors=True)
        _prune_cache()
        return path
