"""Get FLAC: turn an upgrade pick into a Lidarr album request, follow it, and
swap the song when the FLAC lands.

States a want moves through after you press Get FLAC:
  requested   looking the song up (MusicBrainz, then Lidarr)
  confirm     the MusicBrainz match is a guess; waiting for you to say yes
  searching   Lidarr was told to find the album
  fetched     Lidarr has files; waiting for the library to show the FLAC
  done        crate swapped its MP3 for the FLAC
  needs_manual  something stopped it; the note says what
"""

from __future__ import annotations

import logging
import time
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Optional

import musicbrainzngs

from . import db, fingerprint, lidarr, matching, media, reconcile, trash, upgrades
from .config import settings

log = logging.getLogger(__name__)

REQUESTED, CONFIRM, SEARCHING, FETCHED, DONE, NEEDS_MANUAL = (
    "requested", "confirm", "searching", "fetched", "done", "needs_manual",
)
ACTIVE = (REQUESTED, SEARCHING)
# Lidarr adds an artist's albums a little after the artist is added.
ALBUM_WAIT_S = 90
ALBUM_POLL_S = 5
# The FLAC can be in Lidarr's folder a while before the library lists it.
LIBRARY_WAIT_DAYS = 2
MB_SCORE_MIN = 90
MB_DURATION_TOLERANCE_MS = 5000
# Preference when choosing which album a song belongs to.
_TYPE_RANK = {"Album": 0, "EP": 1, "Single": 2}

_sleep = time.sleep


class RequestRefused(Exception):
    """Get FLAC can't start now; the message says why, in plain words."""


@dataclass
class Resolution:
    recording_id: str
    artist_id: str
    artist_name: str
    release_group_id: str
    album_title: str
    certain: bool


class NoMatch(Exception):
    pass


# --- MusicBrainz ------------------------------------------------------------------------------


def _release_group_rank(release: dict) -> tuple:
    rg = release.get("release-group") or {}
    primary = rg.get("primary-type") or rg.get("type") or ""
    secondary = rg.get("secondary-type-list") or []
    official = release.get("status", "Official") == "Official"
    return (
        bool(secondary),
        not official,
        _TYPE_RANK.get(primary, 3),
        release.get("date") or "9999",
    )


def pick_release_group(releases: list[dict]) -> Optional[dict]:
    """The album a song belongs to: an official studio album if there is one
    (not a compilation or live set), earliest first, else an EP or single."""
    usable = [r for r in releases if (r.get("release-group") or {}).get("id")]
    if not usable:
        return None
    best = min(usable, key=_release_group_rank)
    rg = best["release-group"]
    return {"id": rg["id"], "title": rg.get("title") or best.get("title") or ""}


def _credit_names(recording: dict) -> list[tuple[str, str]]:
    out = []
    for credit in recording.get("artist-credit") or []:
        artist = credit.get("artist") if isinstance(credit, dict) else None
        if artist and artist.get("id"):
            out.append((artist["id"], artist.get("name") or ""))
    return out


def resolve(title: str, artist: str, duration_ms: Optional[int]) -> Resolution:
    """Find the MusicBrainz recording, artist and album for a pool song."""
    try:
        result = musicbrainzngs.search_recordings(recording=title, artist=artist or "", limit=10)
    except Exception as exc:  # noqa: BLE001 -- musicbrainzngs raises many kinds
        raise NoMatch(f"MusicBrainz didn't answer: {exc}") from exc

    fits = []
    for rec in result.get("recording-list") or []:
        if int(rec.get("ext:score", 0)) < MB_SCORE_MIN:
            continue
        if matching.normalize_title(rec.get("title")) != matching.normalize_title(title):
            continue
        credits = _credit_names(rec)
        if not credits or not upgrades._artist_match(artist, [n for _, n in credits]):
            continue
        length = int(rec["length"]) if str(rec.get("length", "")).isdigit() else None
        if length and duration_ms and abs(length - duration_ms) > MB_DURATION_TOLERANCE_MS:
            continue
        group = pick_release_group(rec.get("release-list") or [])
        if group is None:
            continue
        fits.append((rec, credits[0], group, length))
    if not fits:
        raise NoMatch("no MusicBrainz recording matches this song")

    rec, (artist_id, artist_name), group, length = fits[0]
    # Sure only when every close match points to the same album and artist,
    # and MusicBrainz knows the length to check against.
    same = {(f[1][0], f[2]["id"]) for f in fits}
    certain = len(same) == 1 and length is not None and duration_ms is not None
    return Resolution(rec["id"], artist_id, artist_name, group["id"], group["title"], certain)


# --- starting a request -----------------------------------------------------------------------------


def can_request() -> bool:
    return lidarr.configured()


def _active_count(conn) -> int:
    return len(db.wants_in_status(conn, *ACTIVE))


