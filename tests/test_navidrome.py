"""The Navidrome backend, against a faked Subsonic server."""

from __future__ import annotations

import httpx
import pytest

from crate import db, m3u, media, navidrome
from crate.config import settings


@pytest.fixture
def nd(monkeypatch):
    monkeypatch.setattr(settings, "media_server", "navidrome")
    monkeypatch.setattr(settings, "navidrome_url", "http://nd.example")
    monkeypatch.setattr(settings, "navidrome_username", "admin")
    monkeypatch.setattr(settings, "navidrome_password", "pw")
    monkeypatch.setattr(settings, "external_library_ids", "1,2")
    monkeypatch.setattr(navidrome, "_warned_paths", False)
    seen = []
    state = {"handler": None}

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return state["handler"](request)

    real = httpx.Client
    monkeypatch.setattr(
        httpx, "Client",
        lambda *a, **kw: real(*a, **{**kw, "transport": httpx.MockTransport(handler)}),
    )

    def serve(fn):
        state["handler"] = fn
        return seen

    return serve


def ok(**payload):
    return httpx.Response(200, json={"subsonic-response": {"status": "ok", **payload}})


def song(**kw):
    return {"id": "s1", "title": "Song", "artist": "A", "duration": 180, "path": "/music/A/Song.flac",
            "suffix": "FLAC", "coverArt": "mf-s1", "albumId": "al1", **kw}


def test_backend_switch(nd):
    assert media.backend() is navidrome


def test_unknown_backend_is_an_error(monkeypatch):
    monkeypatch.setattr(settings, "media_server", "plex")
    with pytest.raises(ValueError):
        media.backend()


def test_requests_use_salted_token_auth_and_never_send_the_password(nd):
    seen = nd(lambda r: ok(searchResult3={}))
    media.search_listen("x")
    params = dict(seen[0].url.params)
    assert params["u"] == "admin" and params["t"] and params["s"] and "pw" not in str(seen[0].url)
    import hashlib
    assert params["t"] == hashlib.md5(("pw" + params["s"]).encode()).hexdigest()


def test_search_external_is_scoped_to_the_allowlisted_libraries(nd):
    seen = nd(lambda r: ok(searchResult3={"song": [song()]}))
    out = media.search_external("Song")
    assert seen[0].url.params.get_list("musicFolderId") == ["1", "2"]
    assert out[0].item_id == "s1" and out[0].duration_ms == 180000 and out[0].container == "flac"


def test_search_external_needs_the_allowlist(nd, monkeypatch):
    nd(lambda r: ok(searchResult3={}))
    monkeypatch.setattr(settings, "external_library_ids", "")
    with pytest.raises(media.LookupFailed):
        media.search_external("Song")


def test_made_up_paths_are_dropped(nd):
    nd(lambda r: ok(searchResult3={"song": [song(path="A/Album/01 - Song.flac")]}))
    assert media.search_external("Song") == []


def test_a_refused_request_is_a_failure_not_an_empty_answer(nd):
    nd(lambda r: httpx.Response(200, json={"subsonic-response": {
        "status": "failed", "error": {"code": 40, "message": "Wrong username or password"}}}))
    with pytest.raises(media.LookupFailed, match="Wrong username"):
        media.search_external("Song")


def test_http_errors_are_failures(nd):
    nd(lambda r: httpx.Response(500))
    with pytest.raises(media.LookupFailed):
        media.search_external("Song")


def test_listing_pages_through_each_library(nd):
    def handler(r):
        offset = int(r.url.params.get("songOffset", 0))
        n = 2 if offset == 0 else 1
        return ok(searchResult3={"song": [song(id=f"{r.url.params['musicFolderId']}-{offset + i}") for i in range(n)]})

    nd(handler)
    out = navidrome.list_external_audio(page_size=2)
    assert [c.item_id for c in out] == ["1-0", "1-1", "1-2", "2-0", "2-1", "2-2"]


