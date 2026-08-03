from __future__ import annotations

import os
from pathlib import Path

from . import db
from .config import settings


def _entry_path(row: dict) -> str:
    """The path to write into the m3u for one playlist entry.

    Pool rows are emitted RELATIVE to the playlists dir. Both live under
    MUSIC_ROOT, so the relative path reads identically in crate's namespace
    and the media server's, and stays correct however either side mounts
    the volume.

    External rows are emitted as the media server's own absolute path,
    verbatim, because that is the only namespace in which they mean
    anything -- crate typically cannot see the user's library at all. Both
    forms were verified to resolve on Jellyfin 10.11.11.

    Deliberately no path translation in either branch: v0.2's two data-loss
    bugs were both prefix-math failures, and neither form needs it.
    """
    if row["source"] == "pool":
        return os.path.relpath(Path(row["path"]), settings.playlists_dir)
    return row["path"]


def regenerate(slug: str) -> Path:
    """Rebuild a playlist's .m3u from playlist_items, in stored order.

    Purely DB-driven: it never stats anything. An earlier version dropped
    rows whose path didn't exist on disk, which would silently delete every
    external entry from every playlist here, since crate cannot see the
    user's own library. External liveness is established by re-fetching the
    media server item id, never by the filesystem.
    """
    with db.get_conn() as conn:
        rows = db.playlist_items_for(conn, slug)

    settings.playlists_dir.mkdir(parents=True, exist_ok=True)
    m3u_path = settings.m3u_path(slug)

    # The name the media server will show, stated rather than inferred.
    # Servers otherwise fall back to their own convention -- Navidrome names
    # an imported playlist after the #PLAYLIST directive and only guesses
    # without one -- and reconcile finds a playlist by this name before it
    # will delete anything. Deriving it from the slug keeps that lookup
    # deterministic, and matches the filename servers were already using.
    lines = ["#EXTM3U", f"#PLAYLIST:{slug}"]
    for row in rows:
        if not row.get("path"):
            # Membership row whose target vanished from the DB. Skipping it
            # would hide a real inconsistency, and this is the code path that
            # decides what a playlist contains -- so fail loudly instead.
            raise ValueError(
                f"playlist {slug!r} item {row['id']} ({row['source']}) has no resolvable target"
            )
        label = row.get("title") or Path(row["path"]).stem
        lines.append(f"#EXTINF:-1,{label}")
        lines.append(_entry_path(row))

    m3u_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return m3u_path


def read_entries(slug: str) -> list[str]:
    """The non-comment lines of a playlist's m3u as written on disk. Used by
    reconcile to confirm a rewrite actually landed before anything is
    deleted."""
    path = settings.m3u_path(slug)
    if not path.exists():
        return []
    return [
        line.strip()
        for line in path.read_text(encoding="utf-8").splitlines()
        if line.strip() and not line.startswith("#")
    ]
