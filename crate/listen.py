"""The listen page's brain: one search over Jellyfin and YouTube Music, and
adding a song to a playlist.

Playlists here are crate's own (an .m3u that Jellyfin shows as a playlist),
so adding a song reuses the same membership rows, pool and library matching
a YouTube sync uses. A song added by hand is marked `manual` so a later
sync of a YouTube-backed playlist keeps it.
"""

from __future__ import annotations

import logging
import random
import re
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from pathlib import Path
from typing import Callable

from . import (
    core,
    db,
    downloader,
    events,
    fingerprint,
    integrations,
    m3u,
    matching,
    media,
    tagging,
    views,
    ytmusic,
)
from .config import settings

log = logging.getLogger(__name__)

VIDEO_ID_RE = re.compile(r"^[A-Za-z0-9_-]{11}$")
ART = "/listen/api/art/"
STREAM = "/listen/api/stream/"


class AddError(Exception):
    """An add that can't continue. The message is shown to the user."""


# --- normalising what the two sources return -------------------------------------


def pool_video_id(path: str | None) -> str | None:
    """The video id of a crate pool file, from its name, if the pool has it."""
    if not path:
        return None
    match = core._POOL_ID_RE.search(Path(path).stem)
    if not match:
        return None
    with db.get_conn() as conn:
        return match.group(1) if db.get_pool_track(conn, match.group(1)) else None


def library_song(t: media.Track) -> dict:
    return {
        "kind": "song",
        "id": f"lib:{t.item_id}",
        "source": "library",
        "item_id": t.item_id,
        "video_id": pool_video_id(t.path),
        "title": t.title,
        "artist": t.artist,
        "album": t.album,
        "duration_ms": t.duration_ms,
        "art": f"{ART}{t.art_id}",
        "src": f"{STREAM}{t.item_id}",
        "owned": True,
    }


def library_album(a: media.Album) -> dict:
    return {
        "kind": "album",
        "id": f"lib:{a.item_id}",
        "source": "library",
        "title": a.title,
        "artist": a.artist,
        "year": a.year,
        "art": f"{ART}{a.art_id}",
        "owned": True,
    }


def library_artist(a: media.Artist) -> dict:
    return {
        "kind": "artist",
        "id": f"lib:{a.item_id}",
        "source": "library",
        "name": a.name,
        "art": f"{ART}{a.art_id}",
        "owned": True,
    }


# --- search ----------------------------------------------------------------------


def _same_song(a: dict, b: dict) -> bool:
    if a.get("video_id") and a.get("video_id") == b.get("video_id"):
        return True
    return matching.compare(
        title_a=a["title"],
        artist_a=a["artist"],
        duration_a=a["duration_ms"],
        title_b=b["title"],
        artist_b=b["artist"],
        duration_b=b["duration_ms"],
        tolerance_ms=settings.match_duration_tolerance_ms,
    ).matched


def _indexed_owner(song: dict) -> dict | None:
    """The fingerprint index already knows every song in the library, so a
    YouTube result can be checked against it without asking Jellyfin."""
    if not song["duration_ms"]:
        return None
    with db.get_conn() as conn:
        rows = db.library_fingerprints_near(
            conn, song["duration_ms"], settings.match_duration_tolerance_ms
        )
    for row in rows:
        candidate = {
            "title": row["title"],
            "artist": row["artist"],
            "duration_ms": row["duration_ms"],
        }
        if _same_song(song, candidate):
            return {
                "kind": "song",
                "id": f"lib:{row['item_id']}",
                "source": "library",
                "item_id": row["item_id"],
                "video_id": None,
                "title": row["title"] or song["title"],
                "artist": row["artist"] or song["artist"],
                "album": song.get("album"),
                "duration_ms": row["duration_ms"],
                # The YouTube art is what we have; the song's own is one tap away.
                "art": song.get("art"),
                "src": f"{STREAM}{row['item_id']}",
                "owned": True,
            }
    return None


