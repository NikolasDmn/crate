from __future__ import annotations

import logging
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Optional

import yt_dlp

ProgressCallback = Callable[[int, int, str], None]

from .config import settings

log = logging.getLogger(__name__)

_SLUG_RE = re.compile(r"[^a-z0-9]+")


def slugify(title: str) -> str:
    slug = _SLUG_RE.sub("-", title.lower()).strip("-")
    return slug or "playlist"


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


def _read_archive_ids(archive_path: Path) -> set[str]:
    if not archive_path.exists():
        return set()
    ids = set()
    for line in archive_path.read_text().splitlines():
        parts = line.strip().split()
        if parts:
            ids.add(parts[-1])
    return ids


def add_to_archive(archive_path: Path, video_id: str, extractor: str = "youtube") -> None:
    """Mark a video id as already-downloaded without downloading it, so a
    later download_new_tracks call skips it via yt-dlp's own archive
    mechanism. Used by the pre-download dedupe pass to skip tracks that
    already exist elsewhere in the library. Idempotent."""
    if video_id in _read_archive_ids(archive_path):
        return
    archive_path.parent.mkdir(parents=True, exist_ok=True)
    with archive_path.open("a") as f:
        f.write(f"{extractor} {video_id}\n")


def remove_from_archive(archive_path: Path, video_id: str) -> None:
    """Drop one id from the download-archive file, so that if it later
    reappears in the source playlist, it gets re-downloaded rather than
    being treated as already-pulled forever. Used by PRUNE_REMOVED."""
    if not archive_path.exists():
        return
    lines = archive_path.read_text().splitlines()
    kept = [line for line in lines if line.strip().split()[-1:] != [video_id]]
    archive_path.write_text("\n".join(kept) + ("\n" if kept else ""))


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
        result.append(
            PlaylistEntry(
                video_id=e["id"],
                title=e.get("title") or "",
                index=e.get("playlist_index") or i,
            )
        )
    return result


def _flat_entry_ids(url: str) -> list[str]:
    """Every entry id -- used only to work out accurate skipped/failed
    counts when the real download call returns None (which happens when
    everything in it was already fully archived)."""
    return [e.video_id for e in list_playlist_entries(url)]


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


def download_new_tracks(
    url: str, slug: str, on_progress: Optional[ProgressCallback] = None
) -> BatchResult:
    """Download any tracks not already in this playlist's archive file.

    Idempotent: yt-dlp's --download-archive means already-pulled tracks are
    skipped entirely, so this is safe to call repeatedly (sync checks reuse
    this exact function).

    If given, on_progress(current, total, title) fires once per track as its
    raw download completes (ahead of audio-extraction/tagging), so callers
    can surface real "N of M" progress instead of a generic spinner.
    """
    playlist_dir = settings.playlist_dir(slug)
    playlist_dir.mkdir(parents=True, exist_ok=True)
    archive_path = settings.archive_path(slug)
    previously_archived = _read_archive_ids(archive_path)

    quality = settings.audio_quality.lower().rstrip("k")

    def _hook(d: dict) -> None:
        if not on_progress or d.get("status") != "finished":
            return
        info = d.get("info_dict") or {}
        total = info.get("n_entries") or 1
        current = info.get("playlist_index") or 1
        on_progress(current, total, info.get("title") or "")

    opts = {
        "quiet": True,
        "no_warnings": True,
        "ignoreerrors": True,
        "format": "bestaudio/best",
        "outtmpl": str(playlist_dir / "%(playlist_index|1)03d - %(title)s.%(ext)s"),
        "download_archive": str(archive_path),
        "writethumbnail": True,
        "progress_hooks": [_hook],
        "postprocessors": [
            {
                "key": "FFmpegExtractAudio",
                "preferredcodec": "mp3",
                "preferredquality": quality,
            },
            {"key": "EmbedThumbnail"},
            {"key": "FFmpegMetadata", "add_metadata": True},
        ],
        "postprocessor_args": {},
    }

    with yt_dlp.YoutubeDL(opts) as ydl:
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
        path = Path(filepath)
        tracks.append(
            DownloadedTrack(
                path=path,
                title=entry.get("track") or entry.get("title") or path.stem,
                artist=entry.get("artist") or entry.get("uploader"),
                track_number=entry.get("playlist_index") or idx,
                video_id=entry.get("id") or "",
            )
        )
    return BatchResult(tracks=tracks, skipped=skipped, failed=failed)
