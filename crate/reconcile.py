"""Reclaim pool files the user's own library already covers.

This is the one operation in crate that deletes a file on the strength of
deciding two recordings are the same. v0.2 did exactly that automatically,
from a title+artist string match, and wiped a playlist. So the shape here is
deliberately different:

* **Never automatic.** Nothing in `scheduler.py` or the sync path may import
  this module. It runs only from an explicit user action.
* **Preview and apply are separate**, and apply re-derives the plan and
  refuses to run if it no longer matches the token the user was shown.
* **Stricter evidence than skip-download.** A tighter duration bound, plus
  positive ownership proof of the file being removed.
* **Two-phase.** A candidate must be seen twice, hours apart, with the same
  server item, before it can be applied.
* **The replacement is proven to work before the original is deleted.** The
  m3u is rewritten, Jellyfin is rescanned, and the playlist is re-read from
  the server to confirm it now resolves the user's file. Only then is
  anything unlinked, and a failure at any step rolls the entry back.
"""

from __future__ import annotations

import hashlib
import json
import logging
import time
from dataclasses import asdict, dataclass, field
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Optional

from . import db, jellyfin, m3u, matching, tagging
from .config import settings
from .downloader import pool_lock, remove_from_archive

log = logging.getLogger(__name__)

# Deletion demands more than skipping a download. A skip that guesses wrong
# costs one wrong track in a playlist; a delete that guesses wrong costs the
# file.
DELETE_TOLERANCE_MS = 2000

# A candidate must have been seen at least this long ago, with the same
# server item, before it may be applied. Kills transient/half-indexed state.
CONFIRM_AFTER = timedelta(hours=24)

# Absolute cap per apply. A percentage is useless at this scale (10% of 115
# is 11 files) and permits a slow bleed across runs.
MAX_PER_APPLY = 3

# How long to wait for Jellyfin to reflect a rewritten playlist.
VERIFY_TIMEOUT_S = 90
VERIFY_POLL_S = 5


@dataclass
class Proposal:
    video_id: str
    pool_path: str
    title: str
    artist: Optional[str]
    duration_ms: Optional[int]
    server_item_id: str
    server_path: str
    server_container: Optional[str]
    playlists: list[str] = field(default_factory=list)
    bytes_reclaimed: int = 0
    ready: bool = False
    blocked_reason: Optional[str] = None


def _token(proposals: list[Proposal]) -> str:
    """Fingerprint of exactly what the user was shown. apply() recomputes
    the plan and refuses if this changed, so the library shifting between
    preview and apply can never redirect a deletion at something else."""
    payload = json.dumps(
        [[p.video_id, p.server_item_id, sorted(p.playlists)] for p in sorted(
            proposals, key=lambda x: x.video_id)],
        sort_keys=True,
    )
    return hashlib.sha256(payload.encode()).hexdigest()[:16]


def _owns(pool_path: Path, video_id: str) -> tuple[bool, str]:
    """Three independent confirmations that this file is crate's to delete.

    Ownership says nothing about whether the *match* is correct -- that is
    established by the library-scoped search, which structurally cannot
    return crate's own files. This only answers "may crate delete this
    particular file".
    """
    if not pool_path.exists():
        return False, "file missing"
    try:
        pool_path.relative_to(settings.pool_dir)
    except ValueError:
        return False, "not under pool_dir"
    if not tagging.is_crate_managed(pool_path):
        return False, "no CRATE_MANAGED marker"
    return True, "owned"


def preview() -> dict:
    """Compute what could be reclaimed. Mutates nothing except the
    two-phase sighting record.

    Every pool track is checked against the user's own libraries. A
    proposal is only `ready` once it has also cleared the confirmation
    delay with the same server item.
    """
    with db.get_conn() as conn:
        pool = db.list_pool_tracks(conn)

    proposals: list[Proposal] = []
    failures = 0

    for row in pool:
        pool_path = Path(row["path"])
        try:
            candidates = jellyfin.search_external(row["title"] or pool_path.stem)
        except jellyfin.LookupFailed as exc:
            failures += 1
            log.warning("reconcile: lookup failed for %r: %s", row["title"], exc)
            continue

        match = None
        for cand in candidates:
            verdict = matching.compare(
                title_a=row["title"],
                artist_a=row["artist"],
                duration_a=row["duration_ms"],
                title_b=cand.title,
                artist_b=cand.artist,
                duration_b=cand.duration_ms,
                tolerance_ms=DELETE_TOLERANCE_MS,
            )
            if verdict.matched:
                match = cand
                break
        if match is None:
            continue

        owned, why = _owns(pool_path, row["video_id"])
        with db.get_conn() as conn:
            playlists = db.playlists_referencing_video(conn, row["video_id"])
            db.record_pending_delete(conn, row["video_id"], match.item_id)
            pending = db.get_pending_delete(conn, row["video_id"])

        first_seen = datetime.fromisoformat(pending["first_seen"])
        aged_in = datetime.now(timezone.utc) - first_seen >= CONFIRM_AFTER

        blocked = None
        if not owned:
            blocked = f"not crate's to delete: {why}"
        elif not aged_in:
            due = first_seen + CONFIRM_AFTER
            blocked = f"awaiting confirmation until {due:%Y-%m-%d %H:%M}Z"

        proposals.append(
            Proposal(
                video_id=row["video_id"],
                pool_path=str(pool_path),
                title=row["title"] or pool_path.stem,
                artist=row["artist"],
                duration_ms=row["duration_ms"],
                server_item_id=match.item_id,
                server_path=match.server_path,
                server_container=match.container,
                playlists=playlists,
                bytes_reclaimed=pool_path.stat().st_size if pool_path.exists() else 0,
                ready=blocked is None,
                blocked_reason=blocked,
            )
        )

    proposals.sort(key=lambda p: (not p.ready, p.title.lower()))
    ready = [p for p in proposals if p.ready]
    return {
        "proposals": [asdict(p) for p in proposals],
        "ready_count": len(ready),
        "blocked_count": len(proposals) - len(ready),
        "bytes_reclaimable": sum(p.bytes_reclaimed for p in ready),
        "lookup_failures": failures,
        "max_per_apply": MAX_PER_APPLY,
        "plan_token": _token(proposals),
    }


