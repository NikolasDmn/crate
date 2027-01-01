"""Ways a swap or a prune could lose a file or a playlist entry."""

from __future__ import annotations

from unittest import mock

import httpx
import pytest

from crate import core, db, m3u, media, navidrome, reconcile
from crate.config import settings


@pytest.fixture
def scenario(playlist, pool_track, candidate, monkeypatch):
    path = pool_track(video_id="v1")
    with db.get_conn() as conn:
        db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])
    m3u.regenerate(playlist)
    cand = candidate(item_id="jf1")
    monkeypatch.setattr(media, "search_external", lambda *a, **k: [cand])
    monkeypatch.setattr(media, "is_configured", lambda: True)
    monkeypatch.setattr(media, "other_playlist_filenames", lambda slugs: set())
    monkeypatch.setattr(media, "carry_favourites", lambda name, item: 0)
    return {"path": path, "slug": playlist, "candidate": cand}


def _items(slug):
    with db.get_conn() as conn:
        return db.playlist_items_for(conn, slug)


def _apply(verify):
    plan = reconcile.preview()
    with mock.patch.object(reconcile, "_verify_playlists_resolve", side_effect=verify):
        return reconcile.apply(plan["plan_token"], ["v1"])


def test_rollback_leaves_other_playlists_library_entries_alone(scenario):
    """A playlist that already used the library file must not be turned into
    a user of crate's copy by another playlist's rollback."""
    cand = scenario["candidate"]
    with db.get_conn() as conn:
        db.create_local_playlist(conn, slug="theirs", title="Theirs")
        ext = db.upsert_external_track(conn, server_item_id=cand.item_id, server_path=cand.server_path)
        db.replace_playlist_items(conn, "theirs", [{"source": "external", "external_id": ext}])

    _apply(lambda slugs, item: (False, "timed out"))

    assert [r["source"] for r in _items("theirs")] == ["external"]
    assert [r["source"] for r in _items(scenario["slug"])] == ["pool"]


def test_an_error_while_checking_also_rolls_back(scenario):
    def boom(slugs, item):
        raise RuntimeError("server fell over")

    result = _apply(boom)

    assert result["applied"] == []
    assert [r["source"] for r in _items(scenario["slug"])] == ["pool"]
    assert scenario["path"].exists()


def test_a_song_put_back_during_the_check_keeps_its_file(scenario):
    """A sync during the 90 second check can point the playlist at crate's
    copy again. Deleting the file then would leave a dead entry."""
    def sync_meanwhile(slugs, item):
        with db.get_conn() as conn:
            db.replace_playlist_items(conn, scenario["slug"], [{"source": "pool", "video_id": "v1"}])
        return True, "confirmed"

    result = _apply(sync_meanwhile)

    assert result["applied"] == []
    assert scenario["path"].exists()
    with db.get_conn() as conn:
        assert db.get_pool_track(conn, "v1") is not None


def test_a_favourite_goes_to_the_library_copy(scenario, monkeypatch):
    carried = []
    monkeypatch.setattr(media, "carry_favourites", lambda name, item: carried.append((name, item)))

    assert _apply(lambda slugs, item: (True, "confirmed"))["applied"] == ["v1"]
    assert carried == [(scenario["path"].name, "jf1")]


def test_no_swap_when_a_favourite_cannot_be_carried_over(scenario, monkeypatch):
    def down(name, item):
        raise media.LookupFailed("down")

    monkeypatch.setattr(media, "carry_favourites", down)

    assert _apply(lambda slugs, item: (True, "confirmed"))["applied"] == []
    assert scenario["path"].exists()
    assert [r["source"] for r in _items(scenario["slug"])] == ["pool"]


def test_a_song_on_your_own_server_playlist_is_not_swapped(scenario, monkeypatch):
    monkeypatch.setattr(media, "other_playlist_filenames", lambda slugs: {scenario["path"].name})

    with pytest.raises(ValueError, match="playlist you made"):
        _apply(lambda slugs, item: (True, "ok"))
    assert reconcile.reconcile_one("v1")[0] == "held"
    assert scenario["path"].exists()


def test_no_swap_when_your_playlists_cannot_be_read(scenario, monkeypatch):
    def down(slugs):
        raise media.LookupFailed("down")

    monkeypatch.setattr(media, "other_playlist_filenames", down)
    assert reconcile.preview()["ready_count"] == 0


def test_crates_own_file_is_never_the_library_copy(scenario, candidate, monkeypatch):
    """If the pool's library is listed in EXTERNAL_LIBRARY_IDS by mistake, the
    'library copy' is the very file about to be deleted."""
    own = candidate(item_id="jfp", server_path=f"/media/music-misc/pool/{scenario['path'].name}")
    monkeypatch.setattr(media, "search_external", lambda *a, **k: [own])
    assert reconcile.preview()["proposals"] == []


def test_prune_keeps_a_file_that_gained_a_playlist_while_pruning(playlist, pool_track, monkeypatch):
    path = pool_track(video_id="v1")
    with db.get_conn() as conn:
        rows = db.list_pool_tracks(conn)
        db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])
    monkeypatch.setattr(core, "find_orphans", lambda: (rows, []))

    assert core._gc_orphan_pool_tracks() == 0
    assert path.exists()


def test_navidrome_made_up_paths_stop_the_prune(music_root, monkeypatch):
    """Without Report Real Path the file names are invented, so no pool file
    would ever look like it is on a playlist."""
    def fake(endpoint, params=None, timeout=15.0):
        if endpoint == "getPlaylists.view":
            return {"playlists": {"playlist": [{"id": "p", "name": "Mine"}]}}
        return {"playlist": {"entry": [{"id": "s", "path": "Artist/Album/01 - Song.mp3"}]}}

    monkeypatch.setattr(navidrome, "_get", fake)
    with pytest.raises(media.LookupFailed):
        navidrome.other_playlist_filenames(set())
