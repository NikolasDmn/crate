from __future__ import annotations

import pytest

from crate import core, db, listen, trash
from crate.config import settings

VID = "aaaaaaaaaaa"


@pytest.fixture
def pool(music_root):
    db.init_db()
    path = settings.pool_dir / f"Song [{VID}].mp3"
    path.write_bytes(b"audio")
    with db.get_conn() as conn:
        db.record_pool_track(conn, VID, str(path), title="Song", artist="A", duration_ms=1000)
    core.add_to_archive(VID)
    return path


def test_a_pruned_song_can_be_restored_and_is_not_pruned_again(pool):
    assert core._gc_orphan_pool_tracks() == 1
    assert not pool.exists()
    [entry] = trash.entries()
    assert entry["reason"] == "pruned" and entry["days_left"] == 7

    assert trash.restore(entry["id"]) == ["Restored"]
    assert pool.read_bytes() == b"audio"
    assert trash.entries() == []
    assert [t["video_id"] for t in listen.playlist_tracks("restored")] == [VID]
    assert core._gc_orphan_pool_tracks() == 0
    assert VID in core._read_archive_ids(settings.archive_path)


def test_a_swapped_song_goes_back_on_its_playlist(pool):
    with db.get_conn() as conn:
        db.create_local_playlist(conn, slug="mine", title="Mine")
        db.append_playlist_item(conn, "mine", {"source": "pool", "video_id": VID})
        external = db.upsert_external_track(
            conn, server_item_id="lib00000001", server_path="/music/s.flac",
            title="Song", artist="A", duration_ms=1000,
        )
        db.repoint_video_to_external(conn, VID, external)
        db.set_video_link(conn, VID, external)
        row = db.get_pool_track(conn, VID)
        db.delete_pool_track(conn, VID)
        trash.put(conn, row, pool, trash.SWAPPED, ["mine"])
    assert not trash.keeps_mp3(VID)

    assert trash.restore(trash.entries()[0]["id"]) == ["Mine"]
    assert pool.exists()
    assert [t["video_id"] for t in listen.playlist_tracks("mine")] == [VID]
    with db.get_conn() as conn:
        assert db.get_video_link(conn, VID) is None
    assert trash.keeps_mp3(VID)


def test_old_songs_are_emptied(pool):
    core._gc_orphan_pool_tracks()
    assert trash.empty_expired() == 0
    later = trash.time.time() + 8 * 86400
    assert trash.empty_expired(now=later) == 1
    assert trash.entries() == []
    assert list(trash.trash_dir().iterdir()) == []


def test_restore_refuses_when_crate_has_the_song_again(pool):
    core._gc_orphan_pool_tracks()
    pool.write_bytes(b"new copy")
    with db.get_conn() as conn:
        db.record_pool_track(conn, VID, str(pool), title="Song", artist="A", duration_ms=1000)
    with pytest.raises(trash.RestoreFailed):
        trash.restore(trash.entries()[0]["id"])
    assert pool.read_bytes() == b"new copy"


def test_zero_days_deletes_at_once(pool, monkeypatch):
    monkeypatch.setattr(settings, "trash_days", 0)
    core._gc_orphan_pool_tracks()
    assert not pool.exists() and trash.entries() == []