def merge_songs(library: list[dict], youtube: list[dict]) -> list[dict]:
    """Library songs first. A YouTube song you already own shows once, as the
    library copy; the rest follow."""
    merged = list(library)
    for song in youtube:
        owner = next((l for l in library if _same_song(l, song)), None) or _indexed_owner(song)
        if owner is None:
            merged.append({**song, "owned": False})
        elif not any(m.get("item_id") == owner["item_id"] for m in merged):
            merged.insert(len(library), owner)
    return merged


def merge_albums(library: list[dict], youtube: list[dict]) -> list[dict]:
    def owned(album: dict) -> bool:
        return any(
            matching.normalize_title(l["title"]) == matching.normalize_title(album["title"])
            and matching.artists_overlap(l["artist"], album["artist"])
            for l in library
        )

    return library + [{**a, "owned": False} for a in youtube if not owned(a)]


def merge_artists(library: list[dict], youtube: list[dict]) -> list[dict]:
    have = {matching.normalize(a["name"]) for a in library}
    return library + [{**a, "owned": False} for a in youtube if matching.normalize(a["name"]) not in have]


def _nothing(_term: str) -> dict:
    return {"songs": [], "albums": [], "artists": []}


def search(term: str) -> dict:
    """{songs, albums, artists, unavailable}. If one source is down the other
    still answers, and `unavailable` says which one is missing."""
    unavailable: list[str] = []

    def ask_library():
        raw = media.search_listen(term)
        return {
            "songs": [library_song(i) for i in raw["songs"]],
            "albums": [library_album(i) for i in raw["albums"]],
            "artists": [library_artist(i) for i in raw["artists"]],
        }

    with ThreadPoolExecutor(max_workers=2) as pool:
        lib_f = pool.submit(ask_library)
        yt_f = pool.submit(ytmusic.search if integrations.youtube() else _nothing, term)
        try:
            lib = lib_f.result()
        except media.LookupFailed as exc:
            log.warning("listen: library search failed: %s", exc)
            lib, _ = {"songs": [], "albums": [], "artists": []}, unavailable.append("library")
        try:
            yt = yt_f.result()
        except ytmusic.SearchFailed as exc:
            log.warning("listen: YouTube Music search failed: %s", exc)
            yt, _ = {"songs": [], "albums": [], "artists": []}, unavailable.append("youtube")

    return {
        "songs": merge_songs(lib["songs"], yt["songs"]),
        "albums": merge_albums(lib["albums"], yt["albums"]),
        "artists": merge_artists(lib["artists"], yt["artists"]),
        "unavailable": unavailable,
    }


def youtube_songs(term: str) -> list[dict]:
    """Songs on YouTube Music, without the ones the library already has."""
    try:
        found = ytmusic.search(term)["songs"]
    except ytmusic.SearchFailed as exc:
        raise AddError("YouTube Music didn't answer. Try again in a moment.") from exc
    return [
        {k: song.get(k) for k in ("video_id", "title", "artist", "album", "duration_ms", "art")}
        for song in found
        if song.get("video_id") and _indexed_owner(song) is None
    ]


def album(ref: str) -> dict:
    """An album page. `ref` is "lib:<id>" or "yt:<browseId>"."""
    source, _, ident = ref.partition(":")
    if source == "yt":
        data = ytmusic.album(ident)
        library = []
        for song in data["songs"]:
            owner = _indexed_owner(song)
            library.append({**owner, "art": song["art"]} if owner else {**song, "owned": False})
        return {**data, "songs": library}
    # "jf" is the old prefix, kept so links saved before the rename still work.
    if source in ("lib", "jf"):
        album_, songs = media.album_detail(ident)
        return {**library_album(album_), "songs": [library_song(t) for t in songs]}
    raise ValueError(f"unknown album reference {ref!r}")


# --- playlists ---------------------------------------------------------------------


def playlist_summary(p: db.Playlist) -> dict:
    with db.get_conn() as conn:
        count = len(db.playlist_items_for(conn, p.slug))
        job = db.latest_active_job(conn, p.slug)
    return {
        "slug": p.slug,
        "title": p.title,
        "track_count": count,
        "local": p.local,
        "synced": p.synced,
        "last_checked": views.humanize(p.last_checked),
        "active_job": job,
        "cover": f"/playlists/{p.slug}/cover" if views.cover_path(p.slug) else None,
    }


