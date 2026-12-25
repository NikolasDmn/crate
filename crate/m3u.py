from __future__ import annotations

import logging
import os
from pathlib import Path

from . import db, media
from .config import settings

log = logging.getLogger(__name__)


# Jellyfin guesses an .m3u's encoding; without a BOM it can pick wrong for a
# lone non-ASCII character (e.g. U+2019) and drop that entry. The BOM makes
# it read UTF-8. utf-8-sig also reads BOM-less files, so old ones still load.
M3U_ENCODING = "utf-8-sig"
BOM = b"\xef\xbb\xbf"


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

    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
    if media.native_playlists():
        return _push_native(slug, (playlist.title if playlist else slug).strip(), rows, m3u_path)
    # Navidrome names an imported playlist from this line (Jellyfin ignores
    # it). It goes second: Jellyfin's BOM sits on the first line.
    lines = ["#EXTM3U", f"#PLAYLIST:{(playlist.title if playlist else slug).strip()}".replace("\n", " ")]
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

    m3u_path.write_text("\n".join(lines) + "\n", encoding=M3U_ENCODING)
    if playlist is not None and playlist.owner:
        media.assign_owner(slug)
    return m3u_path


def _push_native(slug: str, title: str, rows: list[dict], m3u_path: Path) -> Path:
    """Keep the playlist on the media server itself. The .m3u is removed so
    the server doesn't also list a second, read-only copy. A failed push is
    logged and retried by the next sync rather than failing the caller."""
    m3u_path.unlink(missing_ok=True)
    try:
        media.sync_playlist(slug, title, rows)
    except media.LookupFailed:
        log.exception("could not update the %s playlist on the media server", slug)
    return m3u_path


def read_entries(slug: str) -> list[str]:
    """The non-comment lines of a playlist's m3u as written on disk. Used by
    reconcile to confirm a rewrite actually landed before anything is
    deleted."""
    if media.native_playlists():
        with db.get_conn() as conn:
            return [r["path"] for r in db.playlist_items_for(conn, slug) if r["path"]]
    path = settings.m3u_path(slug)
    if not path.exists():
        return []
    return [
        line.strip()
        for line in path.read_text(encoding=M3U_ENCODING).splitlines()
        if line.strip() and not line.startswith("#")
    ]


def rewrite_missing_bom() -> int:
    """Regenerate every playlist m3u that lacks the UTF-8 BOM. Idempotent:
    files that already have it are left alone."""
    with db.get_conn() as conn:
        slugs = [p.slug for p in db.list_playlists(conn)]
    fixed = 0
    for slug in slugs:
        if media.native_playlists():
            # Nothing to re-encode; this is also how an existing playlist
            # moves to the server the first time.
            with db.get_conn() as conn:
                if db.get_native_playlist(conn, slug) is not None:
                    continue
        else:
            path = settings.m3u_path(slug)
            if path.exists() and path.read_bytes()[:3] == BOM:
                continue
        try:
            regenerate(slug)
            fixed += 1
        except Exception:  # noqa: BLE001 -- one bad playlist must not block the rest
            log.exception("could not rewrite m3u for %s", slug)
    return fixed
