"""Daily mixes: picks songs for 2-3 genre playlists from ListenBrainz.

This module only chooses. Nothing here writes to the pool, the playlists or
the music server, so `crate daily preview` is safe to run any time.

Each mix is about half songs you already know, a quarter library songs you
hardly play, and a quarter new songs ListenBrainz recommends. The new ones
are the only part that needs a download.
"""

from __future__ import annotations

import logging
import random
import re
import time
from dataclasses import dataclass, field
from datetime import date

import httpx

from . import media, ytmusic
from .config import settings

log = logging.getLogger(__name__)

LB_API = "https://api.listenbrainz.org/1"
MAX_PAGE = 100  # ListenBrainz caps a page of stats at 100
LOOKUP_BATCH = 40
# Waits between tries when ListenBrainz sends back something unusable.
_RETRY_WAITS = (2.0, 8.0)
_sleep = time.sleep

# Words that mark another version of a song. A hit that has one of these when
# the wanted title doesn't is skipped.
_BAD_VERSION = ("live", "remix", "cover", "karaoke", "instrumental", "sped up", "slowed", "reverb", "8d")

# First match wins, so keep the narrow families above the broad ones.
_FAMILIES: list[tuple[str, tuple[str, ...]]] = [
    ("Japanese", ("j-pop", "jpop", "j-rock", "jrock", "japanese", "anime", "city pop", "vocaloid")),
    ("Rap", ("hip hop", "hip-hop", "rap", "trap", "drill", "grime")),
    ("Metal", ("metal", "hardcore", "grindcore")),
    ("Electronic", ("electronic", "electro", "house", "techno", "edm", "synth", "dance", "trance", "dubstep", "drum and bass")),
    ("R&B", ("r&b", "rnb", "soul", "funk", "neo soul")),
    ("Rock", ("rock", "indie", "alternative", "punk", "grunge", "shoegaze", "emo")),
    ("Pop", ("pop",)),
    ("Jazz", ("jazz", "blues", "bossa")),
    ("Classical", ("classical", "orchestral", "soundtrack", "score", "piano")),
]


class DailyFailed(Exception):
    """ListenBrainz could not be asked, or answered something unusable."""


@dataclass
class Song:
    artist: str
    title: str
    mbid: str | None = None
    duration_ms: int | None = None
    plays: int = 0
    score: float = 0.0
    tags: list[str] = field(default_factory=list)
    family: str | None = None
    # Set for a song from the library.
    item_id: str | None = None
    server_path: str | None = None
    # Set when the song came from YouTube Music already, so no search is needed.
    video_id: str | None = None


@dataclass
class Pick:
    kind: str  # "known" | "library" | "new"
    song: Song
    video_id: str | None = None
    note: str = ""


@dataclass
class Mix:
    slug: str
    title: str
    family: str
    picks: list[Pick]
    # Spare new songs, tried in order when a pick has no good YouTube match.
    reserve: list[Song] = field(default_factory=list)


# --- small helpers -------------------------------------------------------------


def norm(text: str | None) -> str:
    """Lowercase, no brackets, no feat., no punctuation: the same song from two
    sources compares equal."""
    t = (text or "").lower()
    t = re.sub(r"[\(\[].*?[\)\]]", " ", t)
    t = re.sub(r"\b(feat|ft|featuring)\b.*", " ", t)
    t = re.sub(r"[^\w\s]", " ", t)
    return " ".join(t.split())


def key(artist: str | None, title: str | None) -> tuple[str, str]:
    return norm(artist), norm(title)


def family_of(tags: list[str]) -> str | None:
    """The genre family for tags listed most-voted first."""
    for tag in tags:
        t = tag.lower()
        for name, words in _FAMILIES:
            if any(w in t for w in words):
                return name
    return None


# --- ListenBrainz --------------------------------------------------------------


