"""Generated playlists: pull_generated and daily.refresh."""

from __future__ import annotations

from crate import core, daily, db, media
from crate.config import settings
from crate.daily import Mix, Pick, Song
from crate.downloader import BatchResult


def _offline(monkeypatch, downloaded=None):
    calls = []
    monkeypatch.setattr(media, "is_configured", lambda: False)
    monkeypatch.setattr(media, "trigger_scan", lambda: None)
    monkeypatch.setattr(core, "_resolve_from_library", lambda entries: {})

    def fake_download(ids, on_progress=None):
        calls.append(list(ids))
        return BatchResult(tracks=[], skipped=0, failed=0)

    monkeypatch.setattr(core, "download_videos", fake_download)
    return calls


def _members(slug):
    with db.get_conn() as conn:
        return [(r["source"], r["video_id"], r["external_id"]) for r in db.playlist_items_for(conn, slug)]


def test_library_and_pooled_songs_become_members_in_order(music_root, pool_track, monkeypatch):
    calls = _offline(monkeypatch)
    pool_track(video_id="v1", title="Old")
    items = [
        core.GeneratedItem("Deep", "A", item_id="jf1", server_path="/lib/deep.flac"),
        core.GeneratedItem("Old", "B", video_id="v1"),
    ]
    result = core.pull_generated("daily-mix-1", "Daily Mix 1 - Rap", items)
    assert result.error is None
    assert calls == [[]]  # v1 is already in the pool: nothing to fetch
    kinds = [m[0] for m in _members("daily-mix-1")]
    assert kinds == ["external", "pool"]
    with db.get_conn() as conn:
        assert db.get_playlist_by_slug(conn, "daily-mix-1").local


def test_a_second_run_replaces_the_list_but_keeps_hand_added_songs(music_root, pool_track, monkeypatch):
    _offline(monkeypatch)
    pool_track(video_id="v1", title="One")
    pool_track(video_id="v2", title="Two")
    pool_track(video_id="mine", title="Mine")
    core.pull_generated("daily-mix-1", "Mix", [core.GeneratedItem("One", video_id="v1")])
    with db.get_conn() as conn:
        conn.execute(
            "INSERT INTO playlist_items (slug, position, source, video_id, added_at, manual)"
            " VALUES ('daily-mix-1', 99, 'pool', 'mine', 't', 1)"
        )
    core.pull_generated("daily-mix-1", "Mix", [core.GeneratedItem("Two", video_id="v2")])
    assert sorted(m[1] for m in _members("daily-mix-1")) == ["mine", "v2"]


def test_new_songs_are_downloaded_only_when_missing(music_root, pool_track, monkeypatch):
    calls = _offline(monkeypatch)
    pool_track(video_id="have", title="Have")
    core.pull_generated(
        "daily-mix-1", "Mix",
        [core.GeneratedItem("Have", video_id="have"), core.GeneratedItem("Fresh", video_id="fresh")],
    )
    assert calls == [["fresh"]]
    assert [m[1] for m in _members("daily-mix-1")] == ["have"]  # fresh failed to download


def test_refresh_drops_old_mixes_and_prunes_only_after_success(music_root, pool_track, monkeypatch):
    _offline(monkeypatch)
    monkeypatch.setattr(settings, "prune_removed", True)
    stale = pool_track(video_id="stale", title="Stale")
    kept = pool_track(video_id="kept", title="Kept")
    core.pull_generated("daily-mix-1", "Mix", [core.GeneratedItem("Stale", video_id="stale")])
    core.pull_generated("daily-mix-2", "Mix 2", [core.GeneratedItem("Stale", video_id="stale")])

    def pick(vid):
        return Pick("new", Song("A", "Kept", duration_ms=1), video_id=vid)

    out = daily.refresh([Mix("daily-mix-1", "Daily Mix 1 - Rap", "Rap", [pick("kept")])])
    assert out["daily-mix-2"] == "removed"
    assert kept.exists() and not stale.exists()


def test_refresh_does_not_prune_when_a_mix_fails(music_root, pool_track, monkeypatch):
    _offline(monkeypatch)
    monkeypatch.setattr(settings, "prune_removed", True)
    orphan = pool_track(video_id="o", title="Orphan")

    def boom(*a, **kw):
        raise RuntimeError("down")

    monkeypatch.setattr(core, "download_videos", boom)
    mix = Mix("daily-mix-1", "Mix", "Rap", [Pick("new", Song("A", "T"), video_id="x")])
    out = daily.refresh([mix])
    assert "down" in out["daily-mix-1"]
    assert orphan.exists()


def test_download_videos_counts_archived_as_skipped(music_root, monkeypatch):
    from crate import downloader

    downloader.add_to_archive("old")

    class FakeYDL:
        def __init__(self, opts):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def extract_info(self, url, download=True):
            return None  # yt-dlp's answer for archived and for failed alike

    monkeypatch.setattr(downloader.yt_dlp, "YoutubeDL", FakeYDL)
    result = downloader.download_videos(["old", "bad"])
    assert (len(result.tracks), result.skipped, result.failed) == (0, 1, 1)
