"""Pool files whose title starts with "." must not be hidden dotfiles."""

from __future__ import annotations

from crate import core, db, m3u, tagging
from crate.config import settings
from crate.downloader import unhidden_name, unhide_file


def test_unhidden_name_strips_leading_dots_and_keeps_id():
    assert unhidden_name("...Baby One More Time [91Niv2q4gvc].mp3") == "Baby One More Time [91Niv2q4gvc].mp3"
    assert unhidden_name("Song [abc].mp3") == "Song [abc].mp3"
    assert unhidden_name(". .x [i].mp3") == "x [i].mp3"


def test_unhide_file_renames_on_disk(tmp_path):
    f = tmp_path / "...Hey [id1].mp3"
    f.write_bytes(b"x")
    out = unhide_file(f)
    assert out.name == "Hey [id1].mp3" and out.exists() and not f.exists()


def test_unhide_file_leaves_normal_and_collisions(tmp_path):
    ok = tmp_path / "Fine [a].mp3"
    ok.write_bytes(b"x")
    assert unhide_file(ok) == ok
    hidden = tmp_path / ".Dup [b].mp3"
    hidden.write_bytes(b"x")
    (tmp_path / "Dup [b].mp3").write_bytes(b"y")
    assert unhide_file(hidden) == hidden


def test_fixup_renames_updates_row_and_m3u(music_root, playlist, pool_track):
    path = pool_track(video_id="vDOT", title="...Baby")
    hidden = path.with_name("...Baby [vDOT].mp3")
    assert hidden.name.startswith(".")
    with db.get_conn() as conn:
        db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "vDOT"}])
    m3u.regenerate(playlist)
    assert "../pool/...Baby [vDOT].mp3" in settings.m3u_path(playlist).read_text()

    assert core.fix_hidden_pool_files() == 1
    new = settings.pool_dir / "Baby [vDOT].mp3"
    assert new.exists() and not hidden.exists()
    with db.get_conn() as conn:
        assert db.get_pool_track(conn, "vDOT")["path"] == str(new)
    text = settings.m3u_path(playlist).read_text()
    assert "../pool/Baby [vDOT].mp3" in text and "...Baby [vDOT]" not in text
    assert tagging.is_crate_managed(new)
    assert core.fix_hidden_pool_files() == 0  # idempotent
    assert core.backfill_pool_markers() == 0
