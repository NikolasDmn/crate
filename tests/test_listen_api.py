"""HTTP routes of the listen page."""

from __future__ import annotations

import pytest

from crate import db, downloader, listen, media, ytmusic


@pytest.fixture
def client(music_root, monkeypatch):
    from fastapi.testclient import TestClient

    from crate.api import app

    monkeypatch.setattr(media, "trigger_scan", lambda: None)
    with TestClient(app) as c:
        yield c


def test_page_and_shell_files_are_served(client):
    page = client.get("/")
    assert page.status_code == 200
    old = client.get("/listen", follow_redirects=False)
    assert old.status_code == 308 and old.headers["location"] == "/"
    assert "/static/listen/app.js?v=" in page.text
    assert "/listen/manifest.webmanifest" in page.text
    assert client.get("/listen-sw.js").headers["content-type"].startswith("text/javascript")
    assert client.get("/listen/manifest.webmanifest").json()["start_url"] == "/"
    assert client.get("/static/listen/app.js").status_code == 200
    assert client.get("/static/listen/style.css").status_code == 200


def test_search_needs_two_characters_and_merges_sources(client, monkeypatch):
    assert client.get("/listen/api/search?q=a").json()["songs"] == []
    monkeypatch.setattr(media, "search_listen", lambda t: {"songs": [], "albums": [], "artists": []})
    monkeypatch.setattr(
        ytmusic, "search",
        lambda t: {"songs": [{"kind": "song", "id": "yt:vid00000001", "source": "youtube", "video_id": "vid00000001",
                              "title": "T", "artist": "A", "album": None, "duration_ms": 1000, "art": None}],
                   "albums": [], "artists": []},
    )
    body = client.get("/listen/api/search", params={"q": "tee"}).json()
    assert body["songs"][0]["owned"] is False and body["unavailable"] == []


def test_playlists_create_list_and_open(client):
    made = client.post("/listen/api/playlists", json={"title": "Gym"})
    assert made.status_code == 200 and made.json()["slug"] == "gym"
    assert client.post("/listen/api/playlists", json={"title": " "}).status_code == 400
    assert [p["slug"] for p in client.get("/listen/api/playlists").json()] == ["gym"]
    assert client.get("/listen/api/playlists/gym/tracks").json() == []
    assert client.get("/listen/api/playlists/nope/tracks").status_code == 404


def test_add_validates_its_input(client):
    client.post("/listen/api/playlists", json={"title": "Gym"})
    add = lambda body, slug="gym": client.post(f"/listen/api/playlists/{slug}/add", json=body)
    assert add({}).status_code == 400
    assert add({"item_id": "a" * 32, "video_id": "vid00000001"}).status_code == 400
    assert add({"video_id": "../../etc"}).status_code == 400
    assert add({"item_id": "not an id"}).status_code == 400
    assert add({"video_id": "vid00000001"}, "nope").status_code == 404


def test_adding_a_video_queues_one_job_and_a_second_tap_joins_it(client, monkeypatch):
    ran = []
    monkeypatch.setattr(listen, "run_add_job", lambda *a: ran.append(a))
    client.post("/listen/api/playlists", json={"title": "Gym"})
    first = client.post("/listen/api/playlists/gym/add", json={"video_id": "vid00000001"})
    assert first.status_code == 202 and first.json()["status"] == "queued"
    assert len(ran) == 1
    # The stub never finished the job, so it is still active.
    with db.get_conn() as conn:
        db.update_job(conn, first.json()["job_id"], status="running", message="downloading")
    again = client.post("/listen/api/playlists/gym/add", json={"video_id": "vid00000001"})
    assert again.json()["job_id"] == first.json()["job_id"] and len(ran) == 1
    adds = client.get("/listen/api/adds").json()
    assert adds[0]["video_id"] == "vid00000001" and adds[0]["status"] == "downloading"