def list_playlists(owner: str | None = None) -> list[dict]:
    with db.get_conn() as conn:
        playlists = db.list_playlists(conn, owner)
    return [playlist_summary(p) for p in playlists]


def create_playlist(title: str, owner: str = "") -> dict:
    title = title.strip()
    if not title:
        raise AddError("Give the playlist a name.")
    base = downloader.slugify(title) or "playlist"
    with db.get_conn() as conn:
        slug = db.unique_slug(conn, base, owner)
        playlist = db.create_local_playlist(conn, slug=slug, title=title, owner=owner)
    m3u.regenerate(slug)
    return playlist_summary(playlist)


def playlist_tracks(slug: str) -> list[dict]:
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
        if playlist is None:
            raise KeyError(slug)
        rows = db.playlist_items_for(conn, slug)
    tracks = []
    for row in rows:
        if row["source"] == "pool":
            vid = row["video_id"]
            tracks.append(
                {
                    "kind": "song",
                    "id": f"pool:{vid}",
                    "source": "crate",
                    "video_id": vid,
                    "title": row["title"] or "",
                    "artist": row["artist"],
                    "src": f"/listen/api/file/{vid}",
                    "art": f"/listen/api/cover/{vid}",
                    "owned": True,
                    "removable": removable(playlist, row),
                }
            )
        else:
            item_id = row["server_item_id"]
            tracks.append(
                {
                    "kind": "song",
                    "id": f"lib:{item_id}",
                    "source": "library",
                    "item_id": item_id,
                    "title": row["title"] or "",
                    "artist": row["artist"],
                    "src": f"{STREAM}{item_id}",
                    "art": f"{ART}{item_id}",
                    "owned": True,
                    "removable": removable(playlist, row),
                }
            )
    return tracks


# --- recommendations ------------------------------------------------------------------

REC_SEEDS = 6
REC_LIMIT = 30
REC_TTL = 600  # seconds a batch stays cached
_rec_cache: dict[str, dict] = {}


def _seed_ids(slug: str) -> tuple[list[str], set[str], list[dict]]:
    """(video ids worth seeding a radio from, every video id already in the
    playlist, the playlist's songs as title/artist). Library songs have no
    video id, so they are only used for exclusion."""
    with db.get_conn() as conn:
        rows = db.playlist_items_for(conn, slug)
    ids = [r["video_id"] for r in rows if r["source"] == "pool" and r["video_id"]]
    have = set(ids)
    named = [{"title": r["title"], "artist": r["artist"]} for r in rows]
    return ids, have, named


def _in_playlist(song: dict, named: list[dict]) -> bool:
    return any(
        matching.normalize_title(song["title"]) == matching.normalize_title(n["title"])
        and matching.artists_overlap(song["artist"], n["artist"])
        for n in named
    )


def recommend(slug: str, refresh: bool = False) -> dict:
    """Songs that fit a playlist, from YouTube Music's radio for a sample of
    its songs. A song several radios agree on ranks higher. Songs already in
    the playlist are dropped; ones you own stay, marked "In library".
    Batches are cached for ten minutes; `refresh` gives a new batch of songs
    not shown before."""
    with db.get_conn() as conn:
        if db.get_playlist_by_slug(conn, slug) is None:
            raise KeyError(slug)
    entry = _rec_cache.get(slug)
    if entry and not refresh and time.time() - entry["at"] < REC_TTL:
        return {"songs": entry["songs"], "cached": True}

    seeds, have, named = _seed_ids(slug)
    if not named:
        raise AddError("Add a few songs first, then crate can suggest more like them.")
    if not seeds:
        # A playlist of library songs: find each one's YouTube id by name.
        try:
            for n in random.sample(named, min(REC_SEEDS, len(named))):
                vid = ytmusic.find_video(n["title"], n["artist"])
                if vid:
                    seeds.append(vid)
        except ytmusic.SearchFailed as exc:
            raise AddError("YouTube Music didn't answer. Try again in a moment.") from exc
    seeds = random.sample(seeds, min(REC_SEEDS, len(seeds)))
    if not seeds:
        raise AddError("Couldn't find these songs on YouTube Music.")

    def radio(seed: str):
        try:
            return ytmusic.related(seed)
        except ytmusic.SearchFailed as exc:
            log.warning("listen: radio for %s failed: %s", seed, exc)
            return None

    with ThreadPoolExecutor(max_workers=4) as pool:
        results = list(pool.map(radio, seeds))
    if all(r is None for r in results):
        raise AddError("YouTube Music didn't answer. Try again in a moment.")

    score: dict[str, float] = {}
    songs: dict[str, dict] = {}
    for result in results:
        for rank, song in enumerate(result or []):
            vid = song["video_id"]
            if vid in have or vid in seeds or _in_playlist(song, named):
                continue
            # Agreement between radios counts most; a high place breaks ties.
            score[vid] = score.get(vid, 0) + 1 + (len(result) - rank) / (len(result) * 10)
            songs.setdefault(vid, song)

    shown = entry["shown"] if entry and refresh else set()
    ranked = sorted(songs, key=lambda v: -score[v])
    fresh = [v for v in ranked if v not in shown]
    # Out of unseen songs: start over rather than show an empty list.
    pick = (fresh or ranked)[:REC_LIMIT]
    out = []
    for vid in pick:
        song = songs[vid]
        owner = _indexed_owner(song)
        out.append(owner if owner else {**song, "owned": False})
    _rec_cache[slug] = {"at": time.time(), "songs": out, "shown": (shown if fresh else set()) | set(pick)}
    return {"songs": out, "cached": False}


