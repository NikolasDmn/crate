"""FLAC upgrade picks: songs you play a lot that exist only as crate's YouTube copy.

The scrobble server (Maloja) says what you play. A play count is matched to
a pool song by name, and the most played ones become "wants" you can accept
(get a FLAC), snooze or hide. This module only reads and records choices.
It never touches a file.
"""

from __future__ import annotations

import logging
import math
import re
import time
import unicodedata
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Optional

import httpx

from . import db, lidarr, maloja, matching, tagging
from .config import settings

log = logging.getLogger(__name__)

WINDOW_DAYS = 90
# Last-played times cost one request each, so only the best candidates get one.
LAST_PLAYED_LIMIT = 30
LIST_LIMIT = 100
SNOOZE_GROWTH = 1.5

# Statuses a person sets by hand (PR 2 adds the request statuses).
CANDIDATE, SNOOZED, IGNORED = "candidate", "snoozed", "ignored"

_PAREN = re.compile(r"\([^)]*\)|\[[^\]]*\]")
_FEAT = re.compile(r"\b(feat|ft|featuring)\b.*", re.I)
_NOT_WORD = re.compile(r"[\W_]+")


def norm(s: Optional[str]) -> str:
    """Comparison form of a title or artist. NFKC and unicode word characters,
    so Japanese-only titles keep their text. The ASCII-only matching.normalize
    turns them into an empty string, which would match everything."""
    return _NOT_WORD.sub("", unicodedata.normalize("NFKC", s or "").casefold())


def norm_title(s: Optional[str]) -> str:
    text = _FEAT.sub(" ", _PAREN.sub(" ", unicodedata.normalize("NFKC", s or "")))
    return norm(text)


def _artist_match(pool_artist: Optional[str], names: list[str]) -> bool:
    pool = norm(matching.strip_channel_suffix(pool_artist))
    if not pool:
        return False
    for name in [*names, " ".join(names)]:
        n = norm(name)
        if not n:
            continue
        if n == pool:
            return True
        # Short names only match whole, as in matching.artists_overlap.
        if min(len(n), len(pool)) >= 5 and (n in pool or pool in n):
            return True
    return False


def _same_song(entry: maloja.ChartEntry, row: dict) -> bool:
    title = norm_title(entry.title)
    if not title or title != norm_title(row["title"]):
        return False
    if matching.version_markers(entry.title) != matching.version_markers(row["title"]):
        return False
    if not _artist_match(row["artist"], entry.artists):
        return False
    if entry.length_s and row["duration_ms"]:
        if abs(entry.length_s * 1000 - row["duration_ms"]) > settings.match_duration_tolerance_ms:
            return False
    return True


def match_plays(
    all_time: list[maloja.ChartEntry], recent: list[maloja.ChartEntry], pool: list[dict]
) -> dict[str, dict]:
    """{video_id: {plays_all, plays_90d, names}} for pool songs with plays.
    Several scrobble spellings of one song add up."""
    by_title: dict[str, list[dict]] = {}
    for row in pool:
        by_title.setdefault(norm_title(row["title"]), []).append(row)

    found: dict[str, dict] = {}

    def add(entries: list[maloja.ChartEntry], key: str) -> None:
        for e in entries:
            for row in by_title.get(norm_title(e.title), []):
                if _same_song(e, row):
                    hit = found.setdefault(
                        row["video_id"],
                        {"plays_all": 0, "plays_90d": 0, "artists": e.artists, "title": e.title},
                    )
                    hit[key] += e.plays
                    break

    add(all_time, "plays_all")
    add(recent, "plays_90d")
    return found


def _owned_in_library(conn, row: dict) -> bool:
    """The library already has this song (any format): reconcile deals with
    it, so it isn't an upgrade to go and fetch."""
    if not row["duration_ms"]:
        return False
    for lib in db.library_fingerprints_near(conn, row["duration_ms"], settings.match_duration_tolerance_ms):
        # Own comparison, not matching.compare: that one drops non-ASCII
        # artist names, so a Japanese artist would never match.
        if (
            norm_title(row["title"])
            and norm_title(lib["title"]) == norm_title(row["title"])
            and matching.version_markers(lib["title"]) == matching.version_markers(row["title"])
            and _artist_match(row["artist"], [lib["artist"] or ""])
        ):
            return True
    return False


def score(plays_all: int, plays_90d: int) -> int:
    return plays_90d * 2 + plays_all