def _get(path: str, params: dict | None = None) -> dict:
    """One ListenBrainz call. A busy server, a dropped connection or a reply
    that isn't JSON usually passes, so those are tried a few times."""
    for wait in (*_RETRY_WAITS, None):
        try:
            with httpx.Client(timeout=30.0, headers={"User-Agent": "crate-daily"}) as client:
                resp = client.get(f"{LB_API}{path}", params=params)
            if resp.status_code == 204:
                return {}
            resp.raise_for_status()
            return resp.json()
        except httpx.HTTPStatusError as exc:
            code = exc.response.status_code
            error = DailyFailed(f"ListenBrainz request failed: {exc}")
            if code != 429 and code < 500:
                raise error from exc
        except httpx.HTTPError as exc:
            error = DailyFailed(f"ListenBrainz request failed: {exc}")
        except ValueError:
            error = DailyFailed(
                f"ListenBrainz returned unparseable JSON for {path} "
                f"(HTTP {resp.status_code}, {resp.headers.get('content-type')}): {resp.text[:120]!r}"
            )
        if wait is None:
            raise error
        log.info("%s; trying again in %.0fs", error, wait)
        _sleep(wait)


def _optional(what: str, call, empty):
    """A source the mixes can do without: its failure is logged, not fatal."""
    try:
        return call()
    except DailyFailed as exc:
        log.warning("%s unavailable: %s", what, exc)
        return empty


def top_recordings(user: str, period: str, limit: int = 300) -> list[Song]:
    """The user's most played songs for a period (quarter, all_time, ...)."""
    songs: list[Song] = []
    while len(songs) < limit:
        data = _get(
            f"/stats/user/{user}/recordings",
            {"range": period, "count": MAX_PAGE, "offset": len(songs)},
        )
        rows = (data.get("payload") or {}).get("recordings") or []
        for r in rows:
            if r.get("artist_name") and r.get("track_name"):
                songs.append(
                    Song(
                        artist=r["artist_name"],
                        title=r["track_name"],
                        mbid=r.get("recording_mbid"),
                        plays=int(r.get("listen_count") or 0),
                    )
                )
        if len(rows) < MAX_PAGE:
            break
    return songs[:limit]


def heard_songs(user: str, limit: int = 300) -> list[Song]:
    """Most played songs: the last quarter, or a longer range when
    ListenBrainz has no quarter stats for this user (it answers 204)."""
    for period in ("quarter", "this_year", "all_time"):
        songs = top_recordings(user, period, limit)
        if songs:
            return songs
    return []


def weekly_playlists(user: str, limit: int = 3) -> list[tuple[str, float]]:
    """(recording mbid, score) from the playlists ListenBrainz makes for the
    user (Weekly Exploration, Weekly Jams), newest first. Earlier songs rank
    higher."""
    data = _get(f"/user/{user}/playlists/createdfor")
    mbids: list[tuple[str, float]] = []
    for entry in (data.get("playlists") or [])[:limit]:
        ident = (entry.get("playlist") or {}).get("identifier") or ""
        playlist_id = ident.rstrip("/").rsplit("/", 1)[-1]
        if not playlist_id:
            continue
        tracks = (_get(f"/playlist/{playlist_id}").get("playlist") or {}).get("track") or []
        for n, t in enumerate(tracks):
            ids = t.get("identifier") or []
            ids = [ids] if isinstance(ids, str) else ids
            for i in ids:
                if "/recording/" in i:
                    mbids.append((i.rsplit("/", 1)[-1], 10.0 - n / 100))
    return mbids


def radio_candidates(heard: list[Song], families: list[str], seeds: int = 6) -> list[Song]:
    """New songs from YouTube Music's radio, seeded from the most played
    songs of each genre. They already have a video id. A seed that can't be
    found or a radio that fails is skipped."""
    out: list[Song] = []
    for family in families:
        top = sorted((s for s in heard if s.family == family), key=lambda s: -s.plays)[:seeds]
        for seed in top:
            try:
                vid = ytmusic.find_video(seed.title, seed.artist)
                if not vid:
                    continue
                for n, t in enumerate(ytmusic.related(vid, 25)):
                    if not t.get("artist") or not t.get("title"):
                        continue
                    out.append(
                        Song(
                            artist=t["artist"],
                            title=t["title"],
                            duration_ms=t.get("duration_ms"),
                            video_id=t["video_id"],
                            family=family,
                            score=1.0 - n / 100,
                        )
                    )
            except ytmusic.SearchFailed as exc:
                log.warning("radio seeded from %r failed: %s", seed.title, exc)
    return out


