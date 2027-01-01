"""Reclaim pool files the user's own library already covers.

This is the one operation in crate that deletes a file on the strength of
deciding two recordings are the same. v0.2 did exactly that automatically,
from a title+artist string match, and wiped a playlist. So the shape here is
deliberately different:

* **Automatic only for the safest case.** Nothing in `scheduler.py` or the
  sync path may import this module. The one automatic use is
  `reconcile_one` (via upgrade_requests.auto_swap and Get FLAC): it swaps a
  pool song for a **lossless** library copy, and only when the audio
  fingerprint confirms it is the same recording. Everything else is a
  user action on the reconcile page.
* **Preview and apply are separate**, and apply re-derives the plan and
  refuses to run if it no longer matches the token the user was shown.
* **Stricter evidence than skip-download.** A tighter duration bound, plus
  positive ownership proof of the file being removed.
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
from functools import lru_cache
from pathlib import Path
from typing import Callable, Optional

from . import db, fingerprint, m3u, matching, media, tagging, trash
from .config import settings
from .downloader import pool_lock

log = logging.getLogger(__name__)

# Deletion demands more than skipping a download. A skip that guesses wrong
# costs one wrong track in a playlist; a delete that guesses wrong costs the
# file.
DELETE_TOLERANCE_MS = 2000

# No confirmation delay and no per-run cap. Both existed to bound an
# UNATTENDED delete, and reconcile is not unattended: you are shown the
# exact diff and click Apply. What actually prevents a wrong deletion is
# unchanged -- library-scoped candidates, ownership proof, and per-item
# verification against Jellyfin before any file is removed.

# How long to wait for Jellyfin to reflect a rewritten playlist.
VERIFY_TIMEOUT_S = 90
VERIFY_POLL_S = 3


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
    pool_container: Optional[str] = None
    pool_bitrate_kbps: Optional[int] = None
    playlists: list[str] = field(default_factory=list)
    bytes_reclaimed: int = 0
    ready: bool = False
    blocked_reason: Optional[str] = None
    # "metadata" (title, artist and duration agree) or "fingerprint" (the
    # audio itself matched), with a short human-readable reason.
    match_method: Optional[str] = None
    match_detail: Optional[str] = None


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


def _your_playlist_files() -> Optional[set[str]]:
    """File names on the playlists crate doesn't manage, or None when the
    server can't be asked."""
    if not media.is_configured():
        return set()
    with db.get_conn() as conn:
        slugs = {p.slug for p in db.list_playlists(conn)}
    try:
        return media.other_playlist_filenames(slugs)
    except media.LookupFailed as exc:
        log.warning("reconcile: couldn't read your playlists: %s", exc)
        return None


def _on_your_own_playlist(pool_path: Path, others: Optional[set[str]]) -> Optional[str]:
    """Why this file must stay because of a playlist crate doesn't manage, or
    None. Swapping only rewrites crate's playlists, so deleting the file would
    silently drop the song from that one."""
    if others is None:
        return "couldn't check your own playlists on the server"
    if pool_path.name in others:
        return "it's on a playlist you made on the server, and deleting the file would remove it there"
    return None


def _proposal_for(
    row: dict, use_fp: bool, your_files: Callable[[], Optional[set[str]]]
) -> tuple[Optional[Proposal], int]:
    """The reclaim proposal for one pool song, or None when the library has
    no match. The int is 1 when the library lookup itself failed."""
    failed = 0
    pool_path = Path(row["path"])
    match, method, detail = None, None, None
    try:
        candidates = media.search_external(row["title"] or pool_path.stem)
    except media.LookupFailed as exc:
        failed = 1
        log.warning("reconcile: lookup failed for %r: %s", row["title"], exc)
        candidates = []

    # crate's own file showing up as "the library copy" means the pool is
    # listed in EXTERNAL_LIBRARY_IDS by mistake. Deleting it would delete both.
    candidates = [c for c in candidates if Path(c.server_path).name != pool_path.name]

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
            match, method, detail = cand, "metadata", verdict.reason
            break

    if use_fp:
        match, method, detail = _check_with_fingerprint(row, pool_path, match, method, detail)
    if match is None or Path(match.server_path).name == pool_path.name:
        return None, failed

    pool_quality = tagging.read_audio_quality(pool_path)
    owned, why = _owns(pool_path, row["video_id"])
    with db.get_conn() as conn:
        playlists = db.playlists_referencing_video(conn, row["video_id"])

    blocked = None if owned else f"not crate's to delete: {why}"
    blocked = blocked or _on_your_own_playlist(pool_path, your_files())

    proposal = Proposal(
        video_id=row["video_id"],
        pool_path=str(pool_path),
        title=row["title"] or pool_path.stem,
        artist=row["artist"],
        duration_ms=row["duration_ms"],
        server_item_id=match.item_id,
        server_path=match.server_path,
        server_container=match.container,
        pool_container=pool_quality[0],
        pool_bitrate_kbps=pool_quality[1],
        playlists=playlists,
        bytes_reclaimed=pool_path.stat().st_size if pool_path.exists() else 0,
        ready=blocked is None,
        blocked_reason=blocked,
        match_method=method,
        match_detail=detail,
    )
    return proposal, failed