def refresh(*, today: Optional[date] = None) -> dict:
    """Pull play counts and update the wants. Raises maloja.MalojaError when
    Maloja can't be reached, leaving the last good counts in place."""
    if not maloja.configured():
        raise maloja.MalojaError("Maloja isn't set up (MALOJA_URL)")
    today = today or date.today()
    all_time = maloja.track_charts()
    recent = maloja.track_charts(today - timedelta(days=WINDOW_DAYS))

    with db.get_conn() as conn:
        pool = db.list_pool_tracks(conn)
        linked = {r["video_id"] for r in conn.execute("SELECT video_id FROM video_links")}
        pool = [r for r in pool if r["video_id"] not in linked]
        found = match_plays(all_time, recent, pool)

        counts, new = [], []
        for vid, hit in found.items():
            counts.append({"video_id": vid, "plays_all": hit["plays_all"],
                           "plays_90d": hit["plays_90d"], "last_played": None})
        # Newest scrobble time for the best few; a failure just leaves it blank.
        best = sorted(counts, key=lambda c: score(c["plays_all"], c["plays_90d"]), reverse=True)
        for c in best[:LAST_PLAYED_LIMIT]:
            if c["plays_all"] < settings.upgrades_threshold:
                continue
            hit = found[c["video_id"]]
            try:
                c["last_played"] = maloja.last_played(hit["artists"], hit["title"])
            except maloja.MalojaError as exc:
                log.warning("couldn't get last play of %r: %s", hit["title"], exc)
        db.replace_play_counts(conn, counts)

        by_id = {r["video_id"]: r for r in pool}
        for c in counts:
            if c["plays_all"] < settings.upgrades_threshold:
                continue
            want = db.get_want(conn, c["video_id"])
            if want is None:
                if _owned_in_library(conn, by_id[c["video_id"]]):
                    continue
                db.insert_want(conn, c["video_id"], c["plays_all"])
                new.append(c["video_id"])
            elif want["status"] == SNOOZED and c["plays_all"] >= (want["snooze_until_plays"] or 0):
                db.update_want(conn, c["video_id"], status=CANDIDATE,
                               plays_at_last_prompt=c["plays_all"], snooze_until_plays=None)
                new.append(c["video_id"])
        db.set_meta(conn, "upgrades_refreshed_at", datetime.now(timezone.utc).isoformat())
    log.info("upgrade picks refreshed: %d songs with plays, %d new", len(counts), len(new))
    return {"matched": len(counts), "new": new}


# --- what the page shows -----------------------------------------------------------


def _quality(path: str) -> Optional[str]:
    container, kbps = tagging.read_audio_quality(Path(path))
    if not container:
        return None
    return f"{container.upper()} {kbps}k" if kbps else container.upper()


