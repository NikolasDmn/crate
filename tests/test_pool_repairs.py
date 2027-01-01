"""Repairs to what earlier versions left in the pool, and what happens on a
music folder from crate 0.2, which this version can't read."""

from __future__ import annotations

import pytest

from crate import core, db
from crate.config import settings


def test_a_folder_from_0_2_is_left_alone(music_root, playlist, caplog):
    with db.get_conn() as conn:
        conn.execute("CREATE TABLE tracks (slug TEXT, video_id TEXT, path TEXT)")
        conn.execute("INSERT INTO tracks VALUES ('mix', 'v1', '/old/001 - Song.mp3')")
    core.tidy_up()
    assert "0.4.0" in caplog.text
    with pytest.raises(RuntimeError, match="0.4.0"):
        core.pull_playlist("http://example/pl")
    with db.get_conn() as conn:
        assert conn.execute("SELECT COUNT(*) FROM tracks").fetchone()[0] == 1


class TestMissingDetailsAreFilledIn:
    def test_backfill_repairs_rows_already_written_without_metadata(self, music_root, pool_track):
        """The state an install migrated by 0.3.0/0.3.1 is already in."""
        path = pool_track(video_id="vESP", title="Espresso", artist="Sabrina Carpenter")
        with db.get_conn() as conn:
            conn.execute(
                "UPDATE pool_tracks SET artist = NULL, duration_ms = NULL WHERE video_id = 'vESP'"
            )
            assert len(db.pool_tracks_missing_metadata(conn)) == 1

        assert core.backfill_pool_metadata() == 1

        with db.get_conn() as conn:
            row = db.get_pool_track(conn, "vESP")
            assert row["artist"] == "Sabrina Carpenter"
            assert row["duration_ms"]
            assert db.pool_tracks_missing_metadata(conn) == []

        assert core.backfill_pool_metadata() == 0  # idempotent


class TestFilesWithoutAMarker:
    """Reported from a real deploy: reconcile found 8 genuine duplicates but
    held every one with "no CRATE_MANAGED marker".

    Files copied over from 0.2 were never stamped, so reconcile could not
    prove that they were crate's.
    """

    def test_backfill_stamps_files_migrated_without_a_marker(self, music_root, pool_track):
        """The state 0.3.0-0.3.3 installs are already in."""
        from crate import tagging
        from mutagen.id3 import ID3

        path = pool_track(video_id="vABC", title="Song")
        id3 = ID3(path)
        id3.delall("TXXX:CRATE_MANAGED")
        id3.save(path)
        assert not tagging.is_crate_managed(path)

        assert core.backfill_pool_markers() == 1
        assert tagging.is_crate_managed(path)
        assert core.backfill_pool_markers() == 0  # idempotent

    def test_backfill_refuses_a_file_outside_the_pool(self, music_root, pool_track):
        """Claiming ownership is not done loosely."""
        from crate import tagging

        pool_track(video_id="vABC", title="Song")
        outside = music_root / "elsewhere.mp3"
        outside.write_bytes((settings.pool_dir / "Song [vABC].mp3").read_bytes())
        from mutagen.id3 import ID3

        id3 = ID3(outside)
        id3.delall("TXXX:CRATE_MANAGED")
        id3.save(outside)
        with db.get_conn() as conn:
            db.record_pool_track(conn, "vABC", str(outside), title="Song",
                                 artist="Artist", duration_ms=1000)

        assert core.backfill_pool_markers() == 0
        assert not tagging.is_crate_managed(outside)

    def test_backfill_refuses_when_the_filename_id_disagrees(self, music_root, pool_track):
        from crate import tagging
        from mutagen.id3 import ID3

        path = pool_track(video_id="vABC", title="Song")
        id3 = ID3(path)
        id3.delall("TXXX:CRATE_MANAGED")
        id3.save(path)
        # Row now claims a different video than the filename encodes.
        with db.get_conn() as conn:
            conn.execute("UPDATE pool_tracks SET video_id = 'vOTHER' WHERE video_id = 'vABC'")

        assert core.backfill_pool_markers() == 0
        assert not tagging.is_crate_managed(path)
