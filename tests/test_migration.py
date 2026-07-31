"""Migration from the pre-v3 per-playlist layout onto the pool.

It runs unattended at startup, so the properties that matter are the ones a
human would otherwise be there to catch: that it never runs twice, that a
crashed run can be finished, and that it never silently produces an empty
library.

The fixture reproduces the awkward cases from the real install: the same
video downloaded into two playlists, two *different* uploads of the same
song, and a filename collision that a flat pool would otherwise resolve by
overwriting.
"""

from __future__ import annotations

import pytest

from crate import db, m3u, migration
from crate.config import settings

LEGACY_SCHEMA = """
CREATE TABLE IF NOT EXISTS tracks (
    slug TEXT NOT NULL, video_id TEXT NOT NULL, path TEXT NOT NULL,
    added_at TEXT NOT NULL, kind TEXT NOT NULL DEFAULT 'local', seq INTEGER,
    PRIMARY KEY (slug, video_id)
);
"""


@pytest.fixture
def legacy(music_root):
    """A v2-shaped install."""
    with db.get_conn() as conn:
        conn.executescript(LEGACY_SCHEMA)

    def track(slug, seq, title, content):
        folder = music_root / slug
        folder.mkdir(parents=True, exist_ok=True)
        path = folder / f"{seq:03d} - {title}.mp3"
        path.write_bytes(content)
        return str(path)

    rows = [
        # one video, two playlists, byte-identical -> collapses to one file
        ("roadtrip", "vSAME", track("roadtrip", 28, "Shared", b"SHARED" * 100), "t1", "local", 28),
        ("party", "vSAME", track("party", 29, "Shared", b"SHARED" * 100), "t2", "local", 29),
        # same song, DIFFERENT uploads -> must stay two pool entries
        ("roadtrip", "vUP1", track("roadtrip", 36, "Twice", b"UPLOAD-ONE" * 90), "t3", "local", 36),
        ("party", "vUP2", track("party", 5, "Twice", b"UPLOAD-TWO-LONGER" * 90), "t4", "local", 5),
        # identical filenames in different folders -> would overwrite if
        # flattened on title alone
        ("roadtrip", "vI1", track("roadtrip", 1, "Intro", b"INTRO-A" * 50), "t5", "local", 1),
        ("party", "vI2", track("party", 1, "Intro", b"INTRO-B" * 50), "t6", "local", 1),
        # a v2 "external" row -> crate never owned this, must be dropped
        ("roadtrip", "vEXT", "/media/music/Someone/Real.flac", "t7", "external", 99),
        # a row whose file has vanished
        ("roadtrip", "vGONE", str(music_root / "roadtrip" / "404.mp3"), "t8", "local", 40),
    ]

    with db.get_conn() as conn:
        for slug in ("roadtrip", "party"):
            conn.execute(
                "INSERT INTO playlists (yt_id, slug, title, url, synced, created_at)"
                " VALUES (?, ?, ?, 'u', 0, 't')",
                (slug, slug, slug),
            )
        conn.executemany(
            "INSERT INTO tracks (slug, video_id, path, added_at, kind, seq)"
            " VALUES (?, ?, ?, ?, ?, ?)",
            rows,
        )
    (settings.state_dir / "archives").mkdir(parents=True, exist_ok=True)
    (settings.state_dir / "archives" / "roadtrip.txt").write_text("youtube vSAME\nyoutube vOLD\n")
    return rows


def _pool_names():
    return sorted(p.name for p in settings.pool_dir.glob("*.mp3"))


class TestDryRun:
    def test_changes_nothing(self, legacy):
        before = sorted(p.name for p in (settings.music_root / "roadtrip").iterdir())
        plan = migration.run(dry_run=True)
        assert plan["status"] == "dry-run"
        assert _pool_names() == []
        assert sorted(p.name for p in (settings.music_root / "roadtrip").iterdir()) == before

    def test_reports_the_collapse_without_conflating_uploads(self, legacy):
        plan = migration.plan()
        assert list(plan["collapsed_videos"]) == ["vSAME"]
        assert plan["external_rows_dropped"] == 1


