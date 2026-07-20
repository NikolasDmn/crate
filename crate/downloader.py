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
) -> list[DownloadedTrack]:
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
        return []

    entries = info.get("entries") if "entries" in info else [info]
    tracks: list[DownloadedTrack] = []
    for idx, entry in enumerate(entries or [], start=1):
        if not entry:
            continue
        requested = entry.get("requested_downloads")
        if not requested:
            # Already in archive (skipped) or extraction failed -- not new.
            continue
        filepath = requested[0].get("filepath")
        if not filepath:
            continue
        path = Path(filepath)
        if not path.exists():
            continue
        tracks.append(
            DownloadedTrack(
                path=path,
                title=entry.get("track") or entry.get("title") or path.stem,
                artist=entry.get("artist") or entry.get("uploader"),
                track_number=entry.get("playlist_index") or idx,
                video_id=entry.get("id") or "",
            )
        )
    return tracks