def test_adds_show_a_title_and_when_and_old_finished_ones_drop_off(client, pool_track):
    pool_track(video_id="vid00000001", title="Known Song", artist="Band")
    client.post("/listen/api/playlists", json={"title": "Gym"})
    with db.get_conn() as conn:
        # A job from before titles were stored.
        old = db.create_job(conn, url="add:vid00000001", slug="gym")
        db.update_job(conn, old, status="success", message="Added to Gym")
        named = db.create_job(conn, url="add:vid00000002", slug="gym", title="Sent Title")
    adds = {a["video_id"]: a for a in client.get("/listen/api/adds").json()}
    assert adds["vid00000001"]["title"] == "Known Song" and adds["vid00000001"]["at"] > 0
    assert adds["vid00000002"]["title"] == "Sent Title"

    with db.get_conn() as conn:
        conn.execute("UPDATE jobs SET updated_at = '2020-01-01T00:00:00+00:00' WHERE id IN (?, ?)", (old, named))
    # The finished one is gone; one still in progress stays however old.
    assert [a["video_id"] for a in client.get("/listen/api/adds").json()] == ["vid00000002"]


def test_the_add_keeps_the_title_the_page_sent(client, monkeypatch):
    monkeypatch.setattr(listen, "run_add_job", lambda *a: None)
    client.post("/listen/api/playlists", json={"title": "Gym"})
    client.post("/listen/api/playlists/gym/add", json={"video_id": "vid00000001", "title": "My Song"})
    assert client.get("/listen/api/adds").json()[0]["title"] == "My Song"


def test_adding_a_library_song_is_immediate(client, monkeypatch):
    client.post("/listen/api/playlists", json={"title": "Gym"})
    monkeypatch.setattr(media, "get_track", lambda i: media.Track(item_id=i, path="/m/s.flac", title="S", artist=None, album=None, duration_ms=None, art_id=i))
    res = client.post("/listen/api/playlists/gym/add", json={"item_id": "a" * 32})
    assert res.status_code == 200 and res.json() == {"status": "added"}
    track = client.get("/listen/api/playlists/gym/tracks").json()[0]
    assert track["src"] == f"/listen/api/stream/{'a' * 32}"


def test_pool_files_stream_with_ranges_and_missing_ones_404(client, pool_track):
    pool_track(video_id="vid00000001")
    full = client.get("/listen/api/file/vid00000001")
    assert full.status_code == 200 and full.headers["content-type"] == "audio/mpeg"
    part = client.get("/listen/api/file/vid00000001", headers={"Range": "bytes=0-99"})
    assert part.status_code == 206 and len(part.content) == 100
    assert client.get("/listen/api/file/vid00000002").status_code == 404
    assert client.get("/listen/api/file/..%2f..%2fetc").status_code in (400, 404)
    assert client.get("/listen/api/cover/vid00000001").status_code == 404  # test mp3 has no art


class FakeUpstream:
    def __init__(self, status=206, headers=None, body=b"abc"):
        self.status_code, self.headers, self._body = status, headers or {"content-type": "audio/flac", "content-range": "bytes 0-2/10"}, body
        self.closed = False

    async def aiter_raw(self):
        yield self._body

    async def aclose(self):
        self.closed = True


class FakeClient:
    async def aclose(self):
        pass


def test_streaming_proxies_the_server_with_the_range_and_hides_the_key(client, monkeypatch):
    seen = {}

    async def open_stream(item_id, range_header):
        seen.update(item_id=item_id, range=range_header)
        return FakeUpstream(), FakeClient()

    monkeypatch.setattr(media, "open_stream", open_stream)
    res = client.get(f"/listen/api/stream/{'a' * 32}", headers={"Range": "bytes=0-2"})
    assert res.status_code == 206 and res.content == b"abc"
    assert res.headers["content-range"] == "bytes 0-2/10"
    assert seen["item_id"] == "a" * 32 and seen["range"] == "bytes=0-2"
    assert client.get("/listen/api/stream/short").status_code == 400