def start(video_id: str) -> None:
    """Accept Get FLAC. Raises RequestRefused or upgrades.UnknownSong. The
    lookup and Lidarr work happen in run(), off the request."""
    if not can_request():
        raise RequestRefused("Lidarr isn't set up (LIDARR_URL and LIDARR_API_KEY)")
    with db.get_conn() as conn:
        want = db.get_want(conn, video_id)
        if want is None:
            raise upgrades.UnknownSong(video_id)
        if want["status"] not in (upgrades.CANDIDATE, upgrades.SNOOZED, upgrades.IGNORED, NEEDS_MANUAL):
            raise RequestRefused("This song already has a request")
        if _active_count(conn) >= settings.upgrades_max_requests:
            raise RequestRefused(
                f"{settings.upgrades_max_requests} requests are already running. Try again once one finishes."
            )
        db.update_want(conn, video_id, status=REQUESTED, note="Looking the song up")


def _stop(video_id: str, note: str) -> None:
    log.warning("FLAC request for %s stopped: %s", video_id, note)
    with db.get_conn() as conn:
        db.update_want(conn, video_id, status=NEEDS_MANUAL, note=note)


def _library_has_lossless(row: dict) -> bool:
    with db.get_conn() as conn:
        for lib in db.library_fingerprints_near(conn, row["duration_ms"], settings.match_duration_tolerance_ms):
            if (
                (lib["container"] or "").lower() in reconcile.LOSSLESS
                and matching.normalize_title(lib["title"]) == matching.normalize_title(row["title"])
                and upgrades._artist_match(row["artist"], [lib["artist"] or ""])
            ):
                return True
    return False


def run(video_id: str, *, confirmed: bool = False) -> None:
    """The request itself. Never raises: any trouble becomes a note on the want."""
    try:
        _run(video_id, confirmed)
    except lidarr.LidarrError as exc:
        _stop(video_id, str(exc))
    except Exception as exc:  # noqa: BLE001 -- a request must end in a visible state
        log.exception("FLAC request for %s failed", video_id)
        _stop(video_id, f"Unexpected error: {exc}")


def _run(video_id: str, confirmed: bool) -> None:
    with db.get_conn() as conn:
        row = db.get_pool_track(conn, video_id)
        want = db.get_want(conn, video_id)
    if row is None or want is None:
        return

    # The library may already have a FLAC (added since the picks refreshed).
    if _library_has_lossless(row):
        with db.get_conn() as conn:
            db.update_want(conn, video_id, status=FETCHED, note="A FLAC is already in the library")
        settle(video_id)
        return

    if confirmed and want["mb_release_group_id"]:
        res = Resolution(want["mbid_recording"], want["mb_artist_id"], "", want["mb_release_group_id"],
                         want["album_title"] or "", True)
    else:
        try:
            res = resolve(row["title"] or "", row["artist"] or "", row["duration_ms"])
        except NoMatch as exc:
            _stop(video_id, f"No MusicBrainz match: {exc}")
            return
        with db.get_conn() as conn:
            db.update_want(
                conn, video_id, mbid_recording=res.recording_id, mb_artist_id=res.artist_id,
                mb_release_group_id=res.release_group_id, album_title=res.album_title,
            )
        if not res.certain:
            with db.get_conn() as conn:
                db.update_want(conn, video_id, status=CONFIRM,
                               note=f'Is this the one? "{res.album_title}" by {res.artist_name}')
            return

    with db.get_conn() as conn:
        db.update_want(conn, video_id, note=f'Asking Lidarr for "{res.album_title}"')
    artist = lidarr.find_artist(res.artist_id) or lidarr.add_artist(res.artist_id)
    album = _wait_for_album(artist["id"], res.release_group_id)
    if album is None:
        _stop(video_id, f'Lidarr doesn\'t list "{res.album_title}" for this artist (album not found in Lidarr)')
        return
    lidarr.monitor_and_search(album["id"])
    with db.get_conn() as conn:
        db.update_want(
            conn, video_id, status=SEARCHING, requested_at=datetime.now(timezone.utc).isoformat(),
            lidarr_artist_id=artist["id"], lidarr_album_id=album["id"],
            note=f'Lidarr is looking for "{res.album_title}"',
        )


def _wait_for_album(artist_id: int, release_group_id: str) -> Optional[dict]:
    waited = 0
    while True:
        album = lidarr.find_album(artist_id, release_group_id)
        if album is not None or waited >= ALBUM_WAIT_S:
            return album
        _sleep(ALBUM_POLL_S)
        waited += ALBUM_POLL_S


def confirm(video_id: str, accept: bool) -> None:
    """Answer the "is this the one?" question."""
    with db.get_conn() as conn:
        want = db.get_want(conn, video_id)
        if want is None:
            raise upgrades.UnknownSong(video_id)
        if want["status"] != CONFIRM:
            raise RequestRefused("Nothing to confirm for this song")
        if accept:
            db.update_want(conn, video_id, status=REQUESTED, note="Asking Lidarr")
        else:
            db.update_want(conn, video_id, status=upgrades.CANDIDATE, note="Wrong match, not requested",
                           mbid_recording=None, mb_artist_id=None, mb_release_group_id=None, album_title=None)


