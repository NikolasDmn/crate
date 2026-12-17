"""m3u files are UTF-8 with BOM so Jellyfin doesn't mis-guess the encoding."""

from __future__ import annotations

from crate import db, m3u
from crate.config import settings


def _add(playlist, video_id, title):
    with db.get_conn() as conn:
        db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": video_id}])


def test_written_m3u_starts_with_bom_and_round_trips(music_root, playlist, pool_track):
    pool_track(video_id="vM", title="Many Men \u2019Wish Death\u2019")
    _add(playlist, "vM", "x")
    path = m3u.regenerate(playlist)
    assert path.read_bytes()[:3] == b"\xef\xbb\xbf"
    entries = m3u.read_entries(playlist)
    assert entries == ["../pool/Many Men \u2019Wish Death\u2019 [vM].mp3"]


def test_reader_accepts_old_bomless_file(music_root, playlist):
    settings.playlists_dir.mkdir(parents=True, exist_ok=True)
    settings.m3u_path(playlist).write_text("#EXTM3U\n../pool/a \u2019 [x].mp3\n", encoding="utf-8")
    assert m3u.read_entries(playlist) == ["../pool/a \u2019 [x].mp3"]


def test_rewrite_missing_bom_is_idempotent(music_root, playlist, pool_track):
    pool_track(video_id="vM", title="Song")
    _add(playlist, "vM", "x")
    settings.playlists_dir.mkdir(parents=True, exist_ok=True)
    settings.m3u_path(playlist).write_text("#EXTM3U\n", encoding="utf-8")
    assert m3u.rewrite_missing_bom() == 1
    assert settings.m3u_path(playlist).read_bytes()[:3] == b"\xef\xbb\xbf"
    assert "Song [vM].mp3" in "\n".join(m3u.read_entries(playlist))
    assert m3u.rewrite_missing_bom() == 0
