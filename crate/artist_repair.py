"""Correct wrong artist names on songs crate already downloaded.

Three steps, each started by a person: list the suspects, apply the rows they
marked "yes", and undo if it went wrong. Only the artist tag (and crate's own
record of it) changes. No file is renamed or moved, so playlists stay as they
are.
"""

from __future__ import annotations

import csv
from pathlib import Path
from typing import IO

from . import audiofile, db
from .downloader import pool_lock
from .tagging import is_crate_managed, spelling_key, split_title

COLUMNS = ("apply", "video_id", "current_artist", "new_artist", "video_title", "why")


def suspects() -> list[dict]:
    """Songs whose artist tag disagrees with what crate recorded at download,
    or with the "Artist - Title" name of the video. A suspect is not proof."""
    with db.get_conn() as conn:
        rows = db.list_pool_tracks(conn)
    found = []
    for row in rows:
        path = Path(row["path"])
        if not is_crate_managed(path):
            continue
        current = audiofile.read_tags(path)[1]
        if not current:
            continue
        recorded = row["artist"]
        named = split_title(row["title"] or "")[0]
        if recorded and spelling_key(recorded) != spelling_key(current):
            new, why = recorded, "crate recorded this at download"
            if named and spelling_key(named) != spelling_key(recorded):
                why += f"; the title starts with {named!r}"
        elif named and spelling_key(named) != spelling_key(current):
            new, why = named, "the video title starts with this"
        else:
            continue
        found.append(
            {
                "apply": "",
                "video_id": row["video_id"],
                "current_artist": current,
                "new_artist": new,
                "video_title": row["title"],
                "why": why,
            }
        )
    return found


def write_list(rows: list[dict], out: IO[str]) -> None:
    writer = csv.DictWriter(out, COLUMNS, delimiter="\t", lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)


def apply(listing: IO[str]) -> tuple[int, list[str]]:
    """Retag the rows marked "yes". Returns (changed, reasons for the rest).
    The old values are saved before a file is touched."""
    changed, skipped = 0, []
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
            changed += 1
    return changed, skipped


def undo() -> tuple[int, list[str]]:
    """Put every applied fix back. A song retagged by someone else since is
    left alone."""
    restored, skipped = 0, []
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
            restored += 1
    return restored, skipped