def preview() -> dict:
    """Compute what could be reclaimed. Mutates nothing except the cached
    fingerprints of pool files.

    Every pool track is checked against the user's own libraries. A
    proposal is only `ready` once it has also cleared the confirmation
    delay with the same server item.
    """
    with db.get_conn() as conn:
        pool = db.list_pool_tracks(conn)

    proposals: list[Proposal] = []
    failures = 0

    use_fp = _fingerprints_usable()

    # Read once per preview, and only if something matches.
    your_files = lru_cache(maxsize=1)(_your_playlist_files)

    for row in pool:
        proposal, failed = _proposal_for(row, use_fp, your_files)
        failures += failed
        if proposal is not None:
            proposals.append(proposal)

    proposals.sort(key=lambda p: (not p.ready, p.title.lower()))
    ready = [p for p in proposals if p.ready]
    return {
        "proposals": [asdict(p) for p in proposals],
        "ready_count": len(ready),
        "blocked_count": len(proposals) - len(ready),
        "bytes_reclaimable": sum(p.bytes_reclaimed for p in ready),
        "lookup_failures": failures,
        "max_per_apply": None,  # unlimited; kept so the UI can stay generic
        "fingerprint_index": {**fingerprint.index_status(), "enabled": settings.fingerprint_enabled and fingerprint.available()},
        "plan_token": _token(proposals),
    }


LOSSLESS = {"flac", "alac", "wav", "ape", "wv", "aiff", "aif"}


def reconcile_one(video_id: str) -> tuple[str, str]:
    """Swap one pool song for its lossless library copy, but only when the
    fingerprint says it is the same recording. Returns (outcome, detail):
    "applied", "gone" (already reclaimed), "missing" (the library has no
    match yet), or "held" (a person should look; nothing was changed).

    The same checks and rollback as apply(): _apply_one proves the server
    serves the replacement before the pool file is deleted."""
    with db.get_conn() as conn:
        row = db.get_pool_track(conn, video_id)
    if row is None:
        return "gone", "no pool copy any more"
    proposal, _ = _proposal_for(row, _fingerprints_usable(), _your_playlist_files)
    if proposal is None:
        return "missing", "the library doesn't have it yet"
    if not proposal.ready:
        return "held", proposal.blocked_reason or "not ready"
    container = (proposal.server_container or "").lower()
    if container not in LOSSLESS:
        return "held", f"the library copy is {container or 'not lossless'}, not lossless"
    if not (proposal.match_method == "fingerprint" or "audio agrees" in (proposal.match_detail or "")):
        return "held", f"the audio match isn't confirmed ({proposal.match_detail})"
    try:
        _apply_one(asdict(proposal))
    except Exception as exc:  # noqa: BLE001 -- _apply_one has already rolled back
        log.exception("reconcile: could not swap %s", video_id)
        return "held", f"the swap failed and was rolled back: {exc}"
    return "applied", proposal.match_detail or ""


def _fingerprints_usable() -> bool:
    if not settings.fingerprint_enabled or not fingerprint.available():
        return False
    with db.get_conn() as conn:
        return db.library_fingerprint_counts(conn)["fingerprinted"] > 0


def _check_with_fingerprint(row, pool_path: Path, match, method, detail):
    """Let the audio confirm, overrule or supply the match.

    * A metadata match whose library file is indexed must also sound the
      same; if the fingerprints disagree, it is dropped. Names can lie,
      audio can't.
    * With no metadata match, the closest-sounding indexed library item is
      used. This is what catches the same song under another language's
      title or artist, or with differently written version suffixes.

    A fingerprint that can't be computed changes nothing either way.
    """
    try:
        fp = fingerprint.pool_fingerprint(row["video_id"], pool_path)
    except fingerprint.FingerprintError as exc:
        log.warning("reconcile: %s", exc)
        return match, method, detail

    if match is not None:
        with db.get_conn() as conn:
            blob = db.get_library_fingerprint(conn, match.item_id)
        if blob is None:
            return match, method, detail
        sim = fingerprint.compare(fp, fingerprint.unpack(blob))
        if sim.matched:
            return match, method, f"{detail}; audio agrees ({sim.bit_error:.0%} bits differ)"
        log.info(
            "reconcile: names match but audio does not for %r -> %s (%.0f%% bits differ)",
            row["title"], match.server_path, sim.bit_error * 100,
        )
        match = None

    found = fingerprint.best_library_match(fp, row["duration_ms"])
    if found is None:
        return None, None, None
    # A radio edit or live take can share most of its first two minutes
    # with the album version. When the titles say they're different
    # versions, believe them.
    if matching.version_markers(row["title"]) != matching.version_markers(found.candidate.title):
        log.info(
            "reconcile: audio matches but versions differ for %r -> %r",
            row["title"], found.candidate.title,
        )
        return None, None, None
    sim = found.similarity
    return (
        found.candidate,
        "fingerprint",
        f"audio match, {sim.bit_error:.0%} bits differ over {sim.overlap_items * fingerprint.ITEM_SECONDS:.0f}s",
    )


