"""Ways a sync could silently drop or duplicate a playlist's songs."""

from __future__ import annotations

import httpx
import pytest

from crate import core, db, downloader, m3u, media
from crate.config import settings
from crate.downloader import BatchResult, PlaylistEntry, PlaylistInfo

from test_native_playlists import jf  # noqa: F401  (fixture)

ENTRY = PlaylistEntry(video_id="v1", title="Song", index=1, duration_ms=180000, artist="Artist")


def _items(slug="mix"):
    with db.get_conn() as conn:
        return db.playlist_items_for(conn, slug)


@pytest.fixture
def source(music_root, monkeypatch, candidate):
    """A one-song YouTube playlist whose song is already in the library."""
    # 2.5 s longer than the video: close enough to match, too far for the
    # older backfill_video_links to re-link it afterwards.
    state = {"downloaded": [], "cand": candidate(duration_ms=182500)}
    monkeypatch.setattr(settings, "dedupe_enabled", True)
    monkeypatch.setattr(settings, "external_library_ids", "lib1")
    monkeypatch.setattr(media, "search_external", lambda *a, **k: [state["cand"]] if state["cand"] else [])
    monkeypatch.setattr(media, "get_track", lambda item_id: {"id": item_id} if state["cand"] else None)
    monkeypatch.setattr(media, "trigger_scan", lambda: None)
    monkeypatch.setattr(core, "probe_playlist", lambda url: PlaylistInfo("yt1", "Mix", url))
    monkeypatch.setattr(core, "list_playlist_entries", lambda url: [ENTRY])

    def download(url, on_progress=None):
        if "v1" not in downloader._read_archive_ids(settings.archive_path):
            state["downloaded"].append("v1")
        return BatchResult(tracks=[], skipped=0, failed=0)

    monkeypatch.setattr(core, "download_new_tracks", download)
    return state


def test_a_library_song_stays_when_the_server_cannot_be_searched(source, monkeypatch):
    core.pull_playlist("http://example/pl")
    assert [r["source"] for r in _items()] == ["external"]

    def down(*a, **k):
        raise media.LookupFailed("down")

    monkeypatch.setattr(media, "search_external", down)
    monkeypatch.setattr(media, "get_track", down)
    core.pull_playlist("http://example/pl")

    assert [r["source"] for r in _items()] == ["external"]


def test_a_library_song_that_is_deleted_gets_downloaded(source):
    core.pull_playlist("http://example/pl")
    source["cand"] = None  # removed from the library

    core.pull_playlist("http://example/pl")

    assert source["downloaded"] == ["v1"]


def test_membership_is_written_before_a_prune_can_run(source, monkeypatch):
    """Another playlist's prune must not see a fresh download as unused."""
    held = []
    real = core._sync_membership

    def spy(*args):
        held.append(downloader.pool_lock().locked())
        return real(*args)

    monkeypatch.setattr(core, "_sync_membership", spy)
    core.pull_playlist("http://example/pl")
    assert held == [True]


def test_a_song_leaves_only_after_two_readings_miss_it(playlist, pool_track):
    entries = [PlaylistEntry(video_id=f"v{n}", title=f"Song {n}", index=n) for n in (1, 2, 3)]
    for e in entries:
        pool_track(video_id=e.video_id, title=e.title)
    core._sync_membership("mix", entries)
    assert [r["video_id"] for r in _items()] == ["v1", "v2", "v3"]

    core._sync_membership("mix", [entries[0], entries[2]])
    assert [r["video_id"] for r in _items()] == ["v1", "v2", "v3"]  # once proves nothing
    core._sync_membership("mix", entries)
    core._sync_membership("mix", [entries[0], entries[2]])
    assert [r["video_id"] for r in _items()] == ["v1", "v2", "v3"]  # it came back in between
    core._sync_membership("mix", [entries[0], entries[2]])
    assert [r["video_id"] for r in _items()] == ["v1", "v3"]


def test_a_song_that_moves_to_a_library_copy_is_not_kept_twice(playlist, pool_track):
    pool_track(video_id="v1")
    core._sync_membership("mix", [ENTRY])
    with db.get_conn() as conn:
        ext = db.upsert_external_track(conn, server_item_id="i1", server_path="/m/a.flac", title="Song", artist="Artist", duration_ms=1)
        db.set_video_link(conn, "v1", ext)
        conn.execute("UPDATE playlist_items SET source = 'external', video_id = NULL, external_id = ?", (ext,))
    core._sync_membership("mix", [ENTRY])
    assert [r["source"] for r in _items()] == ["pool"]


def test_a_hand_added_song_the_source_also_lists_stays_hand_added(playlist, pool_track):
    pool_track(video_id="v1")
    with db.get_conn() as conn:
        db.append_playlist_item(conn, "mix", {"source": "pool", "video_id": "v1"})

    core._sync_membership("mix", [ENTRY])  # the source lists it
    for _ in range(3):
        core._sync_membership("mix", [])  # and later drops it

    assert [r["video_id"] for r in _items()] == ["v1"]


def test_a_generated_playlist_keeps_it_hand_added_too(music_root, pool_track, monkeypatch):
    monkeypatch.setattr(media, "trigger_scan", lambda: None)
    pool_track(video_id="v1")
    listed = [core.GeneratedItem(title="Song", artist="Artist", video_id="v1")]
    core.pull_generated("daily-mix-1", "Daily Mix 1", [])
    with db.get_conn() as conn:
        db.append_playlist_item(conn, "daily-mix-1", {"source": "pool", "video_id": "v1"})

    core.pull_generated("daily-mix-1", "Daily Mix 1", listed)
    core.pull_generated("daily-mix-1", "Daily Mix 1", [])

    assert [r["video_id"] for r in _items("daily-mix-1")] == ["v1"]


def test_a_jellyfin_hiccup_does_not_make_a_second_playlist(jf, playlist, pool_track, monkeypatch):
    song = pool_track(video_id="a", title="Mine")
    jf.songs["s1"] = f"/media/pool/{song.name}"
    with db.get_conn() as conn:
        db.replace_playlist_items(conn, "mix", [{"source": "pool", "video_id": "a"}])
    m3u.regenerate("mix")

    real = jf.handler
    status = {"code": 503}

    def flaky(request):
        if request.method == "GET" and request.url.path.startswith("/Playlists/"):
            return httpx.Response(status["code"])
        return real(request)

    jf.handler = flaky
    m3u.regenerate("mix")
    assert jf.created == 1

    status["code"] = 404  # really deleted on the server: make it again
    m3u.regenerate("mix")
    assert jf.created == 2


def test_a_playlist_removed_while_it_is_filled_stays_removed(source, monkeypatch):
    def removed_meanwhile(url, on_progress=None):
        core.remove_playlist("mix")
        return BatchResult(tracks=[], skipped=0, failed=0)

    monkeypatch.setattr(core, "download_new_tracks", removed_meanwhile)
    result = core.pull_playlist("http://example/pl")

    assert "removed" in result.error
    assert _items() == []
    assert not settings.m3u_path("mix").exists()