# --- playing a YouTube song ---------------------------------------------------------


def _ready_src(video_id: str) -> str | None:
    """Where a song can be played from right now, if crate already has it."""
    with db.get_conn() as conn:
        row = db.get_pool_track(conn, video_id)
    if row is not None and Path(row["path"]).exists():
        return f"/listen/api/file/{video_id}"
    if downloader.cached_audio(video_id):
        return f"/listen/api/cached/{video_id}"
    return None


FETCH_TIMEOUT = 150  # seconds before the page is told a fetch is stuck
_fetches: dict[str, dict] = {}
_fetch_lock = threading.Lock()
_fetch_pool = ThreadPoolExecutor(max_workers=3, thread_name_prefix="fetch")


def _fetch_view(state: dict) -> dict:
    if state["status"] == "fetching" and time.time() - state["started"] > FETCH_TIMEOUT:
        return {"status": "error", "error": "YouTube is taking too long. Try again in a moment."}
    return {k: v for k, v in state.items() if k != "started"}


def _do_fetch(video_id: str, state: dict) -> None:
    began = time.time()
    try:
        downloader.fetch_audio(video_id)
        state.update(status="ready", src=f"/listen/api/cached/{video_id}")
        log.info("play fetch for %s done in %.1fs", video_id, time.time() - began)
    except Exception as exc:  # noqa: BLE001 -- yt-dlp's errors are long; the log keeps them
        log.warning("play fetch for %s failed after %.1fs: %s", video_id, time.time() - began, exc)
        state.update(status="error", error="Couldn't fetch that song from YouTube.")


def start_fetch(video_id: str) -> dict:
    """Make a YouTube song playable for the page's <audio> element, in the
    background, and say where things stand: {"status": "ready", "src"},
    "fetching" or "error". Starting again while one is running joins it, so
    the page can poll without a long-held request that a proxy might cut."""
    if not VIDEO_ID_RE.match(video_id):
        raise AddError("That isn't a YouTube song id.")
    with _fetch_lock:
        src = _ready_src(video_id)
        if src:
            state = _fetches[video_id] = {"status": "ready", "src": src}
            return _fetch_view(state)
        state = _fetches.get(video_id)
        running = state and state["status"] == "fetching" and time.time() - state["started"] < FETCH_TIMEOUT
        if not running:
            state = _fetches[video_id] = {"status": "fetching", "started": time.time()}
            _fetch_pool.submit(_do_fetch, video_id, state)
        return _fetch_view(state)


def fetch_status(video_id: str) -> dict:
    if not VIDEO_ID_RE.match(video_id):
        raise AddError("That isn't a YouTube song id.")
    with _fetch_lock:
        src = _ready_src(video_id)
        if src:
            return {"status": "ready", "src": src}
        state = _fetches.get(video_id)
        return _fetch_view(state) if state else {"status": "idle"}