def recent_keys(user: str, days: int = 7) -> set[tuple[str, str]]:
    """Songs heard in the last `days` days."""
    seen: set[tuple[str, str]] = set()
    min_ts = int(time.time()) - days * 86400
    max_ts: int | None = None
    for _ in range(30):
        params: dict = {"count": MAX_PAGE, "min_ts": min_ts}
        if max_ts:
            params["max_ts"] = max_ts
        data = _get(f"/user/{user}/listens", params)
        listens = (data.get("payload") or {}).get("listens") or []
        for item in listens:
            meta = item.get("track_metadata") or {}
            seen.add(key(meta.get("artist_name"), meta.get("track_name")))
        if len(listens) < MAX_PAGE:
            break
        max_ts = min(item["listened_at"] for item in listens)
    return seen


def recommendations(user: str, count: int = 100) -> list[tuple[str, float]]:
    """(recording mbid, score) from ListenBrainz's collaborative filtering,
    best first. Empty if it has none for this user yet."""
    data = _get(f"/cf/recommendation/user/{user}/recording", {"count": count})
    rows = (data.get("payload") or {}).get("mbids") or []
    return [(r["recording_mbid"], float(r.get("score") or 0)) for r in rows if r.get("recording_mbid")]


def lookup(mbids: list[str]) -> dict[str, Song]:
    """Artist, title, length and tags for recordings, by mbid."""
    found: dict[str, Song] = {}
    for i in range(0, len(mbids), LOOKUP_BATCH):
        batch = mbids[i : i + LOOKUP_BATCH]
        data = _get(
            "/metadata/recording/",
            {"recording_mbids": ",".join(batch), "inc": "artist tag"},
        )
        for mbid, meta in data.items():
            rec = meta.get("recording") or {}
            artist = (meta.get("artist") or {}).get("name")
            if not rec.get("name") or not artist:
                continue
            tags = meta.get("tag") or {}
            ranked = sorted(
                (tags.get("recording") or []) + (tags.get("artist") or []),
                key=lambda t: -(t.get("count") or 0),
            )
            tag_names = [t["tag"] for t in ranked if t.get("tag")]
            found[mbid] = Song(
                artist=artist,
                title=rec["name"],
                mbid=mbid,
                duration_ms=rec.get("length"),
                tags=tag_names,
                family=family_of(tag_names),
            )
    return found


# --- choosing ------------------------------------------------------------------


def pick_buckets(heard: list[Song], max_mixes: int = 3, min_share: float = 0.10) -> list[str]:
    """Genre families that get a mix: those holding at least `min_share` of
    the listening, biggest first, at most `max_mixes`."""
    totals: dict[str, int] = {}
    for s in heard:
        if s.family:
            totals[s.family] = totals.get(s.family, 0) + s.plays
    grand = sum(totals.values())
    if not grand:
        return []
    ranked = sorted(totals.items(), key=lambda kv: -kv[1])
    return [f for f, n in ranked if n / grand >= min_share][:max_mixes]


def _take(songs: list[Song], n: int, per_artist: int, used: set, rng: random.Random) -> list[Song]:
    """Up to n songs in random order, at most per_artist of each artist, none
    already in `used` (which is updated)."""
    pool = songs[:]
    rng.shuffle(pool)
    out: list[Song] = []
    count: dict[str, int] = {}
    for s in pool:
        k = key(s.artist, s.title)
        a = norm(s.artist)
        if k in used or count.get(a, 0) >= per_artist:
            continue
        used.add(k)
        count[a] = count.get(a, 0) + 1
        out.append(s)
        if len(out) >= n:
            break
    return out


