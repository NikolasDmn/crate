from __future__ import annotations

import re
from pathlib import Path

from .config import settings

_TRACK_NUM_RE = re.compile(r"^(\d+)\s*-\s*")


def _sort_key(path: Path) -> tuple[int, str]:
    m = _TRACK_NUM_RE.match(path.name)
    if m:
        return (int(m.group(1)), path.name)
    return (10**9, path.name)


def regenerate(slug: str) -> Path:
    """Rebuild the .m3u for a playlist from whatever mp3s currently sit in
    its folder. Cheap and idempotent -- called after every download batch.
    """
    playlist_dir = settings.playlist_dir(slug)
    tracks = sorted(playlist_dir.glob("*.mp3"), key=_sort_key)

    settings.playlists_dir.mkdir(parents=True, exist_ok=True)
    m3u_path = settings.playlists_dir / f"{slug}.m3u"

    lines = ["#EXTM3U"]
    for track in tracks:
        rel = Path("..") / slug / track.name
        lines.append(f"#EXTINF:-1,{track.stem}")
        lines.append(str(rel))

    m3u_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return m3u_path