def test_art_missing_upstream_is_a_404_and_server_down_is_a_502(client, monkeypatch):
    async def missing(item_id, range_header):
        return FakeUpstream(status=404, headers={}), FakeClient()

    monkeypatch.setattr(media, "open_art", missing)
    assert client.get(f"/listen/api/art/{'a' * 32}").status_code == 404

    async def down(item_id, range_header):
        raise media.LookupFailed("down")

    monkeypatch.setattr(media, "open_art", down)
    assert client.get(f"/listen/api/art/{'a' * 32}").status_code == 502


def test_local_playlists_refuse_youtube_sync_actions(client):
    client.post("/listen/api/playlists", json={"title": "Gym"})
    assert client.post("/playlists/gym/sync", json={"enabled": True}).status_code == 409
    assert client.post("/playlists/gym/check").status_code == 409


def wait_ready(client, video_id, tries=50):
    import time

    for _ in range(tries):
        body = client.get(f"/listen/api/fetch/{video_id}").json()
        if body["status"] != "fetching":
            return body
        time.sleep(0.05)
    raise AssertionError("fetch never finished")


@pytest.fixture(autouse=True)
def fresh_fetches():
    listen._fetches.clear()


def test_a_youtube_song_is_fetched_in_the_background_then_served_from_the_cache(client, music_root, monkeypatch):
    calls = []

    def fake_fetch(video_id):
        calls.append(video_id)
        path = downloader.cache_dir() / f"{video_id}.m4a"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b"x" * 500)
        return path

    monkeypatch.setattr(downloader, "fetch_audio", fake_fetch)
    assert client.get("/listen/api/cached/vid00000001").status_code == 404
    assert client.get("/listen/api/fetch/vid00000001").json() == {"status": "idle"}
    assert client.post("/listen/api/fetch/vid00000001").status_code == 200
    assert wait_ready(client, "vid00000001") == {"status": "ready", "src": "/listen/api/cached/vid00000001"}
    got = client.get("/listen/api/cached/vid00000001", headers={"Range": "bytes=0-9"})
    assert got.status_code == 206 and got.headers["content-type"] == "audio/mp4"
    # Asking again is instant and does not fetch twice.
    assert client.post("/listen/api/fetch/vid00000001").json()["status"] == "ready" and calls == ["vid00000001"]
    assert client.post("/listen/api/fetch/bad id").status_code in (400, 404)


def test_a_second_request_joins_a_fetch_still_running(client, music_root, monkeypatch):
    import threading

    gate, calls = threading.Event(), []

    def slow_fetch(video_id):
        calls.append(video_id)
        gate.wait(5)
        path = downloader.cache_dir() / f"{video_id}.m4a"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b"x")
        return path

    monkeypatch.setattr(downloader, "fetch_audio", slow_fetch)
    assert client.post("/listen/api/fetch/vid00000001").json()["status"] == "fetching"
    assert client.post("/listen/api/fetch/vid00000001").json()["status"] == "fetching"
    gate.set()
    assert wait_ready(client, "vid00000001")["status"] == "ready" and len(calls) == 1


def test_a_stuck_fetch_is_reported_as_an_error_not_left_spinning(client, music_root, monkeypatch):
    listen._fetches["vid00000001"] = {"status": "fetching", "started": 0}
    body = client.get("/listen/api/fetch/vid00000001").json()
    assert body["status"] == "error" and "too long" in body["error"]


def test_a_pooled_song_plays_from_the_pool_without_any_fetch(client, pool_track, monkeypatch):
    pool_track(video_id="vid00000001")
    monkeypatch.setattr(downloader, "fetch_audio", lambda v: pytest.fail("should not fetch"))
    assert client.post("/listen/api/fetch/vid00000001").json() == {"status": "ready", "src": "/listen/api/file/vid00000001"}


def test_a_failed_fetch_is_a_short_error(client, monkeypatch):
    def boom(video_id):
        raise RuntimeError("yt-dlp: a very long ugly error " * 20)

    monkeypatch.setattr(downloader, "fetch_audio", boom)
    client.post("/listen/api/fetch/vid00000001")
    body = wait_ready(client, "vid00000001")
    assert body["status"] == "error" and len(body["error"]) < 80


