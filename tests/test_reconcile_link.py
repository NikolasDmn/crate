"""A reconciled track must stay reconciled across the next pull."""

from __future__ import annotations

from unittest import mock

import pytest

from crate import core, db, downloader, jellyfin, m3u, reconcile
from crate.config import settings
from crate.downloader import BatchResult, PlaylistEntry, PlaylistInfo


@pytest.fixture
def reconciled(playlist, pool_track, candidate, monkeypatch):
    """v1 reconciled into a library file; the id is in the archive."""
    pool_track(video_id="v1", title="Song", artist="Artist", duration_ms=180000)
    with db.get_conn() as conn:
        db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])
    m3u.regenerate(playlist)
    downloader.add_to_archive("v1")
    cand = candidate(item_id="jf1", title="Song", artist="Artist", duration_ms=180100)
    monkeypatch.setattr(jellyfin, "search_external", lambda *a, **k: [cand])
    plan = reconcile.preview()
    with mock.patch.object(reconcile, "_verify_playlists_resolve", return_value=(True, "ok")):
        reconcile.apply(plan["plan_token"], ["v1"])
    return playlist


def _pull(monkeypatch, entries, downloads):
    monkeypatch.setattr(core, "probe_playlist", lambda url: PlaylistInfo("yt1", "Mix", url))
    monkeypatch.setattr(core, "list_playlist_entries", lambda url: entries)

    def fake_download(url, on_progress=None):
        downloads.append(url)
        return BatchResult(tracks=[], skipped=0, failed=0)

    monkeypatch.setattr(core, "download_new_tracks", fake_download)
    monkeypatch.setattr(jellyfin, "trigger_scan", lambda: None)
    return core.pull_playlist("http://example/pl")


ENTRY = PlaylistEntry(video_id="v1", title="Song", index=1, duration_ms=180000, artist="Artist")


def _items(slug):
    with db.get_conn() as conn:
        return db.playlist_items_for(conn, slug)


def test_reconcile_keeps_the_id_archived_and_links_it(reconciled):
    assert "v1" in downloader._read_archive_ids(settings.archive_path)
    with db.get_conn() as conn:
        assert db.get_video_link(conn, "v1") is not None


def test_pull_after_reconcile_does_not_download_and_stays_external(reconciled, monkeypatch):
    monkeypatch.setattr(jellyfin, "get_item", lambda item_id: {"Id": item_id})
    downloads = []
    _pull(monkeypatch, [ENTRY], downloads)
    assert [i["source"] for i in _items(reconciled)] == ["external"]
    assert "v1" in downloader._read_archive_ids(settings.archive_path)
    with db.get_conn() as conn:
        assert db.get_pool_track(conn, "v1") is None


def test_missing_library_item_drops_link_and_archive_line(reconciled, monkeypatch):
    monkeypatch.setattr(jellyfin, "get_item", lambda item_id: None)
    _pull(monkeypatch, [ENTRY], [])
    with db.get_conn() as conn:
        assert db.get_video_link(conn, "v1") is None
    assert "v1" not in downloader._read_archive_ids(settings.archive_path)


def test_lookup_failure_keeps_link_and_archive_line(reconciled, monkeypatch):
    def boom(item_id):
        raise jellyfin.LookupFailed("down")

    monkeypatch.setattr(jellyfin, "get_item", boom)
    _pull(monkeypatch, [ENTRY], [])
    with db.get_conn() as conn:
        assert db.get_video_link(conn, "v1") is not None
    assert "v1" in downloader._read_archive_ids(settings.archive_path)
    assert [i["source"] for i in _items(reconciled)] == ["external"]


def test_rollback_removes_the_link(playlist, pool_track, candidate, monkeypatch):
    pool_track(video_id="v1", title="Song", artist="Artist", duration_ms=180000)
    with db.get_conn() as conn:
        db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])
    m3u.regenerate(playlist)
    monkeypatch.setattr(jellyfin, "search_external", lambda *a, **k: [candidate()])
    plan = reconcile.preview()
    with mock.patch.object(reconcile, "_verify_playlists_resolve", return_value=(False, "no")):
        reconcile.apply(plan["plan_token"], ["v1"])
    with db.get_conn() as conn:
        assert db.get_video_link(conn, "v1") is None


def test_backfill_links_ids_reclaimed_before_links_existed(reconciled, monkeypatch):
    with db.get_conn() as conn:
        db.delete_video_link(conn, "v1")  # state of an install reconciled by older code
    monkeypatch.setattr(jellyfin, "get_item", lambda item_id: {"Id": item_id})
    assert core.backfill_video_links(reconciled, [ENTRY]) == 1
    assert core.backfill_video_links(reconciled, [ENTRY]) == 0  # idempotent
    downloads = []
    _pull(monkeypatch, [ENTRY], downloads)
    assert [i["source"] for i in _items(reconciled)] == ["external"]


def test_backfill_skips_ambiguous_matches(reconciled):
    with db.get_conn() as conn:
        db.delete_video_link(conn, "v1")
        ext = db.upsert_external_track(conn, server_item_id="jf2", server_path="/m/x.flac",
                                       title="Other", artist="A", duration_ms=180050)
        db.replace_playlist_items(conn, reconciled, _items_for(conn, reconciled, ext))
    assert core.backfill_video_links(reconciled, [ENTRY]) == 0


def _items_for(conn, slug, ext2):
    rows = db.playlist_items_for(conn, slug)
    items = [{"source": "external", "external_id": r["external_id"]} for r in rows]
    items.append({"source": "external", "external_id": ext2})
    return items