def build_mixes(
    *,
    heard: list[Song],
    library: list[Song],
    recs: list[Song],
    recent: set[tuple[str, str]],
    size: int = 50,
    max_mixes: int = 3,
    new_cap: int = 15,
    day: date | None = None,
) -> list[Mix]:
    """Pick the songs. `heard` and `recs` need `family` set; `library` is
    every song in the user's own library. The same day gives the same mixes."""
    day = day or date.today()
    families = pick_buckets(heard, max_mixes)
    if not families:
        return []

    heard_keys = {key(s.artist, s.title) for s in heard}
    library_by_key = {key(s.artist, s.title): s for s in library}
    library_keys = set(library_by_key)
    artist_family: dict[str, str] = {}
    for s in sorted(heard, key=lambda s: -s.plays):
        if s.family:
            artist_family.setdefault(norm(s.artist), s.family)

    new_budget = new_cap // len(families)
    mixes: list[Mix] = []
    for n, family in enumerate(families, start=1):
        rng = random.Random(f"{day.isoformat()}:{family}")
        used: set = set()
        want_known = size // 2
        want_lib = size // 4
        want_new = min(size - want_known - want_lib, new_budget)

        # Favorites first, so skip what was on in the last week and keep the
        # most played. Only songs the library has: a mix is made of files
        # crate can point at, and a heard song with no copy would need a
        # download that isn't counted in the daily cap.
        known_pool = [
            library_by_key[key(s.artist, s.title)]
            for s in sorted(
                (
                    s
                    for s in heard
                    if s.family == family
                    and key(s.artist, s.title) in library_by_key
                    and key(s.artist, s.title) not in recent
                ),
                key=lambda s: -s.plays,
            )[: want_known * 4]
        ]
        known = _take(known_pool, want_known, 2, used, rng)

        lib_pool = [
            s
            for s in library
            if artist_family.get(norm(s.artist)) == family and key(s.artist, s.title) not in heard_keys
        ]
        lib = _take(lib_pool, want_lib, 2, used, rng)

        new_pool = sorted(
            (
                s
                for s in recs
                if s.family == family
                and key(s.artist, s.title) not in library_keys
                and key(s.artist, s.title) not in heard_keys
            ),
            key=lambda s: -s.score,
        )
        new = _take(new_pool, want_new, 2, used, rng)
        reserve = _take(new_pool, want_new * 5, 2, used, rng)

        # Short on any part: fill with more known songs, then more library
        # songs, so a mix reaches its size.
        short = size - len(known) - len(lib) - len(new)
        if short > 0:
            known += _take(known_pool, short, 2, used, rng)
        short = size - len(known) - len(lib) - len(new)
        if short > 0:
            lib += _take(lib_pool, short, 3, used, rng)

        picks = [Pick("known", s) for s in known[:1]]
        rest = [Pick("known", s) for s in known[1:]] + [Pick("library", s) for s in lib] + [Pick("new", s) for s in new]
        rng.shuffle(rest)
        mixes.append(Mix(slug=f"daily-mix-{n}", title=f"Daily Mix {n} - {family}", family=family, picks=picks + rest, reserve=reserve))
    return mixes


# --- finding the YouTube video for a new song ----------------------------------


def _acceptable(wanted_title: str, hit: dict, duration_ms: int | None) -> bool:
    title = (hit.get("title") or "").lower()
    wanted = wanted_title.lower()
    if any(w in title and w not in wanted for w in _BAD_VERSION):
        return False
    seconds = hit.get("duration_seconds")
    if duration_ms and seconds:
        if abs(seconds * 1000 - duration_ms) > settings.match_duration_tolerance_ms * 2:
            return False
    if seconds and seconds > 600:
        return False
    return True


def resolve_video(song: Song) -> str | None:
    """The YouTube Music video id for a song, or None if no hit looks like the
    right recording. Raises ytmusic.SearchFailed."""
    hits = ytmusic.search_songs(f"{song.title} {song.artist}", limit=5)
    for hit in hits:
        if hit.get("videoId") and _acceptable(song.title, hit, song.duration_ms):
            return hit["videoId"]
    return None


# --- the whole preview ---------------------------------------------------------


def library_songs() -> list[Song]:
    return [
        Song(
            artist=c.artist or "",
            title=c.title,
            duration_ms=c.duration_ms,
            item_id=c.item_id,
            server_path=c.server_path,
        )
        for c in media.list_external_audio()
        if c.artist and c.title
    ]


