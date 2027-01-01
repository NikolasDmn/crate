"""PRUNE_REMOVED keeps a song that is on any playlist the server has that
crate doesn't manage."""

from __future__ import annotations

import httpx
import pytest

from crate import core, db, jellyfin, media, navidrome
from crate.config import settings


@pytest.fixture
def server(monkeypatch):
    """Pretend the media server is configured and answers with `names`."""
    state = {"names": set(), "fail": False, "hearts": set()}
    monkeypatch.setattr(media, "is_configured", lambda: True)

    def listing(slugs):
        if state["fail"]:
            raise media.LookupFailed("down")
        state["slugs"] = slugs
        return state["names"]

    monkeypatch.setattr(media, "other_playlist_filenames", listing)
    monkeypatch.setattr(media, "favourite_filenames", lambda: state["hearts"])
    return state


def test_song_on_a_foreign_playlist_survives_prune(music_root, pool_track, server):
    kept = pool_track(video_id="k", title="Keeper")
    gone = pool_track(video_id="g", title="Gone")
    server["names"] = {kept.name}

    assert core._gc_orphan_pool_tracks() == 1
    assert kept.exists()
    assert not gone.exists()


def test_a_favourite_survives_prune(music_root, pool_track, server):
    kept = pool_track(video_id="k", title="Keeper")
    gone = pool_track(video_id="g", title="Gone")
    server["hearts"] = {kept.name}

    assert core._gc_orphan_pool_tracks() == 1
    assert kept.exists() and not gone.exists()


def test_prune_does_nothing_when_favourites_cannot_be_read(music_root, pool_track, server, monkeypatch):
    def down():
        raise media.LookupFailed("down")

    monkeypatch.setattr(media, "favourite_filenames", down)
    path = pool_track(video_id="a")
    assert core._gc_orphan_pool_tracks() == 0
    assert path.exists()


def test_navidrome_cannot_answer_for_several_people(monkeypatch):
    monkeypatch.setattr(navidrome, "list_accounts", lambda *a: [media.Account("1", "a"), media.Account("2", "b")])
    with pytest.raises(media.LookupFailed):
        navidrome.favourite_filenames()


def test_prune_does_nothing_when_the_server_cannot_be_asked(music_root, pool_track, server):
    path = pool_track(video_id="a")
    server["fail"] = True

    assert core._gc_orphan_pool_tracks() == 0
    assert path.exists()


def test_prune_without_a_server_still_works(music_root, pool_track, monkeypatch):
    monkeypatch.setattr(media, "is_configured", lambda: False)
    path = pool_track(video_id="a")
    assert core._gc_orphan_pool_tracks() == 1
    assert not path.exists()


def test_jellyfin_lists_foreign_playlists_only(music_root, monkeypatch):
    monkeypatch.setattr(settings, "media_server", "jellyfin")
    monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
    monkeypatch.setattr(settings, "jellyfin_api_key", "k")
    monkeypatch.setattr(settings, "jellyfin_user_id", "u")
    monkeypatch.setattr(settings, "jellyfin_native_playlists", False)

    def handler(request: httpx.Request) -> httpx.Response:
        path = request.url.path
        if path == "/Users":
            return httpx.Response(200, json=[{"Id": "u", "Name": "me"}])
        if path == "/Items":
            return httpx.Response(200, json={"Items": [
                {"Id": "p1", "Path": "/media/music-misc/playlists/mix.m3u"},
                {"Id": "p2", "Path": "/config/data/playlists/abc/playlist.xml"},
            ]})
        if path == "/Playlists/p2/Items":
            return httpx.Response(200, json={"TotalRecordCount": 1, "Items": [
                {"Id": "s", "Path": "/media/music-misc/pool/Rap Song [abc123].mp3"},
            ]})
        raise AssertionError(f"crate's own playlist must not be read: {path}")

    real = httpx.Client
    monkeypatch.setattr(
        httpx, "Client",
        lambda *a, **kw: real(*a, **{**kw, "transport": httpx.MockTransport(handler)}),
    )
    assert jellyfin.other_playlist_filenames({"mix"}) == {"Rap Song [abc123].mp3"}