def test_get_track_none_when_not_found_but_failures_raise(nd):
    nd(lambda r: httpx.Response(200, json={"subsonic-response": {
        "status": "failed", "error": {"code": 70, "message": "not found"}}}))
    assert media.get_track("x") is None
    nd(lambda r: httpx.Response(200, json={"subsonic-response": {
        "status": "failed", "error": {"code": 40, "message": "bad login"}}}))
    with pytest.raises(media.LookupFailed):
        media.get_track("x")


def test_get_track_returns_a_plain_track(nd):
    nd(lambda r: ok(song=song()))
    t = media.get_track("s1")
    assert (t.item_id, t.path, t.art_id, t.duration_ms) == ("s1", "/music/A/Song.flac", "mf-s1", 180000)


def test_get_track_with_a_made_up_path_is_unknown_not_gone(nd):
    # None would read as "deleted" to the link check, and a made-up path
    # written into an m3u resolves to nothing.
    nd(lambda r: ok(song=song(path="A/Album/01 - Song.flac")))
    with pytest.raises(media.LookupFailed, match="Report Real Path"):
        media.get_track("s1")


def test_requests_send_a_fixed_user_agent(nd):
    # Navidrome finds the player (and its Report Real Path setting) by user
    # agent, so it must not change when httpx is upgraded.
    seen = nd(lambda r: ok(searchResult3={}))
    media.search_external("Song")
    assert seen[0].headers["user-agent"] == "crate"
    _, headers, _ = navidrome.stream_request("s1")
    assert headers["User-Agent"] == "crate"


def test_search_listen_and_album_detail(nd):
    def handler(r):
        if r.url.path.endswith("getAlbum.view"):
            return ok(album={"id": "al1", "name": "Rec", "artist": "A", "year": 2020, "coverArt": "al-al1",
                             "song": [song(id="b", track=2), song(id="a", track=1)]})
        return ok(searchResult3={"song": [song()], "album": [{"id": "al1", "name": "Rec", "coverArt": "al-al1"}],
                                 "artist": [{"id": "ar1", "name": "Band", "coverArt": "ar-ar1"}]})

    nd(handler)
    out = media.search_listen("x")
    assert out["albums"][0].art_id == "al-al1" and out["artists"][0].art_id == "ar-ar1"
    album, songs = media.album_detail("al1")
    assert album.year == 2020 and [s.item_id for s in songs] == ["a", "b"]


def test_playlist_lookup_matches_the_title_crate_wrote(nd, music_root):
    with db.get_conn() as conn:
        db.create_local_playlist(conn, slug="road-trip", title="Road Trip")
    nd(lambda r: ok(playlists={"playlist": [{"id": "p0", "name": "Other"}, {"id": "p1", "name": "Road Trip"}]})
       if r.url.path.endswith("getPlaylists.view")
       else ok(playlist={"id": "p1", "entry": [{"id": "s1"}, {"id": "s2"}]}))
    assert media.find_playlist_for_slug("road-trip") == "p1"
    assert media.find_playlist_for_slug("missing") is None
    assert media.playlist_item_ids("p1") == ["s1", "s2"]


def test_trigger_scan_never_raises(nd):
    seen = nd(lambda r: httpx.Response(500))
    media.trigger_scan()
    assert seen[0].url.path.endswith("startScan.view")


def test_stream_request_asks_for_the_original(nd):
    url, headers, params = media.stream_request("s1")
    assert url == "http://nd.example/rest/stream.view" and params["format"] == "raw" and params["id"] == "s1"


def test_m3u_carries_the_playlist_name_on_line_two(music_root):
    with db.get_conn() as conn:
        db.create_local_playlist(conn, slug="road-trip", title="Road Trip")
    text = m3u.regenerate("road-trip").read_text(encoding=m3u.M3U_ENCODING).splitlines()
    assert text[:2] == ["#EXTM3U", "#PLAYLIST:Road Trip"]
