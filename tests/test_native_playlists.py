"""Crate keeps its playlists as real Jellyfin playlists, so songs added in
Jellyfin can stay, and only songs from the source are ever removed."""

from __future__ import annotations

import json
import random

import httpx
import pytest

from crate import core, db, jellyfin, m3u, media
from crate.config import settings


class FakeJellyfin:
    """Just enough of the Jellyfin API: a song library and playlists."""

    def __init__(self):
        self.songs = {}  # id -> path
        self.playlists = {}  # id -> list of item ids
        self.created = 0
        self.hearts = {}  # user -> ids
        self.old = False  # before version 12: no adding in the middle
        self.shortest = None  # the fewest songs a playlist held during a test

    def handler(self, request: httpx.Request) -> httpx.Response:
        path, q = request.url.path, dict(request.url.params)
        if request.method == "GET" and path == "/Users":
            return httpx.Response(200, json=[{"Id": "u", "Name": "me"}, {"Id": "v", "Name": "ana"}])
        if request.method == "GET" and path == "/Items":
            if q.get("IncludeItemTypes") == "Audio":
                mine = self.hearts.get(q.get("userId"), set())
                items = [{"Id": i, "Path": p, "Name": "t"} for i, p in self.songs.items()
                         if q.get("Filters") != "IsFavorite" or i in mine]
                return httpx.Response(200, json={"Items": items, "TotalRecordCount": len(items)})
            return httpx.Response(200, json={"Items": [], "TotalRecordCount": 0})
        if request.method == "GET" and path.startswith("/Items/") and path.count("/") == 2:
            i = path.split("/")[2]
            return httpx.Response(200, json={"Id": i, "Type": "Audio", "Path": self.songs[i], "Name": "t"})
        if path.startswith("/Users/") and request.method == "GET":
            i = path.split("/")[-1]
            return httpx.Response(200, json={"Id": i, "Type": "Audio", "Path": self.songs[i], "Name": "t"})
        if request.method == "POST" and path == "/Playlists":
            body = json.loads(request.content)
            self.created += 1
            pid = f"pl{self.created}"
            self.playlists[pid] = list(body["Ids"])
            return httpx.Response(200, json={"Id": pid})
        if request.method == "POST" and path == "/Library/Refresh":
            return httpx.Response(204)
        parts = path.strip("/").split("/")
        if parts[0] == "Playlists" and parts[-1] == "Items":
            pid = parts[1]
            if pid not in self.playlists:
                return httpx.Response(404)
            if request.method == "GET":
                items = [{"Id": i, "PlaylistItemId": f"e-{i}"} for i in self.playlists[pid]]
                return httpx.Response(200, json={"Items": items, "TotalRecordCount": len(items)})
            if request.method == "DELETE":
                gone = {e[2:] for e in q["entryIds"].split(",")}
                self.playlists[pid] = [i for i in self.playlists[pid] if i not in gone]
                self.shortest = min(len(self.playlists[pid]), self.shortest or 10**6)
                return httpx.Response(204)
            if request.method == "POST":
                at = len(self.playlists[pid]) if self.old or "position" not in q else int(q["position"])
                self.playlists[pid][at:at] = q["ids"].split(",")
                return httpx.Response(204)
        if request.method == "POST" and parts[0] == "UserFavoriteItems":
            self.hearts.setdefault(q["userId"], set()).add(parts[1])
            return httpx.Response(200, json={})
        if request.method == "DELETE" and parts[0] == "Items":
            self.playlists.pop(parts[1], None)
            return httpx.Response(204)
        raise AssertionError(f"unexpected {request.method} {request.url}")


@pytest.fixture
def jf(monkeypatch, music_root):
    fake = FakeJellyfin()
    monkeypatch.setattr(settings, "media_server", "jellyfin")
    monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
    monkeypatch.setattr(settings, "jellyfin_api_key", "k")
    monkeypatch.setattr(settings, "jellyfin_user_id", "u")
    monkeypatch.setattr(settings, "jellyfin_native_playlists", True)
    real = httpx.Client
    monkeypatch.setattr(
        httpx, "Client",
        lambda *a, **kw: real(*a, **{**kw, "transport": httpx.MockTransport(lambda r: fake.handler(r))}),
    )
    jellyfin._NAME_IDS.update(at=0.0, ids={})
    return fake


def _put(conn, slug, items):
    db.replace_playlist_items(conn, slug, items)


def test_playlist_is_created_on_the_server_and_no_m3u_is_left(jf, playlist, pool_track):
    song = pool_track(video_id="a", title="Mine")
    jf.songs["s1"] = f"/media/music-misc/pool/{song.name}"
    with db.get_conn() as conn:
        _put(conn, "mix", [{"source": "pool", "video_id": "a"}])
    m3u.regenerate("mix")
    assert jf.playlists == {"pl1": ["s1"]}
    assert not settings.m3u_path("mix").exists()


def test_added_in_jellyfin_survives_sync_and_prune(jf, playlist, pool_track):
    mine = pool_track(video_id="a", title="Mine")
    other = pool_track(video_id="b", title="Other")
    jf.songs.update(s1=f"/media/pool/{mine.name}", s2=f"/media/pool/{other.name}", s3="/media/lib/x.flac")
    with db.get_conn() as conn:
        _put(conn, "mix", [{"source": "pool", "video_id": "a"}])
    m3u.regenerate("mix")

    jf.playlists["pl1"] += ["s2", "s3"]  # someone adds two songs in the app

    assert core.adopt_server_additions("mix") == 2
    for _ in range(2):
        core._sync_membership("mix", [])  # the source now lists nothing
    m3u.regenerate("mix")
    with db.get_conn() as conn:
        rows = db.playlist_items_for(conn, "mix")
    assert {r["path"] for r in rows} == {str(other), "/media/lib/x.flac"}
    assert jf.playlists["pl1"] == ["s2", "s3"]  # the source's song is gone, the adds stay
    assert core._gc_orphan_pool_tracks() == 1  # only "Mine" is pruned
    assert other.exists() and not mine.exists()


