"""Songs added to a crate playlist on the media server stay through a sync
and keep their file out of a prune."""

from __future__ import annotations

import os
import time

import pytest

from crate import core, db, m3u, media
from crate.config import settings


class FakeTrack:
    def __init__(self, item_id, path):
        self.item_id, self.path = item_id, path
        self.title, self.artist, self.duration_ms = "T", "A", 1000


@pytest.fixture
def server(monkeypatch):
    state = {"ids": [], "tracks": {}, "fail": False}
    monkeypatch.setattr(media, "is_configured", lambda: True)
    monkeypatch.setattr(media, "find_playlist_for_slug", lambda slug: "pl1")

    def ids(_):
        if state["fail"]:
            raise media.LookupFailed("down")
        return state["ids"]

    monkeypatch.setattr(media, "playlist_item_ids", ids)
    monkeypatch.setattr(media, "get_track", lambda i: state["tracks"].get(i))
    return state


def _old_m3u(slug):
    path = m3u.regenerate(slug)
    old = time.time() - 3600
    os.utime(path, (old, old))


def test_server_addition_survives_sync(music_root, playlist, pool_track, server):
    mine = pool_track(video_id="a", title="Mine")
    with db.get_conn() as conn:
        db.replace_playlist_items(conn, "mix", [{"source": "pool", "video_id": "a"}])
    _old_m3u("mix")
    server["ids"] = ["ext1"]
    server["tracks"] = {"ext1": FakeTrack("ext1", "/media/music/X/extra.flac")}

    assert core.adopt_server_additions("mix") == 1
    # source now lists nothing; the extra stays, the YouTube-only song goes
    core._sync_membership("mix", [])
    core._sync_membership("mix", [])
    with db.get_conn() as conn:
        rows = db.playlist_items_for(conn, "mix")
    assert [r["path"] for r in rows] == ["/media/music/X/extra.flac"]
    assert rows[0]["manual"]
    assert mine.exists()


def test_extra_pool_song_is_protected_from_prune(music_root, playlist, pool_track, server):
    other = pool_track(video_id="b", title="Other")
    _old_m3u("mix")
    server["ids"] = ["p"]
    server["tracks"] = {"p": FakeTrack("p", str(other))}

    assert core.adopt_server_additions("mix") == 1
    assert core._gc_orphan_pool_tracks() == 0
    assert other.exists()


def test_nothing_adopted_when_crate_just_wrote_the_m3u(music_root, playlist, server):
    m3u.regenerate("mix")  # fresh mtime: server may still show the old list
    server["ids"] = ["ext1"]
    server["tracks"] = {"ext1": FakeTrack("ext1", "/media/x.flac")}
    assert core.adopt_server_additions("mix") == 0


def test_songs_crate_wrote_are_not_adopted(music_root, playlist, pool_track, server):
    mine = pool_track(video_id="a", title="Mine")
    with db.get_conn() as conn:
        db.replace_playlist_items(conn, "mix", [{"source": "pool", "video_id": "a"}])
    _old_m3u("mix")
    server["ids"] = ["x"]
    server["tracks"] = {"x": FakeTrack("x", f"/media/music-misc/pool/{mine.name}")}
    assert core.adopt_server_additions("mix") == 0


def test_server_down_adopts_nothing(music_root, playlist, server):
    _old_m3u("mix")
    server["fail"] = True
    assert core.adopt_server_additions("mix") == 0