# --- adding ------------------------------------------------------------------------


def _finish_playlist(slug: str) -> None:
    with db.get_conn() as conn:
        paths = [Path(r["path"]) for r in db.playlist_items_for(conn, slug) if r["source"] == "pool"]
    tagging.write_playlist_cover(slug, paths)
    m3u.regenerate(slug)
    media.trigger_scan()


def _append(slug: str, item: dict) -> bool:
    with core._lock_for(slug):
        with db.get_conn() as conn:
            if db.get_playlist_by_slug(conn, slug) is None:
                raise AddError("That playlist is gone.")
        # The m3u is rewritten below; keep what was added on the server first.
        core.adopt_server_additions(slug)
        with db.get_conn() as conn:
            added = db.append_playlist_item(conn, slug, item)
        if added:
            _finish_playlist(slug)
    return added


def removable(playlist: db.Playlist, row: dict) -> bool:
    """A song from the YouTube source would only come back on the next sync."""
    return playlist.local or bool(row["manual"])


def remove_song(slug: str, *, video_id: str | None = None, item_id: str | None = None) -> None:
    """Take one song off a playlist. The file is left alone; if no playlist
    uses it any more, it is up to the prune setting, as when it is removed in
    the music server's own app."""
    with core._lock_for(slug):
        # The playlist is rewritten below; keep what was added on the server first.
        core.adopt_server_additions(slug)
        with db.get_conn() as conn:
            playlist = db.get_playlist_by_slug(conn, slug)
            rows = db.playlist_items_for(conn, slug) if playlist else []
            matches = [
                r for r in rows
                if (video_id and r["video_id"] == video_id) or (item_id and r["server_item_id"] == item_id)
            ]
            if not matches:
                raise AddError("That song isn't on the playlist any more.")
            if not all(removable(playlist, r) for r in matches):
                raise AddError("That song comes from the YouTube playlist, so a sync would put it back.")
            for row in matches:
                db.delete_playlist_item(conn, row["id"])
        _finish_playlist(slug)


def add_library_item(slug: str, item_id: str) -> dict:
    """Add a song the music server already has. Immediate: nothing to download."""
    try:
        item = media.get_track(item_id)
    except media.LookupFailed as exc:
        raise AddError("Couldn't reach the music server to add that.") from exc
    if item is None:
        raise AddError("The music server doesn't have that song any more.")

    video_id = pool_video_id(item.path)
    if video_id:
        entry = {"source": "pool", "video_id": video_id}
    else:
        with db.get_conn() as conn:
            external_id = db.upsert_external_track(
                conn,
                server_item_id=item.item_id,
                server_path=item.path,
                title=item.title,
                artist=item.artist,
                duration_ms=item.duration_ms,
            )
        entry = {"source": "external", "external_id": external_id}
    return {"status": "added" if _append(slug, entry) else "already"}


Report = Callable[[str, str], None]


def _discard_fresh_download(video_id: str) -> None:
    """Remove a file this very add just downloaded and nothing references,
    because the user's own copy of the song turned up. Never touches a
    track any playlist uses."""
    with downloader.pool_lock():
        with db.get_conn() as conn:
            row = db.get_pool_track(conn, video_id)
            if row is None or db.playlists_referencing_video(conn, video_id):
                return
            db.delete_pool_track(conn, video_id)
        Path(row["path"]).unlink(missing_ok=True)
        downloader.remove_from_archive(video_id)


def _fingerprint_owner(video_id: str, path: Path, duration_ms: int | None):
    if not settings.fingerprint_enabled or not fingerprint.available():
        return None
    try:
        fp = fingerprint.pool_fingerprint(video_id, path)
        return fingerprint.best_library_match(fp, duration_ms)
    except Exception as exc:  # noqa: BLE001 -- a failed check just means "download it"
        log.warning("fingerprint check failed for %s: %s", video_id, exc)
        return None


