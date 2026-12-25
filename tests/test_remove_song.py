from __future__ import annotations

import pytest

from crate import db, listen
from crate.config import settings


@pytest.fixture
def lists(music_root):
    db.init_db()
    with db.get_conn() as conn:
        for vid in ("aaaaaaaaaaa", "bbbbbbbbbbb"):
            path = settings.pool_dir / f"{vid} [{vid}].mp3"
            path.write_bytes(b"x")
            db.record_pool_track(conn, video_id=vid, path=str(path), title=vid, artist="a", duration_ms=1)
        db.create_local_playlist(conn, slug="mine", title="Mine")
        db.upsert_playlist(conn, yt_id="yt", slug="yt", title="YT", url="u")
        db.append_playlist_item(conn, "mine", {"source": "pool", "video_id": "aaaaaaaaaaa"})
        db.replace_playlist_items(conn, "yt", [{"source": "pool", "video_id": "aaaaaaaaaaa"}])
        db.append_playlist_item(conn, "yt", {"source": "pool", "video_id": "bbbbbbbbbbb"})


def ids(slug):
    return [t["video_id"] for t in listen.playlist_tracks(slug)]


def test_removes_from_that_playlist_only_and_keeps_the_file(lists):
    listen.remove_song("mine", video_id="aaaaaaaaaaa")
    assert ids("mine") == []
    assert ids("yt") == ["aaaaaaaaaaa", "bbbbbbbbbbb"]
    assert len(list(settings.pool_dir.glob("*.mp3"))) == 2


def test_only_hand_added_songs_leave_a_youtube_playlist(lists):
    assert [t["removable"] for t in listen.playlist_tracks("yt")] == [False, True]
    with pytest.raises(listen.AddError):
        listen.remove_song("yt", video_id="aaaaaaaaaaa")
    listen.remove_song("yt", video_id="bbbbbbbbbbb")
    assert ids("yt") == ["aaaaaaaaaaa"]


def test_a_song_that_is_not_there(lists):
    with pytest.raises(listen.AddError):
        listen.remove_song("mine", video_id="bbbbbbbbbbb")