class TestMigration:
    def test_produces_one_pool_file_per_distinct_video(self, legacy):
        migration.run()
        names = _pool_names()
        assert len(names) == 5, names
        # the same video collapsed; the two different uploads did not
        assert any("[vSAME]" in n for n in names)
        assert any("[vUP1]" in n for n in names)
        assert any("[vUP2]" in n for n in names)

    def test_filename_collision_does_not_overwrite(self, legacy):
        migration.run()
        intros = [n for n in _pool_names() if n.startswith("Intro")]
        assert len(intros) == 2, intros
        contents = {(settings.pool_dir / n).read_bytes() for n in intros}
        assert len(contents) == 2, "one Intro overwrote the other"

    def test_membership_and_order_are_preserved(self, legacy):
        migration.run()
        with db.get_conn() as conn:
            roadtrip = [r["video_id"] for r in db.playlist_items_for(conn, "roadtrip")]
            party = [r["video_id"] for r in db.playlist_items_for(conn, "party")]
        assert roadtrip == ["vI1", "vSAME", "vUP1"]   # seq 1, 28, 36
        assert party == ["vI2", "vUP2", "vSAME"]      # seq 1, 5, 29

    def test_external_rows_are_dropped_not_adopted(self, legacy):
        migration.run()
        with db.get_conn() as conn:
            assert db.get_pool_track(conn, "vEXT") is None
            all_ids = {r["video_id"] for r in db.playlist_items_for(conn, "roadtrip")}
        assert "vEXT" not in all_ids

    def test_m3us_are_rewritten_before_the_old_folders_go(self, legacy):
        migration.run()
        for slug in ("roadtrip", "party"):
            entries = m3u.read_entries(slug)
            assert entries, f"{slug} has no entries"
            for entry in entries:
                assert entry.startswith("../pool/")
                assert (settings.playlists_dir / entry).resolve().exists()

    def test_legacy_folders_and_archives_are_cleaned_up(self, legacy):
        migration.run()
        assert not (settings.music_root / "roadtrip").exists()
        assert not (settings.state_dir / "archives").exists()

    def test_archives_are_merged_into_one(self, legacy):
        migration.run()
        ids = {line.split()[-1] for line in settings.archive_path.read_text().splitlines()}
        assert "vOLD" in ids, "an id only present in a legacy archive was lost"
        assert "vSAME" in ids

    def test_legacy_table_is_renamed_not_dropped(self, legacy):
        migration.run()
        with db.get_conn() as conn:
            names = {
                r["name"]
                for r in conn.execute(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tracks%'"
                )
            }
        assert names == {"tracks_pre_v3"}


class TestUnattendedSafety:
    def test_is_idempotent(self, legacy):
        migration.run()
        first = _pool_names()
        with db.get_conn() as conn:
            counts = {s: len(db.playlist_items_for(conn, s)) for s in ("roadtrip", "party")}

        for _ in range(5):
            assert migration.run()["status"] == "already-complete"

        assert _pool_names() == first
        with db.get_conn() as conn:
            assert {s: len(db.playlist_items_for(conn, s)) for s in ("roadtrip", "party")} == counts

    def test_resumes_from_a_partial_copy_and_repairs_corruption(self, legacy):
        """A run killed mid-copy leaves a truncated file. The next run must
        detect it by content and re-copy, not adopt it."""
        settings.pool_dir.mkdir(parents=True, exist_ok=True)
        corrupt = settings.pool_dir / "Intro [vI1].mp3"
        corrupt.write_bytes(b"TRUNCATED")

        migration.run()

        # Not byte-equality: the file legitimately gains an ID3 ownership
        # stamp after the copy is verified. What matters is that the
        # truncated payload was replaced with the real one.
        data = corrupt.read_bytes()
        assert b"INTRO-A" * 50 in data, "corrupt partial copy was not repaired"
        assert data != b"TRUNCATED"

    def test_adopts_pool_files_when_sources_are_gone(self, legacy):
        """The state a rollback leaves behind. Without adoption this
        produced empty playlists while the audio sat in the pool."""
        migration.run()
        pooled = _pool_names()

        # Roll back to the legacy DB; the old folders are already deleted.
        migration.rollback()
        with db.get_conn() as conn:
            assert db.legacy_tracks_present(conn)

        migration.run()
        assert _pool_names() == pooled
        with db.get_conn() as conn:
            assert len(db.playlist_items_for(conn, "roadtrip")) == 3
            assert len(db.playlist_items_for(conn, "party")) == 3

    def test_survives_a_filesystem_that_forbids_setting_metadata(self, legacy, monkeypatch):
        """Reported on a real TrueNAS deploy: PermissionError on state.db.bak.

        The container could create files but not chmod/utime them, because
        its UID doesn't own the dataset. shutil.copy2 copies the bytes and
        then sets metadata, so the whole migration died on its first write.
        Mode and mtime are cosmetic here and must never abort a migration.
        """
        import shutil as _shutil

        def deny(*args, **kwargs):
            raise PermissionError(1, "Operation not permitted")

        monkeypatch.setattr(_shutil, "copystat", deny)
        monkeypatch.setattr(migration.shutil, "copystat", deny)

        assert migration.run()["status"] == "migrated"
        assert len(_pool_names()) == 5
        ledger = next(settings.state_dir.glob("migration-*"))
        assert (ledger / "state.db.bak").exists()

    def test_fresh_install_is_stamped_and_skipped(self, music_root):
        assert migration.run()["status"] == "nothing-to-migrate"
        assert migration.run()["status"] == "already-complete"

    def test_ledger_records_both_sources_of_a_collapsed_pair(self, legacy):
        import json

        migration.run()
        ledger = next(settings.state_dir.glob("migration-*"))
        moves = json.loads((ledger / "moves.json").read_text())
        same = [m for m in moves if m["video_id"] == "vSAME"][0]
        assert len(same["sources"]) == 2
        assert (ledger / "state.db.bak").exists()