def obtain(video_id: str, report: Report) -> dict:
    """Make sure a YouTube song is here, and return it as a playlist item with
    `how` it was found. Order of preference: already in the pool, the user's
    own copy found by name, a fresh download that the audio fingerprint then
    checks against the library."""
    core._require_migrated()
    if not VIDEO_ID_RE.match(video_id):
        raise AddError("That isn't a YouTube song id.")
    url = f"https://www.youtube.com/watch?v={video_id}"

    with db.get_conn() as conn:
        pooled = db.get_pool_track(conn, video_id) is not None
    if pooled:
        return {"source": "pool", "video_id": video_id, "how": "from your crate"}

    report("matching", "Looking in your library…")
    entries = downloader.list_playlist_entries(url)
    if not entries:
        raise AddError("YouTube didn't return that song.")
    entry = entries[0]

    external = core._resolve_from_library([entry])
    if video_id in external:
        with downloader.pool_lock():
            downloader.add_to_archive(video_id)
        return {"source": "external", "external_id": external[video_id], "how": "from your library"}

    report("downloading", "Downloading…")
    with downloader.pool_lock():
        batch = downloader.download_new_tracks(url)
        core.finish_downloads(batch)
    if not batch.tracks:
        raise AddError("Couldn't download that song.")
    track = batch.tracks[0]

    report("matching", "Checking it against your library…")
    owner = _fingerprint_owner(track.video_id, track.path, track.duration_ms)
    if owner is not None:
        cand = owner.candidate
        with db.get_conn() as conn:
            external_id = db.upsert_external_track(
                conn,
                server_item_id=cand.item_id,
                server_path=cand.server_path,
                title=cand.title,
                artist=cand.artist,
                duration_ms=cand.duration_ms,
            )
        _discard_fresh_download(track.video_id)
        with downloader.pool_lock():
            downloader.add_to_archive(video_id)
        return {"source": "external", "external_id": external_id, "how": "from your library"}
    return {"source": "pool", "video_id": track.video_id, "how": "downloaded"}


def add_video(slug: str, video_id: str, report: Report) -> str:
    """Add a YouTube song to a playlist. Returns a sentence saying what happened."""
    item = obtain(video_id, report)
    return _added(slug, item, item.pop("how"))


def _added(slug: str, item: dict, how: str) -> str:
    new = _append(slug, item)
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
    title = playlist.title if playlist else slug
    return f"Added to {title} ({how})" if new else f"Already in {title}"


def run_add_job(job_id: str, slug: str, video_id: str) -> None:
    """Background worker for add_video. Every phase is stored on the job and
    broadcast, so the page shows a chip and a reload can pick it back up."""

    with db.get_conn() as conn:
        job = db.get_job(conn, job_id)
        title = (job and job["title"]) or db.song_title(conn, video_id)

    def report(status: str, message: str, db_status: str = "running") -> None:
        with db.get_conn() as conn:
            db.update_job(conn, job_id, status=db_status, message=message if db_status != "running" else status)
        events.broadcast(
            {
                "type": "add",
                "job_id": job_id,
                "slug": slug,
                "video_id": video_id,
                "title": title,
                "status": {"success": "added"}.get(db_status, status),
                "message": message,
            }
        )

    report("matching", "Starting…")
    try:
        message = add_video(slug, video_id, report)
    except AddError as exc:
        report("error", str(exc), "error")
        return
    except Exception:  # noqa: BLE001 -- surfaced on the chip
        log.exception("add %s to %s failed", video_id, slug)
        # yt-dlp's own errors are long and unreadable; the log has the full text.
        report("error", "Couldn't fetch that song from YouTube.", "error")
        return
    report("added", message, "success")
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, slug)
    if playlist is not None:
        events.broadcast({"type": "playlist", **views.playlist_view(playlist)})


def job_view(job: dict, title: str | None = None) -> dict:
    """A stored add job as the page's chip shows it."""
    status = {"pending": "queued", "success": "added"}.get(job["status"], job["status"])
    if job["status"] == "running":
        status = job["message"] or "matching"
    return {
        "job_id": job["id"],
        "slug": job["slug"],
        "video_id": job["url"][len(db.ADD_JOB_PREFIX):],
        "title": job["title"] or title,
        "at": datetime.fromisoformat(job["created_at"]).timestamp(),
        "status": status,
        "message": job["message"] if job["status"] in ("success", "error") else "",
    }
