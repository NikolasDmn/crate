"""The media-server seam: Jellyfin answers become plain shapes."""

from __future__ import annotations

import httpx

from crate import jellyfin, media
from crate.config import settings


def _mock(monkeypatch, handler):
    monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
    monkeypatch.setattr(settings, "jellyfin_api_key", "k")
    monkeypatch.setattr(settings, "jellyfin_user_id", "u")
    real = httpx.Client
    monkeypatch.setattr(
        httpx, "Client",
        lambda *a, **kw: real(*a, **{**kw, "transport": httpx.MockTransport(handler)}),
    )


def test_media_delegates_to_the_jellyfin_backend():
    assert media.backend() is jellyfin
    assert media.LookupFailed is jellyfin.LookupFailed
    assert media.Candidate is jellyfin.Candidate


def test_search_listen_returns_plain_shapes(monkeypatch):
    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/Artists":
            return httpx.Response(200, json={"Items": [{"Id": "ar1", "Name": "Band"}]})
        return httpx.Response(200, json={"Items": [
            {"Id": "s1", "Type": "Audio", "Name": "Song", "AlbumId": "al1", "Album": "Rec",
             "ArtistItems": [{"Name": "A"}, {"Name": "B"}], "RunTimeTicks": 1800000000,
             "Path": "/m/s.flac"},
            {"Id": "al1", "Type": "MusicAlbum", "Name": "Rec", "AlbumArtist": "A", "ProductionYear": 2020},
        ]})

    _mock(monkeypatch, handler)
    out = media.search_listen("song")
    song = out["songs"][0]
    assert (song.item_id, song.artist, song.album, song.duration_ms, song.art_id) == ("s1", "A, B", "Rec", 180000, "al1")
    assert out["albums"][0] == media.Album(item_id="al1", title="Rec", artist="A", year=2020, art_id="al1")
    assert out["artists"] == [media.Artist(item_id="ar1", name="Band", art_id="ar1")]


def test_get_track_is_none_for_anything_that_is_not_a_song_with_a_file(monkeypatch):
    items = {
        "gone": (404, {}),
        "album": (200, {"Id": "album", "Type": "MusicAlbum"}),
        "nofile": (200, {"Id": "nofile", "Type": "Audio"}),
        "ok": (200, {"Id": "ok", "Type": "Audio", "Name": "T", "Path": "/m/t.mp3"}),
    }

    def handler(request: httpx.Request) -> httpx.Response:
        status, body = items[request.url.path.rsplit("/", 1)[1]]
        return httpx.Response(status, json=body)

    _mock(monkeypatch, handler)
    assert [media.get_track(i) is None for i in ("gone", "album", "nofile")] == [True] * 3
    assert media.get_track("ok").path == "/m/t.mp3"


def test_stream_request_keeps_the_key_in_the_header(monkeypatch):
    monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example/")
    monkeypatch.setattr(settings, "jellyfin_api_key", "secret")
    url, headers, params = media.stream_request("abc")
    assert url == "http://jf.example/Audio/abc/stream" and params == {"static": "true"}
    assert "secret" in headers["Authorization"] and "secret" not in url
