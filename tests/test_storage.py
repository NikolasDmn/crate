"""Storage invariants: the pool, membership, and m3u generation.

These assert properties the schema and m3u writer are supposed to guarantee
structurally, so a future refactor that quietly drops a constraint fails
here rather than in production.
"""

from __future__ import annotations

import sqlite3

import pytest

from crate import db, m3u
from crate.config import settings


class TestForeignKeysProtectReferencedFiles:
    def test_cannot_delete_a_pool_track_a_playlist_still_uses(self, playlist, pool_track):
        pool_track(video_id="v1")
        with db.get_conn() as conn:
            db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])

        with pytest.raises(sqlite3.IntegrityError):
            with db.get_conn() as conn:
                db.delete_pool_track(conn, "v1")

    def test_can_delete_once_nothing_references_it(self, playlist, pool_track):
        pool_track(video_id="v1")
        with db.get_conn() as conn:
            db.replace_playlist_items(conn, playlist, [])
            db.delete_pool_track(conn, "v1")
            assert db.get_pool_track(conn, "v1") is None


class TestMembershipShape:
    @pytest.mark.parametrize(
        "source,video_id,external_id",
        [
            ("pool", None, None),      # pool row with nothing to point at
            ("external", "v1", None),  # external row pointing at a pool track
            ("pool", "v1", 1),         # both set
            ("bogus", "v1", None),     # unknown source
        ],
    )
    def test_check_constraint_rejects_malformed_rows(
        self, playlist, pool_track, source, video_id, external_id
    ):
        pool_track(video_id="v1")
        with pytest.raises(sqlite3.IntegrityError):
            with db.get_conn() as conn:
                conn.execute(
                    "INSERT INTO playlist_items (slug, position, source, video_id, external_id, added_at)"
                    " VALUES (?, 0, ?, ?, ?, 't')",
                    (playlist, source, video_id, external_id),
                )

    def test_same_video_may_appear_twice_in_one_playlist(self, playlist, pool_track):
        """The old PK (slug, video_id) silently collapsed this."""
        pool_track(video_id="v1")
        with db.get_conn() as conn:
            db.replace_playlist_items(
                conn,
                playlist,
                [{"source": "pool", "video_id": "v1"}, {"source": "pool", "video_id": "v1"}],
            )
            assert len(db.playlist_items_for(conn, playlist)) == 2

    def test_rewriting_membership_does_not_collide_on_position(self, playlist, pool_track):
        """Reordering is a wholesale replace, never an in-place UPDATE."""
        for i in range(4):
            pool_track(video_id=f"v{i}", title=f"S{i}")
        ids = [f"v{i}" for i in range(4)]
        with db.get_conn() as conn:
            db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": v} for v in ids])
            db.replace_playlist_items(
                conn, playlist, [{"source": "pool", "video_id": v} for v in reversed(ids)]
            )
            got = [r["video_id"] for r in db.playlist_items_for(conn, playlist)]
        assert got == list(reversed(ids))

    def test_one_pool_file_serves_many_playlists(self, music_root, pool_track):
        pool_track(video_id="shared")
        with db.get_conn() as conn:
            for slug in ("a", "b", "c"):
                conn.execute(
                    "INSERT INTO playlists (yt_id, slug, title, url, synced, created_at)"
                    " VALUES (?, ?, ?, 'u', 0, 't')",
                    (slug, slug, slug),
                )
                db.replace_playlist_items(conn, slug, [{"source": "pool", "video_id": "shared"}])
            assert sorted(db.playlists_referencing_video(conn, "shared")) == ["a", "b", "c"]


class TestM3uGeneration:
    def test_external_entries_survive_when_unstattable(self, playlist, pool_track):
        """crate cannot see the user's library at all. An earlier version
        dropped rows whose path didn't exist, which would have silently
        deleted every external entry from every playlist."""
        pool_track(video_id="v1", title="Local")
        external_path = "/media/music/Someone/(2020) Album/01 - Remote.flac"
        with db.get_conn() as conn:
            ext = db.upsert_external_track(
                conn, server_item_id="jf1", server_path=external_path,
                title="Remote", artist="Someone", duration_ms=1000,
            )
            db.replace_playlist_items(
                conn, playlist,
                [{"source": "pool", "video_id": "v1"}, {"source": "external", "external_id": ext}],
            )

        m3u.regenerate(playlist)
        entries = m3u.read_entries(playlist)
        assert external_path in entries, "external entry was dropped"
        assert len(entries) == 2

    def test_pool_entries_are_relative_and_externals_verbatim(self, playlist, pool_track):
        pool_track(video_id="v1", title="Local")
        with db.get_conn() as conn:
            ext = db.upsert_external_track(
                conn, server_item_id="jf1",
                server_path="/media/music/A/B.flac", title="B", artist="A", duration_ms=1,
            )
            db.replace_playlist_items(
                conn, playlist,
                [{"source": "pool", "video_id": "v1"}, {"source": "external", "external_id": ext}],
            )
        m3u.regenerate(playlist)
        pool_line, ext_line = m3u.read_entries(playlist)
        assert pool_line.startswith("../pool/"), pool_line
        assert ext_line == "/media/music/A/B.flac"

    def test_order_is_preserved(self, playlist, pool_track):
        for i in range(5):
            pool_track(video_id=f"v{i}", title=f"Track{i}")
        with db.get_conn() as conn:
            db.replace_playlist_items(
                conn, playlist, [{"source": "pool", "video_id": f"v{i}"} for i in (3, 1, 4, 0, 2)]
            )
        m3u.regenerate(playlist)
        assert [e.split("[")[1][:2] for e in m3u.read_entries(playlist)] == ["v3", "v1", "v4", "v0", "v2"]


class TestOrphanCollection:
    def test_shared_file_survives_removing_one_playlist(self, music_root, pool_track):
        from crate import core

        pool_track(video_id="shared")
        with db.get_conn() as conn:
            for slug in ("keep", "drop"):
                conn.execute(
                    "INSERT INTO playlists (yt_id, slug, title, url, synced, created_at)"
                    " VALUES (?, ?, ?, 'u', 0, 't')",
                    (slug, slug, slug),
                )
                db.replace_playlist_items(conn, slug, [{"source": "pool", "video_id": "shared"}])

        removed = core.remove_playlist("drop", purge=True)
        assert removed == 0
        assert list(settings.pool_dir.glob("*.mp3")), "shared pool file was deleted"

    def test_orphan_is_collected_only_when_nothing_references_it(self, playlist, pool_track):
        from crate import core

        path = pool_track(video_id="v1")
        with db.get_conn() as conn:
            db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])

        assert core._gc_orphan_pool_tracks() == 0
        assert path.exists()

        with db.get_conn() as conn:
            db.replace_playlist_items(conn, playlist, [])
        assert core._gc_orphan_pool_tracks() == 1
        assert not path.exists()