def retry(video_id: str) -> None:
    """Try again after needs_manual."""
    with db.get_conn() as conn:
        want = db.get_want(conn, video_id)
        if want is None:
            raise upgrades.UnknownSong(video_id)
        if want["status"] != NEEDS_MANUAL:
            raise RequestRefused("Nothing to retry for this song")
        db.update_want(conn, video_id, status=upgrades.CANDIDATE, note=None)


# --- following a request ---------------------------------------------------------------------------------


def _age(want: dict, field: str) -> timedelta:
    raw = want.get(field)
    if not raw:
        return timedelta(0)
    return datetime.now(timezone.utc) - datetime.fromisoformat(raw)


def settle(video_id: str) -> None:
    """The FLAC is (or should be) in the library: index it, swap the song."""
    try:
        media.trigger_scan()
        fingerprint.index_library()
    except Exception as exc:  # noqa: BLE001 -- try the swap with what is indexed
        log.warning("couldn't refresh the library before swapping %s: %s", video_id, exc)
    outcome, detail = reconcile.reconcile_one(video_id)
    with db.get_conn() as conn:
        want = db.get_want(conn, video_id)
        if want is None:
            return
        if outcome in ("applied", "gone"):
            db.update_want(conn, video_id, status=DONE, note="Swapped for the FLAC")
        elif outcome == "held":
            db.update_want(conn, video_id, status=NEEDS_MANUAL, note=f"Reconcile held: {detail}")
        elif _age(want, "updated_at") > timedelta(days=LIBRARY_WAIT_DAYS):
            db.update_want(conn, video_id, status=NEEDS_MANUAL,
                           note="Lidarr has the files but the library never listed the FLAC")


def poll() -> None:
    """Every 15 minutes: see how each request is going."""
    with db.get_conn() as conn:
        stuck = [w for w in db.wants_in_status(conn, REQUESTED) if _age(w, "updated_at") > timedelta(minutes=10)]
    for want in stuck:  # the lookup died with a restart
        _stop(want["video_id"], "The request was interrupted. Try again.")
    with db.get_conn() as conn:
        waiting = db.wants_in_status(conn, SEARCHING, FETCHED)
    for want in waiting:
        vid = want["video_id"]
        try:
            if want["status"] == FETCHED:
                settle(vid)
                continue
            state = lidarr.album_state(want["lidarr_album_id"])
            if state["files"] > 0:
                with db.get_conn() as conn:
                    db.update_want(conn, vid, status=FETCHED, note="Downloaded, waiting for the library")
                settle(vid)
            elif state["queued"]:
                with db.get_conn() as conn:
                    db.update_want(conn, vid, note="Downloading")
            elif _age(want, "requested_at") > timedelta(days=settings.upgrades_give_up_days):
                _stop(vid, f"Nothing was found after {settings.upgrades_give_up_days} days (download timeout)")
        except lidarr.LidarrError as exc:
            log.warning("couldn't check the request for %s: %s", vid, exc)
        except Exception:  # noqa: BLE001 -- one bad request must not stop the rest
            log.exception("checking the request for %s failed", vid)


# --- swapping without being asked --------------------------------------------------------------------


def auto_swap(*, delay_seconds: float = 0.2) -> dict:
    """Swap every pool song the library now has a clearly better copy of.

    "Better" means lossless, and "the same" means the audio fingerprint
    agrees (reconcile_one's rule). Anything less sure is left for the manual
    reconcile page. Skipped while the library index is still being built:
    songs missing from a half-built index would just look unmatched.
    """
    if fingerprint.index_status().get("state") in ("listing", "indexing"):
        return {"skipped": "the fingerprint index is still running"}
    with db.get_conn() as conn:
        pool = db.list_pool_tracks(conn)
        busy = {w["video_id"] for w in db.wants_in_status(conn, REQUESTED, SEARCHING, FETCHED)}
    swapped = held = 0
    held_songs: list[dict] = []
    for row in pool:
        vid = row["video_id"]
        if vid in busy or trash.keeps_mp3(vid):
            continue
        outcome, detail = reconcile.reconcile_one(vid)
        if outcome == "applied":
            swapped += 1
            with db.get_conn() as conn:
                if db.get_want(conn, vid):
                    db.update_want(conn, vid, status=DONE, note="Swapped for a better library copy")
        elif outcome == "held":
            held += 1
            held_songs.append({"title": row["title"] or vid, "artist": row["artist"] or "", "reason": detail})
            log.info("auto swap: %r left alone: %s", row["title"], detail)
        time.sleep(delay_seconds)
    log.info("auto swap: %d swapped, %d left for a person to look at", swapped, held)
    return {"swapped": swapped, "held": held, "held_songs": held_songs}
