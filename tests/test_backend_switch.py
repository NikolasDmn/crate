"""Pointing crate at a different media server.

An external_tracks row is a pointer into someone else's library -- a server
item id and a path that mean nothing anywhere but the server that reported
them. After a switch they all still look valid in the database and all point
at the wrong server, which is the kind of silent staleness that is only
noticed once something acts on it.
"""

from __future__ import annotations

import pytest

from crate import core, db, m3u, mediaserver


@pytest.fixture
def external_row(music_root):
    with db.get_conn() as conn:
        return db.upsert_external_track(
            conn,
            server_item_id="jf-1",
            server_path="/media/music/Artist/Song.flac",
            title="Song",
            artist="Artist",
            duration_ms=180000,
        )


def set_backend(monkeypatch, name):
    monkeypatch.setattr(mediaserver, "active_name", lambda: name)


def missing(external_id):
    with db.get_conn() as conn:
        return db.get_external_track(conn, external_id)["missing_since"]


class TestDetection:
    def test_first_run_is_not_a_switch(self, external_row, monkeypatch):
        set_backend(monkeypatch, "jellyfin")
        assert core.note_backend_switch() is False
        assert missing(external_row) is None

    def test_same_backend_is_not_a_switch(self, external_row, monkeypatch):
        set_backend(monkeypatch, "jellyfin")
        core.note_backend_switch()
        assert core.note_backend_switch() is False
        assert missing(external_row) is None

    def test_changing_backend_is_a_switch(self, external_row, monkeypatch):
        set_backend(monkeypatch, "jellyfin")
        core.note_backend_switch()
        set_backend(monkeypatch, "navidrome")
        assert core.note_backend_switch() is True

    def test_configuring_a_server_for_the_first_time_is_not_a_switch(
        self, external_row, monkeypatch
    ):
        """There was nothing being resolved before, so nothing is stale."""
        set_backend(monkeypatch, "none")
        core.note_backend_switch()
        set_backend(monkeypatch, "jellyfin")
        assert core.note_backend_switch() is False
        assert missing(external_row) is None

    def test_removing_the_server_is_not_a_switch(self, external_row, monkeypatch):
        set_backend(monkeypatch, "jellyfin")
        core.note_backend_switch()
        set_backend(monkeypatch, "none")
        assert core.note_backend_switch() is False
        assert missing(external_row) is None


class TestStaleReferencesAreFlagged:
    def test_a_switch_flags_every_external_row(self, external_row, monkeypatch):
        set_backend(monkeypatch, "jellyfin")
        core.note_backend_switch()
        set_backend(monkeypatch, "navidrome")
        core.note_backend_switch()

        assert missing(external_row) is not None

    def test_nothing_is_deleted(self, playlist, external_row, monkeypatch):
        """Flagged, not dropped: a stale pointer is still the record of a
        track the user owns."""
        with db.get_conn() as conn:
            db.replace_playlist_items(
                conn, playlist, [{"source": "external", "external_id": external_row}]
            )
        set_backend(monkeypatch, "jellyfin")
        core.note_backend_switch()
        set_backend(monkeypatch, "navidrome")
        core.note_backend_switch()

        with db.get_conn() as conn:
            assert db.get_external_track(conn, external_row) is not None
            assert len(db.playlist_items_for(conn, playlist)) == 1


class TestReresolution:
    def test_a_flagged_row_is_repointed_at_the_new_server(
        self, external_row, fake_server, candidate
    ):
        with db.get_conn() as conn:
            db.mark_external_missing(conn, external_row)

        fake_server.search = lambda *a, **k: [
            candidate(
                item_id="nd-9",
                server_path="/music/Artist/Song.flac",
                title="Song",
                artist="Artist",
                duration_ms=180000,
            )
        ]

        assert core.reresolve_missing_external() == 1

        with db.get_conn() as conn:
            row = db.get_external_track(conn, external_row)
        assert row["server_item_id"] == "nd-9"
        assert row["server_path"] == "/music/Artist/Song.flac"
        assert row["missing_since"] is None

    def test_the_row_id_is_preserved_so_playlists_survive(
        self, playlist, external_row, fake_server, candidate
    ):
        """Repointing in place, not re-inserting: playlist_items reference
        this row by id, and replacing it would orphan every entry using it."""
        with db.get_conn() as conn:
            db.replace_playlist_items(
                conn, playlist, [{"source": "external", "external_id": external_row}]
            )
            db.mark_external_missing(conn, external_row)

        fake_server.search = lambda *a, **k: [
            candidate(item_id="nd-9", title="Song", artist="Artist", duration_ms=180000)
        ]
        core.reresolve_missing_external()

        with db.get_conn() as conn:
            rows = db.playlist_items_for(conn, playlist)
        assert [r["external_id"] for r in rows] == [external_row]

    def test_an_unmatched_row_stays_flagged_rather_than_disappearing(
        self, external_row, fake_server
    ):
        with db.get_conn() as conn:
            db.mark_external_missing(conn, external_row)
        fake_server.search = lambda *a, **k: []

        assert core.reresolve_missing_external() == 0
        assert missing(external_row) is not None

    def test_a_lookup_failure_leaves_the_row_alone(self, external_row, fake_server):
        """Unknown is not absent -- the same rule everywhere else."""
        with db.get_conn() as conn:
            db.mark_external_missing(conn, external_row)
        fake_server.search = lambda *a, **k: (_ for _ in ()).throw(
            mediaserver.LookupFailed("server down")
        )

        assert core.reresolve_missing_external() == 0
        with db.get_conn() as conn:
            assert db.get_external_track(conn, external_row)["server_item_id"] == "jf-1"

    def test_rows_that_are_fine_are_left_alone(self, external_row, fake_server, candidate):
        fake_server.search = lambda *a, **k: [candidate(item_id="nd-9")]
        assert core.reresolve_missing_external() == 0


class TestPlaylistNameIsStated:
    """reconcile finds a playlist by name before it will delete anything, so
    the name is declared rather than left to each server's convention."""

    def test_the_m3u_declares_the_playlist_name(self, playlist, pool_track):
        pool_track(video_id="v1")
        with db.get_conn() as conn:
            db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])

        path = m3u.regenerate(playlist)
        lines = path.read_text().splitlines()

        assert lines[0] == "#EXTM3U"
        assert lines[1] == f"#PLAYLIST:{playlist}"

    def test_the_declared_name_matches_the_filename(self, playlist, pool_track):
        """Servers were already naming these after the file, so stating it
        should not rename anything that exists."""
        pool_track(video_id="v1")
        with db.get_conn() as conn:
            db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])

        path = m3u.regenerate(playlist)
        declared = [
            line[len("#PLAYLIST:"):]
            for line in path.read_text().splitlines()
            if line.startswith("#PLAYLIST:")
        ]
        assert declared == [path.stem]

    def test_directives_are_not_mistaken_for_entries(self, playlist, pool_track):
        pool_track(video_id="v1")
        with db.get_conn() as conn:
            db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])
        m3u.regenerate(playlist)

        assert len(m3u.read_entries(playlist)) == 1