def _verify_playlists_resolve(slugs: list[str], server_item_id: str) -> tuple[bool, str]:
    """Confirm Jellyfin now serves the user's file in every affected
    playlist.

    A locally valid m3u proves nothing about what the server will do with a
    cross-library path, and this runs immediately before an irreversible
    delete -- so it is checked against the server itself, not inferred.
    """
    media.trigger_scan()
    deadline = time.monotonic() + VERIFY_TIMEOUT_S
    outstanding = list(slugs)
    last = "not checked"

    while time.monotonic() < deadline:
        time.sleep(VERIFY_POLL_S)
        still = []
        for slug in outstanding:
            try:
                playlist_id = media.find_playlist_for_slug(slug)
                if playlist_id is None:
                    last = f"{slug}: playlist not indexed yet"
                    still.append(slug)
                    continue
                if server_item_id not in media.playlist_item_ids(playlist_id):
                    last = f"{slug}: replacement not resolved yet"
                    still.append(slug)
            except media.LookupFailed as exc:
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
        # Exactly the entries being moved, so a rollback can't touch entries
        # that were using the library file already.
        moved = db.playlist_item_ids_for_video(conn, video_id)
        db.repoint_video_to_external(conn, video_id, external_id)
        # Durable link, so the next pull knows this id is covered. The id
        # stays in the download archive; removing it made yt-dlp fetch the
        # song again and flip the playlist back to the pool copy.
        db.set_video_link(conn, video_id, external_id)

    try:
        for slug in slugs:
            m3u.regenerate(slug)

        # Local check first: cheap, and catches a bad rewrite before we make
        # Jellyfin do work.
        for slug in slugs:
            if p["server_path"] not in m3u.read_entries(slug):
                raise ValueError(f"m3u for {slug} does not contain the replacement after rewrite")

        ok, detail = _verify_playlists_resolve(slugs, p["server_item_id"])
        if not ok:
            raise ValueError(f"replacement not confirmed by Jellyfin, rolled back: {detail}")

        # A favourite follows the song. If the server can't say who has one,
        # the old copy stays.
        if media.is_configured():
            media.carry_favourites(pool_path.name, p["server_item_id"])

        with pool_lock():
            # The row goes first: the database refuses if a sync pointed a
            # playlist back at this copy meanwhile, and then the file stays.
            with db.get_conn() as conn:
                row = db.get_pool_track(conn, video_id) or {"video_id": video_id}
                db.delete_pool_track(conn, video_id)
                trash.put(conn, row, pool_path, trash.SWAPPED, slugs)
    except Exception:
        _rollback(video_id, moved, slugs)
        raise

    log.warning(
        "reconcile: removed pool file %s (%s); playlists %s now use %s [item %s] -- %s",
        pool_path.name,
        video_id,
        ", ".join(slugs) or "(none)",
        p["server_path"],
        p["server_item_id"],
        detail,
    )


def _rollback(video_id: str, moved: list[int], slugs: list[str]) -> None:
    """Put the playlists back on crate's own copy. Nothing has been deleted
    at this point, so this fully restores the previous state."""
    with db.get_conn() as conn:
        db.repoint_items_to_video(conn, moved, video_id)
        db.delete_video_link(conn, video_id)
    for slug in slugs:
        try:
            m3u.regenerate(slug)
        except Exception:  # noqa: BLE001
            log.exception("reconcile: rollback failed to regenerate m3u for %s", slug)

    # Tell the server too. Restoring the m3u on disk isn't enough: Jellyfin
    # keeps serving whatever it last indexed, so without this the playlist
    # still shows the replacement crate just backed out of.
    try:
        media.trigger_scan()
    except Exception:  # noqa: BLE001 -- rollback must not raise
        log.exception("reconcile: rollback could not trigger a rescan")

    log.warning("reconcile: rolled %s back to the pool copy; nothing deleted", video_id)