def plan(*, day: date | None = None, resolve: bool = True, size: int = 50) -> list[Mix]:
    """Today's mixes. With `resolve`, the new songs also get a YouTube video
    id; a song with no good match is swapped out for the next one."""
    user = settings.listenbrainz_user
    if not user:
        raise DailyFailed("Set LISTENBRAINZ_USER to use daily mixes")

    heard = heard_songs(user)
    tagged = lookup([s.mbid for s in heard if s.mbid])
    for s in heard:
        if s.mbid in tagged:
            s.tags, s.family = tagged[s.mbid].tags, tagged[s.mbid].family
    rec_rows = _optional("recommendations", lambda: recommendations(user), [])
    rec_rows += _optional("weekly playlists", lambda: weekly_playlists(user), [])
    scores: dict[str, float] = {}
    for mbid, score in rec_rows:
        scores[mbid] = max(score, scores.get(mbid, 0.0))
    recs = list(_optional("recommendation details", lambda: lookup(list(scores)), {}).values())
    for s in recs:
        s.score = scores.get(s.mbid or "", 0.0)
    # Recommendations alone leave the new-song slots short once the songs
    # already heard or owned are filtered out, so top up from YouTube's radio.
    recs += radio_candidates(heard, pick_buckets(heard, settings.daily_max_mixes))

    mixes = build_mixes(
        heard=heard,
        library=library_songs(),
        recs=recs,
        recent=_optional("this week's listens", lambda: recent_keys(user), set()),
        size=size,
        max_mixes=settings.daily_max_mixes,
        new_cap=settings.daily_new_per_day,
        day=day,
    )
    if resolve:
        for mix in mixes:
            spare = list(mix.reserve)
            kept: list[Pick] = []
            for pick in mix.picks:
                if pick.kind == "new":
                    while True:
                        try:
                            pick.video_id = pick.song.video_id or resolve_video(pick.song)
                        except ytmusic.SearchFailed as exc:
                            raise DailyFailed(f"YouTube Music search failed: {exc}") from exc
                        if pick.video_id or not spare:
                            break
                        pick = Pick("new", spare.pop(0))
                    if not pick.video_id:
                        continue
                kept.append(pick)
            mix.picks = kept
    return mixes


# --- writing the mixes ---------------------------------------------------------


def refresh(mixes: list[Mix]) -> dict[str, str]:
    """Write each mix as a crate playlist, download its new songs, then drop
    the playlists of mixes that no longer exist and prune. Returns
    {slug: result text}. One mix failing doesn't stop the others, and
    nothing is pruned unless every mix was written."""
    from . import core, db

    results: dict[str, str] = {}
    ok = True
    for mix in mixes:
        items = [
            core.GeneratedItem(
                title=p.song.title,
                artist=p.song.artist,
                duration_ms=p.song.duration_ms,
                video_id=p.video_id if p.kind == "new" else None,
                item_id=p.song.item_id if p.kind != "new" else None,
                server_path=p.song.server_path if p.kind != "new" else None,
            )
            for p in mix.picks
            if p.kind != "new" or p.video_id
        ]
        result = core.pull_generated(mix.slug, mix.title, items)
        if result.error:
            ok = False
            _errors.append(f"{mix.title}: {result.error}")
        results[mix.slug] = result.error or f"{result.added} downloaded, {result.skipped} already had"

    if ok:
        keep = {m.slug for m in mixes}
        with db.get_conn() as conn:
            stale = [
                p.slug
                for p in db.list_playlists(conn)
                if p.local and not p.owner and p.slug.startswith("daily-mix-") and p.slug not in keep
            ]
        for slug in stale:
            core.remove_playlist(slug, purge=False)
            results[slug] = "removed"
        if settings.prune_removed:
            core._gc_orphan_pool_tracks()
    return results


_errors: list[str] = []


def last_errors() -> str:
    """Why mixes in the latest run weren't written, or an empty string."""
    return "; ".join(_errors)


def run() -> dict[str, str]:
    """The daily job: plan, then write."""
    _errors.clear()
    mixes = plan(resolve=True)
    if not mixes:
        log.warning("daily mixes: not enough listening history, nothing written")
        return {}
    results = refresh(mixes)
    log.info("daily mixes done: %s", results)
    return results