class TestMigrationFailureBlocksSync:
    def test_sync_refuses_while_migration_is_broken(self, music_root):
        from crate import core

        core.set_migration_error(None)
        try:
            core.set_migration_error("disk full")
            with pytest.raises(RuntimeError, match="refusing to sync"):
                core.pull_playlist("http://example/pl")
        finally:
            core.set_migration_error(None)


class TestMigratedTracksAreMatchable:
    """Reported from a real deploy: after migrating, reconcile found nothing
    at all, even for tracks the user demonstrably owned.

    The migration only had filenames to work from, so it wrote pool rows
    with artist and duration NULL. Matching requires both and refuses when
    either is missing -- correctly -- so every migrated track was invisible
    to reconcile forever, and it looked like "no duplicates" rather than
    "cannot tell".
    """

    def test_migration_reads_artist_and_duration_off_the_files(self, music_root):
        from crate import core, tagging
        from crate.downloader import DownloadedTrack

        with db.get_conn() as conn:
            conn.executescript(LEGACY_SCHEMA)
            conn.execute(
                "INSERT INTO playlists (yt_id, slug, title, url, synced, created_at)"
                " VALUES ('y', 'mix', 'Mix', 'u', 0, 't')"
            )

        # A legacy file that carries real tags, as crate's own downloads do.
        from conftest import write_mp3

        legacy = write_mp3(music_root / "mix" / "047 - Espresso.mp3")
        tagging.apply_basic_tags(
            DownloadedTrack(path=legacy, title="Espresso", artist="Sabrina Carpenter",
                            track_number=47, video_id="vESP")
        )
        with db.get_conn() as conn:
            conn.execute(
                "INSERT INTO tracks (slug, video_id, path, added_at, kind, seq)"
                " VALUES ('mix', 'vESP', ?, 't', 'local', 47)",
                (str(legacy),),
            )

        migration.run()

        with db.get_conn() as conn:
            row = db.get_pool_track(conn, "vESP")
        assert row["artist"] == "Sabrina Carpenter", "artist not read off the file"
        assert row["duration_ms"], "duration not read off the file"
        # Nothing left for the backfill to do.
        assert core.backfill_pool_metadata() == 0

    def test_backfill_repairs_rows_already_written_without_metadata(self, music_root, pool_track):
        """The state an install migrated by 0.3.0/0.3.1 is already in."""
        from crate import core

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


class TestMigratedTracksAreOwned:
    """Reported from a real deploy: reconcile found 8 genuine duplicates but
    held every one with "no CRATE_MANAGED marker".

    The migration copied files into the pool without stamping ownership --
    only fresh downloads were marked -- so reconcile could not prove any
    pre-0.3 file was crate's, which is the entire migrated library.
    """

    def test_migration_stamps_ownership(self, music_root):
        from crate import core, tagging

        with db.get_conn() as conn:
            conn.executescript(LEGACY_SCHEMA)
            conn.execute(
                "INSERT INTO playlists (yt_id, slug, title, url, synced, created_at)"
                " VALUES ('y', 'mix', 'Mix', 'u', 0, 't')"
            )
        from conftest import write_mp3

        legacy = write_mp3(music_root / "mix" / "001 - Song.mp3")
        with db.get_conn() as conn:
            conn.execute(
                "INSERT INTO tracks (slug, video_id, path, added_at, kind, seq)"
                " VALUES ('mix', 'vABC', ?, 't', 'local', 1)",
                (str(legacy),),
            )

        migration.run()

        pooled = next(settings.pool_dir.glob("*.mp3"))
        assert tagging.is_crate_managed(pooled), "migrated file has no ownership marker"
        assert tagging.crate_video_id(pooled) == "vABC"
        assert core.backfill_pool_markers() == 0  # nothing left to do

    def test_backfill_stamps_files_migrated_without_a_marker(self, music_root, pool_track):
        """The state 0.3.0-0.3.3 installs are already in."""
        from crate import core, tagging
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
        from crate import core, tagging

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
        from crate import core, tagging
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
