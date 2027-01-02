#!/usr/bin/env python3
"""The crate server for tests: the real one, with generated songs where it would ask YouTube.

Usage: crate_server.py WORKDIR [PORT]. Run it with a Python that has crate installed.
Uses the Navidrome from start.py, and puts kept songs in WORKDIR/music/kept,
which that Navidrome reads. GET /test/code makes a pairing code. It also stands in for
ListenBrainz at /test/listenbrainz (the token is "tester-token"); GET /test/listens shows
what arrived there.
"""
import os
import pathlib
import subprocess
import sys

work = pathlib.Path(sys.argv[1]).resolve()
port = int(sys.argv[2]) if len(sys.argv) > 2 else 8124
kept = work / "music" / "kept"
kept.mkdir(parents=True, exist_ok=True)
os.environ.update(
    MUSIC_ROOT=str(kept), MEDIA_SERVER="navidrome", NAVIDROME_URL="http://localhost:4533",
    NAVIDROME_USERNAME="tester", NAVIDROME_PASSWORD="tester-password",
    MALOJA_URL="http://localhost:9", LIDARR_URL="http://localhost:9", LIDARR_API_KEY="none",
    MUSICBRAINZ_LOOKUP="false", FINGERPRINT_ENABLED="false", DEDUPE_ENABLED="false",
)

import uvicorn  # noqa: E402
from fastapi import Request  # noqa: E402
from fastapi.responses import JSONResponse, PlainTextResponse  # noqa: E402

from crate import db, devices, downloader, guests, integrations, upgrade_requests, ytmusic  # noqa: E402
from crate.accounts import EVERYONE  # noqa: E402
from crate.api import app  # noqa: E402

SONGS = {f"video{n:06}": word for n, word in enumerate(("one", "two", "three"), 1)}
names: dict[str, str] = {}


def search(term):
    for video, word in SONGS.items():
        names[video] = f"{term} {word}"
    return {"albums": [], "artists": [], "songs": [
        {"video_id": v, "title": names[v], "artist": "The Uploaders", "album": None, "duration_ms": 12000, "art": None}
        for v in [*SONGS, next(iter(SONGS))]]}  # the first one comes twice


def encode(path, *args):
    tone = 330 + 110 * list(SONGS).index(path.stem.strip("]").split("[")[-1])
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", f"sine=frequency={tone}:duration=12", *args, str(path)], check=True)
    return path


def fetch_audio(video):
    # Encoded elsewhere first: a file in the cache counts as ready.
    work = downloader.cache_dir() / "fetching"
    work.mkdir(parents=True, exist_ok=True)
    return downloader.cached_audio(video) or encode(work / f"{video}.m4a").replace(downloader.cache_dir() / f"{video}.m4a")


def entries(url):
    video = url.split("v=")[-1]
    return [downloader.PlaylistEntry(video_id=video, title=names[video], index=1, artist="The Uploaders", duration_ms=12000)]


def download(url, on_progress=None):
    [entry] = entries(url)
    path = encode(db.settings.pool_dir / f"{entry.title} [{entry.video_id}].mp3")
    track = downloader.DownloadedTrack(
        video_id=entry.video_id, path=path, title=entry.title, artist=entry.artist, track_number=None, duration_ms=12000)
    return downloader.BatchResult(tracks=[track], skipped=0, failed=0)


ytmusic.search = search
downloader.fetch_audio = fetch_audio
downloader.list_playlist_entries = entries
downloader.download_new_tracks = download


@app.get("/test/code")
def code():
    return PlainTextResponse(devices.new_code(EVERYONE))


@app.get("/test/guests")
def pages():
    return [token for token, session in guests._sessions.items() if not session.own]


listens: list[dict] = []
busy = False


@app.get("/test/listenbrainz/1/validate-token")
def validate(request: Request):
    return {"valid": request.headers.get("authorization") == "Token tester-token", "user_name": "tester"}


@app.post("/test/listenbrainz/1/submit-listens")
async def submit(request: Request):
    if busy:
        return JSONResponse({}, 503)
    listens.extend((await request.json())["payload"])
    return {"status": "ok"}


@app.get("/test/listens")
def heard():
    return listens


@app.get("/test/busy")
def set_busy(on: bool):
    global busy
    busy = on


def ask_for_flac(video, *, confirmed=False):
    with db.get_conn() as conn:
        db.update_want(conn, video, status="done" if confirmed else "confirm", note=None if confirmed else "Is it Low Tide by Harbour Lights?")


upgrade_requests.run = ask_for_flac


@app.get("/test/upgrade")
def upgrade(video: str, gone: bool = False):
    """Makes a kept song one that is played a lot, or not."""
    with db.get_conn() as conn:
        conn.execute("DELETE FROM play_counts")
        conn.execute("DELETE FROM wants")
        if not gone:
            conn.execute("INSERT INTO play_counts (video_id, plays_all, plays_90d) VALUES (?, 34, 9)", (video,))
            db.insert_want(conn, video, 34)


db.init_db()
integrations.switch(integrations.YOUTUBE, True)
uvicorn.run(app, host="0.0.0.0", port=port, log_level="warning")