def _verify_playlists_resolve(slugs: list[str], server_item_id: str) -> tuple[bool, str]:
    """Confirm Jellyfin now serves the user's file in every affected
    playlist.

    A locally valid m3u proves nothing about what the server will do with a
    cross-library path, and this runs immediately before an irreversible
    delete -- so it is checked against the server itself, not inferred.
    """
    jellyfin.trigger_scan()
    deadline = time.monotonic() + VERIFY_TIMEOUT_S
    outstanding = list(slugs)
    last = "not checked"

    while time.monotonic() < deadline:
        time.sleep(VERIFY_POLL_S)
        still = []
        for slug in outstanding:
            server_m3u = str(settings.m3u_path(slug))
            try:
                playlist_id = jellyfin.find_playlist_by_path(server_m3u)
                if playlist_id is None:
                    last = f"{slug}: playlist not indexed yet"
                    still.append(slug)
                    continue
                if server_item_id not in jellyfin.playlist_item_ids(playlist_id):
                    last = f"{slug}: replacement not resolved yet"
                    still.append(slug)
            except jellyfin.LookupFailed as exc:
                last = f"{slug}: {exc}"
                still.append(slug)
        outstanding = still
        if not outstanding:
            return True, "all affected playlists resolve the replacement"

    return False, f"timed out waiting for Jellyfin ({last})"


def apply(plan_token: str, video_ids: list[str]) -> dict:
    """Apply selected proposals, one at a time, each fully verified.

    Refuses outright if the plan has changed since it was previewed.
    """
    current = preview()
    if current["plan_token"] != plan_token:
        raise ValueError(
            "the library changed since this plan was previewed -- "
            "re-run the preview and check it again before applying"
        )

    by_id = {p["video_id"]: p for p in current["proposals"]}
    selected = []
    for vid in video_ids:
        p = by_id.get(vid)
        if p is None:
            raise ValueError(f"{vid} is not in the previewed plan")
        if not p["ready"]:
            raise ValueError(f"{vid} is not ready: {p['blocked_reason']}")
        selected.append(p)

    if len(selected) > MAX_PER_APPLY:
        raise ValueError(f"refusing to apply {len(selected)} at once (cap is {MAX_PER_APPLY})")

    applied, failed = [], []
    for p in selected:
        try:
            _apply_one(p)
            applied.append(p["video_id"])
        except Exception as exc:  # noqa: BLE001 -- one failure must not abort the rest
            log.exception("reconcile: failed for %s", p["video_id"])
            failed.append({"video_id": p["video_id"], "error": str(exc)})

    return {"applied": applied, "failed": failed}


def _apply_one(p: dict) -> None:
    """Repoint -> rewrite -> prove -> delete, in that order.

    Ordered so that a crash at any point leaves the playlist pointing at
    something that exists. The file is unlinked only after the server has
    confirmed it is serving the replacement.
    """
    video_id = p["video_id"]
    pool_path = Path(p["pool_path"])

    owned, why = _owns(pool_path, video_id)
    if not owned:
        raise ValueError(f"ownership check failed at apply time: {why}")

    with db.get_conn() as conn:
        external_id = db.upsert_external_track(
            conn,
            server_item_id=p["server_item_id"],
            server_path=p["server_path"],
            title=p["title"],
            artist=p["artist"],
            duration_ms=p["duration_ms"],
        )
        slugs = db.playlists_referencing_video(conn, video_id)
        db.repoint_video_to_external(conn, video_id, external_id)

    for slug in slugs:
        m3u.regenerate(slug)

    # Local check first: cheap, and catches a bad rewrite before we make
    # Jellyfin do work.
    for slug in slugs:
        if p["server_path"] not in m3u.read_entries(slug):
            _rollback(video_id, external_id, slugs)
            raise ValueError(f"m3u for {slug} does not contain the replacement after rewrite")

    ok, detail = _verify_playlists_resolve(slugs, p["server_item_id"])
    if not ok:
        _rollback(video_id, external_id, slugs)
        raise ValueError(f"replacement not confirmed by Jellyfin, rolled back: {detail}")

    with pool_lock():
        pool_path.unlink(missing_ok=True)
        remove_from_archive(video_id)
        with db.get_conn() as conn:
            db.delete_pool_track(conn, video_id)
            db.clear_pending_delete(conn, video_id)

    log.warning(
        "reconcile: deleted pool file %s (%s); playlists %s now use %s [item %s] -- %s",
        pool_path.name,
        video_id,
        ", ".join(slugs) or "(none)",
        p["server_path"],
        p["server_item_id"],
        detail,
    )


def _rollback(video_id: str, external_id: int, slugs: list[str]) -> None:
    """Put the playlists back on crate's own copy. Nothing has been deleted
    at this point, so this fully restores the previous state."""
    with db.get_conn() as conn:
        db.repoint_external_to_video(conn, external_id, video_id)
    for slug in slugs:
        try:
            m3u.regenerate(slug)
        except Exception:  # noqa: BLE001
            log.exception("reconcile: rollback failed to regenerate m3u for %s", slug)
    log.warning("reconcile: rolled %s back to the pool copy; nothing deleted", video_id)
