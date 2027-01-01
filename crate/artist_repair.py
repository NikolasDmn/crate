"""Correct wrong artist names on songs crate already downloaded.

Three steps, each started by a person: list the suspects, apply the rows they
marked "yes", and undo if it went wrong. Only the artist tag (and crate's own
record of it) changes. No file is renamed or moved, so playlists stay as they
are.
"""

from __future__ import annotations

import csv
import unicodedata
from collections.abc import Callable
from pathlib import Path
from typing import IO

from . import audiofile, db, downloader, matching, media
from .downloader import pool_lock
from .tagging import is_crate_managed

COLUMNS = ("apply", "group", "video_id", "current_artist", "new_artist", "video_title", "why")


def _scripts(name: str) -> set[str]:
    return {unicodedata.name(c, "?").split()[0] for c in name if c.isalpha()}


def _judge(video_id: str, current: str, recorded: str | None) -> tuple[str, str, str] | None:
    """(group, new artist, why) for one song, or None if it looks right.

    "sure" needs YouTube itself to credit one artist who is not the one in the
    file. Everything less certain is "check"."""
    tidy = downloader.unique_names(current)
    if not recorded or matching.normalize(recorded) == matching.normalize(current):
        return ("sure", tidy, "the same name is repeated") if tidy != current else None
    recorded = downloader.unique_names(recorded)
    try:
        credit = downloader.lookup_credit(video_id)
    except Exception:  # noqa: BLE001 -- yt-dlp raises many kinds
        return "check", recorded, "YouTube couldn't be asked; this is what crate recorded at download"
    if credit is None:
        return "check", recorded, "only the uploading channel's name was recorded, not a credited artist"
    if matching.normalize(credit) == matching.normalize(current):
        return None
    if matching.normalize(credit) != matching.normalize(recorded):
        return "check", credit, f"YouTube now credits this; crate recorded {recorded!r}"
    if "," in credit:
        return "check", credit, "YouTube credits several names, which can include writers or producers"
    if not _scripts(credit) & _scripts(current):
        return "check", credit, "may be the same name written in another alphabet"
    return "sure", credit, "YouTube credits this artist"


def suspects(progress: Callable[[int, int], None] | None = None) -> list[dict]:
    """Songs whose artist tag looks wrong, the sure ones first. Changes nothing.

    A title's "Something - " prefix is not evidence: it is as often
    "Nightcore", an album or the song itself."""
    with db.get_conn() as conn:
        rows = db.list_pool_tracks(conn)
    found = []
    for done, row in enumerate(rows, start=1):
        if progress:
            progress(done, len(rows))
        path = Path(row["path"])
        if not is_crate_managed(path):
            continue
        current = audiofile.read_tags(path)[1]
        if not current:
            continue
        verdict = _judge(row["video_id"], current, row["artist"])
        if verdict is None:
            continue
        group, new, why = verdict
        found.append(
            {
                "apply": "",
                "group": group,
                "video_id": row["video_id"],
                "current_artist": current,
                "new_artist": new,
                "video_title": row["title"],
                "why": why,
            }
        )
    return sorted(found, key=lambda r: r["group"] != "sure")


def write_list(rows: list[dict], out: IO[str]) -> None:
    writer = csv.DictWriter(out, COLUMNS, delimiter="\t", lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)


def _tell_server(paths: list[Path]) -> str | None:
    """A warning if the media server may still show the old names."""
    if not paths:
        return None
    try:
        missed = media.reread_tags(paths)
    except Exception as exc:  # noqa: BLE001 -- the retag is done and stays done
        return f"The media server wasn't updated ({exc}). Refresh these songs' metadata there."
    if missed:
        return f"{missed} song(s) weren't refreshed on the media server. Refresh their metadata there."
    return None


def apply(listing: IO[str]) -> tuple[int, list[str], str | None]:
    """Retag the rows marked "yes". Returns (changed, reasons for the rest,
    server warning). The old values are saved before a file is touched."""
    changed, skipped = [], []
    with pool_lock():
        for row in csv.DictReader(listing, delimiter="\t"):
            if (row.get("apply") or "").strip().lower() != "yes":
                continue
            video_id, new = row["video_id"], (row["new_artist"] or "").strip()
            with db.get_conn() as conn:
                track = db.get_pool_track(conn, video_id)
            if track is None or not new or not is_crate_managed(Path(track["path"])):
                skipped.append(f"{video_id}: not a crate song, or no new artist")
                continue
            path = Path(track["path"])
            current = audiofile.read_tags(path)[1]
            if current != row["current_artist"]:
                skipped.append(f"{video_id}: the artist changed since the list was made")
                continue
            with db.get_conn() as conn:
                db.record_artist_fix(conn, video_id, current, track["artist"], new)
            audiofile.write_tags(path, artist=new)
            with db.get_conn() as conn:
                db.set_pool_artist(conn, video_id, new)
            changed.append(path)
    return len(changed), skipped, _tell_server(changed)


def undo() -> tuple[int, list[str], str | None]:
    """Put every applied fix back. A song retagged by someone else since is
    left alone."""
    restored, skipped = [], []
    with pool_lock():
        with db.get_conn() as conn:
            fixes = db.list_artist_fixes(conn)
        for fix in fixes:
            video_id = fix["video_id"]
            with db.get_conn() as conn:
                track = db.get_pool_track(conn, video_id)
            if track is None or not Path(track["path"]).exists():
                skipped.append(f"{video_id}: the file is gone")
                continue
            path = Path(track["path"])
            current = audiofile.read_tags(path)[1]
            # old_tag: the run stopped between saving the values and retagging.
            if current not in (fix["new_artist"], fix["old_tag"]):
                skipped.append(f"{video_id}: the artist changed since the fix")
                continue
            audiofile.write_tags(path, artist=fix["old_tag"])
            with db.get_conn() as conn:
                db.set_pool_artist(conn, video_id, fix["old_recorded"])
                db.delete_artist_fix(conn, video_id)
            restored.append(path)
    return len(restored), skipped, _tell_server(restored)
