from __future__ import annotations

import os
from pathlib import Path

from . import db
from .config import settings


def regenerate(slug: str) -> Path:
    """Rebuild the .m3u for a playlist from the tracks table, in stored
    order. DB-driven (not a directory glob) so a mix of locally-downloaded
    tracks and dedupe-matched external tracks (living anywhere else on the
    shared filesystem) can both be represented.
    """
    with db.get_conn() as conn:
        rows = db.ordered_tracks_for_playlist(conn, slug)

    settings.playlists_dir.mkdir(parents=True, exist_ok=True)
    m3u_path = settings.playlists_dir / f"{slug}.m3u"

    lines = ["#EXTM3U"]
    for row in rows:
        path = Path(row["path"])
        if not path.exists():
            # Stale row (e.g. an external match that's since vanished) --
            # don't emit a dangling m3u entry for it.
            continue
        rel = os.path.relpath(path, settings.playlists_dir)
        lines.append(f"#EXTINF:-1,{path.stem}")
        lines.append(rel)

    m3u_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return m3u_path