def test_unchanged_playlist_is_not_touched(jf, playlist, pool_track):
    song = pool_track(video_id="a", title="Mine")
    jf.songs["s1"] = f"/media/pool/{song.name}"
    with db.get_conn() as conn:
        _put(conn, "mix", [{"source": "pool", "video_id": "a"}])
    m3u.regenerate("mix")
    jf.playlists["pl1"].append("zzz")  # sentinel: a rewrite would wipe it
    jf.songs["zzz"] = "/x/zzz.mp3"
    jf.playlists["pl1"].remove("zzz")
    m3u.regenerate("mix")
    assert jf.created == 1 and jf.playlists["pl1"] == ["s1"]


def test_crate_playlists_do_not_count_as_foreign_for_prune(jf, playlist):
    with db.get_conn() as conn:
        db.set_native_playlist(conn, "mix", "pl1", ["s1"])
    jf.playlists["pl1"] = ["s1"]
    orig = jellyfin._get_json

    def fake_get(path, params, timeout=15.0):
        if path == "/Users":
            return []
        if path == "/Items":
            return {"Items": [{"Id": "pl1", "Path": "/config/playlists/x/playlist.xml"}]}
        raise AssertionError("crate's own playlist must not be read")

    jellyfin._get_json = fake_get
    try:
        assert jellyfin.other_playlist_filenames({"mix"}) == set()
    finally:
        jellyfin._get_json = orig


def test_removing_a_playlist_deletes_it_on_the_server(jf, playlist, pool_track):
    song = pool_track(video_id="a", title="Mine")
    jf.songs["s1"] = f"/media/pool/{song.name}"
    with db.get_conn() as conn:
        _put(conn, "mix", [{"source": "pool", "video_id": "a"}])
    m3u.regenerate("mix")
    core.remove_playlist("mix")
    assert jf.playlists == {}
    with db.get_conn() as conn:
        assert db.get_native_playlist(conn, "mix") is None


def _setup_with_manual_add(jf, pool_track):
    mine = pool_track(video_id="a", title="Mine")
    jf.songs.update(s1=f"/media/pool/{mine.name}", s3="/media/lib/x.flac")
    with db.get_conn() as conn:
        _put(conn, "mix", [{"source": "pool", "video_id": "a"}])
    m3u.regenerate("mix")
    jf.playlists["pl1"].append("s3")
    assert core.adopt_server_additions("mix") == 1
    m3u.regenerate("mix")
    assert jf.playlists["pl1"] == ["s1", "s3"]


def test_removing_a_hand_added_song_in_jellyfin_drops_it(jf, playlist, pool_track):
    _setup_with_manual_add(jf, pool_track)
    jf.playlists["pl1"].remove("s3")  # taken off in the app
    core.adopt_server_additions("mix")
    core._sync_membership("mix", [])
    m3u.regenerate("mix")
    assert "s3" not in jf.playlists["pl1"]


def test_removing_a_synced_song_in_jellyfin_does_not_stick(jf, playlist, pool_track):
    _setup_with_manual_add(jf, pool_track)
    jf.playlists["pl1"].remove("s1")
    core.adopt_server_additions("mix")
    m3u.regenerate("mix")
    assert jf.playlists["pl1"] == ["s1", "s3"]  # source song and the add both still there


def test_half_finished_update_is_not_read_as_removals(jf, playlist, pool_track):
    _setup_with_manual_add(jf, pool_track)
    with db.get_conn() as conn:
        rec = db.get_native_playlist(conn, "mix")
        db.set_native_playlist(conn, "mix", rec["server_id"], rec["last_ids"], settled=False)
    jf.playlists["pl1"] = []  # an update died after clearing
    core.adopt_server_additions("mix")
    with db.get_conn() as conn:
        assert len(db.manual_playlist_items(conn, "mix")) == 1


@pytest.mark.parametrize("old", [False, True])
def test_any_order_is_reached(jf, old):
    jf.old = old
    rng = random.Random(3)
    for _ in range(300):
        before = rng.choices("abcdefgh", k=rng.randint(0, 8))  # some twice
        wanted = rng.sample("abcdefgh", rng.randint(0, 8))
        jf.playlists["p"] = list(before)
        jellyfin._rearrange("p", "u", jellyfin._playlist_entries("p", "u"), wanted)
        assert jf.playlists["p"] == wanted


def test_a_swap_in_a_long_playlist_never_empties_it(jf):
    jf.playlists["p"] = [f"s{i}" for i in range(50)]
    wanted = list(jf.playlists["p"])
    wanted[20] = "better"
    jellyfin._rearrange("p", "u", jellyfin._playlist_entries("p", "u"), wanted)
    assert jf.playlists["p"] == wanted
    assert jf.shortest == 49


def test_a_heart_is_carried_to_the_better_copy(jf):
    jf.songs.update(s1="/media/pool/song [a].m4a", s2="/media/lib/song.flac")
    jf.hearts = {"v": {"s1"}}
    assert jellyfin.favourite_filenames() == {"song [a].m4a"}
    assert jellyfin.carry_favourites("song [a].m4a", "s2") == 1
    assert jf.hearts == {"v": {"s1", "s2"}}