def _days_ago(ts: Optional[int], now: float) -> Optional[int]:
    return None if ts is None else max(0, int((now - ts) // 86400))


def _view(w: dict, now: float) -> dict:
    return {
        "video_id": w["video_id"],
        "title": w["title"],
        "artist": w["artist"],
        "plays_all": w["plays_all"],
        "plays_90d": w["plays_90d"],
        "last_played_days": _days_ago(w["last_played"], now),
        "quality": _quality(w["path"]),
        "status": w["status"],
        "snooze_until_plays": w["snooze_until_plays"],
        "note": w["note"],
        "album": w["album_title"],
        "links": mb_links(w),
        "art": f"/listen/api/cover/{w['video_id']}",
    }


def overview(*, now: Optional[float] = None) -> dict:
    now = now or time.time()
    with db.get_conn() as conn:
        wants = db.wants_with_plays(conn)
        refreshed = db.get_meta(conn, "upgrades_refreshed_at")
    ranked = sorted(wants, key=lambda w: score(w["plays_all"], w["plays_90d"]), reverse=True)
    open_ = [w for w in ranked if w["status"] == CANDIDATE]
    # Songs with a Get FLAC request, the ones needing a person first.
    order = {"confirm": 0, "needs_manual": 1, "requested": 2, "searching": 2, "fetched": 2, "done": 3}
    requests = sorted((w for w in ranked if w["status"] in order), key=lambda w: order[w["status"]])
    done = [w for w in requests if w["status"] == "done"][:10]
    requests = [w for w in requests if w["status"] != "done"] + done
    return {
        "enabled": maloja.configured(),
        "can_request": lidarr.configured(),
        "requests": [_view(w, now) for w in requests],
        "refreshed_at": refreshed,
        "threshold": settings.upgrades_threshold,
        "picks": [_view(w, now) for w in open_[: settings.upgrades_queue_size]],
        "candidates": [_view(w, now) for w in open_[settings.upgrades_queue_size : LIST_LIMIT]],
        "snoozed": [_view(w, now) for w in ranked if w["status"] == SNOOZED],
        "hidden": [_view(w, now) for w in ranked if w["status"] == IGNORED],
    }


# --- what you decide ---------------------------------------------------------------------


class UnknownSong(KeyError):
    pass


class Busy(Exception):
    """The song has a Get FLAC request going, so it can't be hidden or snoozed."""


def _counts(conn, video_id: str) -> int:
    row = conn.execute("SELECT plays_all FROM play_counts WHERE video_id = ?", (video_id,)).fetchone()
    return row["plays_all"] if row else 0


def _require(conn, video_id: str) -> dict:
    want = db.get_want(conn, video_id)
    if want is None:
        raise UnknownSong(video_id)
    return want


def _require_open(conn, video_id: str) -> dict:
    want = _require(conn, video_id)
    if want["status"] not in (CANDIDATE, SNOOZED, IGNORED):
        raise Busy(f"This song has a request ({want['status']})")
    return want


def snooze(video_id: str) -> None:
    """Not now: come back once plays have grown by half."""
    with db.get_conn() as conn:
        _require_open(conn, video_id)
        plays = _counts(conn, video_id)
        db.update_want(conn, video_id, status=SNOOZED, plays_at_last_prompt=plays,
                       snooze_until_plays=math.ceil(plays * SNOOZE_GROWTH))


def ignore(video_id: str) -> None:
    with db.get_conn() as conn:
        _require_open(conn, video_id)
        db.update_want(conn, video_id, status=IGNORED)


def restore(video_id: str) -> None:
    with db.get_conn() as conn:
        _require_open(conn, video_id)
        db.update_want(conn, video_id, status=CANDIDATE, snooze_until_plays=None,
                       plays_at_last_prompt=_counts(conn, video_id))


# --- Discord digest -------------------------------------------------------------------------


def digest(new: list[str], *, today: Optional[date] = None) -> bool:
    """One message a day, only when something new crossed the threshold.
    Returns whether one was sent."""
    if not (settings.upgrades_digest and settings.discord_webhook_url and new):
        return False
    today_s = (today or date.today()).isoformat()
    with db.get_conn() as conn:
        if db.get_meta(conn, "upgrades_digest_day") == today_s:
            return False
    view = overview()
    fresh = set(new)
    top = [p for p in view["picks"] + view["candidates"] if p["video_id"] in fresh][:3]
    if not top:
        return False
    lines = [f"{i}. {p['title']} by {p['artist']} ({p['plays_all']} plays)" for i, p in enumerate(top, 1)]
    text = "Songs you play a lot that are only from YouTube so far:\n" + "\n".join(lines)
    if settings.public_url:
        text += f"\nGet FLACs: {settings.public_url.rstrip('/')}/"
    try:
        httpx.post(settings.discord_webhook_url, json={"content": text}, timeout=15).raise_for_status()
    except httpx.HTTPError as exc:
        # Not the error itself: it quotes the webhook URL, which is a secret.
        status = getattr(getattr(exc, "response", None), "status_code", None)
        log.warning("couldn't send the upgrade digest: %s", status or type(exc).__name__)
        return False
    with db.get_conn() as conn:
        db.set_meta(conn, "upgrades_digest_day", today_s)
    return True


def run_daily() -> str | None:
    """The scheduled job: refresh, then maybe tell Discord. Returns what went
    wrong, if anything."""
    try:
        result = refresh()
    except maloja.MalojaError as exc:
        log.warning("upgrade picks not refreshed: %s", exc)
        return f"Maloja: {exc}"
    digest(result["new"])
    return None


def mb_links(want: dict) -> dict:
    links = {}
    if want.get("mbid_recording"):
        links["musicbrainz"] = f"https://musicbrainz.org/recording/{want['mbid_recording']}"
    if settings.lidarr_url and want.get("mb_artist_id"):
        base = settings.lidarr_url.rstrip("/")
        links["lidarr"] = (
            f"{base}/album/{want['mb_release_group_id']}"
            if want.get("mb_release_group_id") else f"{base}/artist/{want['mb_artist_id']}"
        )
    return links