def test_playlist_summaries_carry_sync_state_for_the_one_page_ui(client):
    client.post("/listen/api/playlists", json={"title": "Gym"})
    summary = client.get("/listen/api/playlists").json()[0]
    assert summary["local"] is True and summary["synced"] is False and summary["active_job"] is None


def test_the_cache_keeps_only_the_newest_files(music_root, monkeypatch):
    monkeypatch.setattr(downloader, "_CACHE_KEEP", 2)
    cache = downloader.cache_dir()
    cache.mkdir(parents=True)
    import os
    for i in range(4):
        f = cache / f"v{i}.m4a"
        f.write_bytes(b"x")
        os.utime(f, (1000 + i, 1000 + i))
    downloader._prune_cache()
    assert sorted(p.name for p in cache.iterdir()) == ["v2.m4a", "v3.m4a"]


def test_recommendations_route(client, music_root, pool_track, monkeypatch):
    listen._rec_cache.clear()
    pool_track(video_id="seed0000001", title="Seed One")
    client.post("/listen/api/playlists", json={"title": "Gym"})
    with db.get_conn() as conn:
        db.append_playlist_item(conn, "gym", {"source": "pool", "video_id": "seed0000001"})
    monkeypatch.setattr(
        ytmusic, "related",
        lambda vid: [{"kind": "song", "id": "yt:new00000001", "source": "youtube", "video_id": "new00000001",
                      "title": "Brand New", "artist": "Other", "album": None, "duration_ms": 1000, "art": None}],
    )
    body = client.get("/listen/api/playlists/gym/recommendations").json()
    assert [s["title"] for s in body["songs"]] == ["Brand New"]
    assert client.get("/listen/api/playlists/nope/recommendations").status_code == 404
    client.post("/listen/api/playlists", json={"title": "Empty"})
    assert client.get("/listen/api/playlists/empty/recommendations").status_code == 502


def test_a_403_on_the_media_url_is_retried_once(music_root, monkeypatch):
    import yt_dlp

    attempts = []

    class FakeYDL:
        def __init__(self, opts):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def extract_info(self, url, download):
            attempts.append(url)
            if len(attempts) == 1:
                raise yt_dlp.utils.DownloadError("HTTP Error 403: Forbidden")
            (downloader.cache_dir() / "vid00000001.m4a").write_bytes(b"x")

    monkeypatch.setattr(downloader.yt_dlp, "YoutubeDL", FakeYDL)
    downloader._fetch_locks.clear()
    assert downloader.fetch_audio("vid00000001").name == "vid00000001.m4a"
    assert len(attempts) == 2


def test_other_download_errors_are_not_retried(music_root, monkeypatch):
    import yt_dlp

    attempts = []

    class FakeYDL:
        def __init__(self, opts):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def extract_info(self, url, download):
            attempts.append(url)
            raise yt_dlp.utils.DownloadError("Video unavailable")

    monkeypatch.setattr(downloader.yt_dlp, "YoutubeDL", FakeYDL)
    downloader._fetch_locks.clear()
    with pytest.raises(yt_dlp.utils.DownloadError):
        downloader.fetch_audio("vid00000002")
    assert len(attempts) == 1


def test_asset_urls_change_when_the_css_or_js_changes(client, tmp_path, monkeypatch):
    """A phone must never pair new markup with a cached old stylesheet."""
    first = client.get("/").text
    import re

    version = re.search(r"style\.css\?v=([^\"]+)", first).group(1)
    assert version.startswith(listen_api_version_prefix()) and "-" in version
    from crate import listen_api

    css = listen_api.WEB_DIR / "static" / "listen" / "style.css"
    original = css.read_bytes()
    try:
        css.write_bytes(original + b"\n/* changed */")
        again = re.search(r"style\.css\?v=([^\"]+)", client.get("/").text).group(1)
        assert again != version
    finally:
        css.write_bytes(original)


def listen_api_version_prefix():
    from crate import __version__

    return __version__
