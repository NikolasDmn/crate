"""What a restart or one bad file in the middle of a download must not lose."""

from __future__ import annotations

from fastapi.testclient import TestClient
from mutagen.easyid3 import EasyID3

from conftest import write_mp3
from crate import api, core, db, downloader, scheduler, tagging
from crate.config import settings
from crate.downloader import BatchResult, DownloadedTrack


def test_jobs_cut_off_by_a_restart_are_closed(music_root, monkeypatch):
    monkeypatch.setattr(api.scheduler, "start", lambda: None)
    monkeypatch.setattr(api.scheduler, "shutdown", lambda: None)
    with db.get_conn() as conn:
        job = db.create_job(conn, url="add:abcdefghijk", slug="mix")
        db.update_job(conn, job, status="running")

    with TestClient(api.app):
        pass

    with db.get_conn() as conn:
        assert db.get_job(conn, job)["status"] == "error"
        # So tapping Add again starts a new job rather than joining a dead one.
        assert db.active_add_job(conn, "mix", "abcdefghijk") is None


def _left_behind(video_id):
    """A finished download whose row was never written."""
    path = write_mp3(settings.pool_dir / f"Song [{video_id}].mp3")
    tags = EasyID3()
    tags["title"], tags["artist"] = "Song", "Artist"
    tags.save(path)
    return path


def test_a_download_with_no_row_is_picked_up_again(music_root):
    path = _left_behind("v1")
    downloader.add_to_archive("v1")
    _left_behind("v2")  # not in the archive: yt-dlp never finished it

    assert core.adopt_unrecorded_downloads() == 1

    with db.get_conn() as conn:
        row = db.get_pool_track(conn, "v1")
        assert (row["path"], row["artist"]) == (str(path), "Artist")
        assert db.get_pool_track(conn, "v2") is None
    assert tagging.is_crate_managed(path)


def test_one_file_that_cannot_be_tagged_does_not_lose_the_batch(music_root, monkeypatch):
    tracks = [
        DownloadedTrack(path=_left_behind(v), title="Song", artist="Artist", track_number=1, video_id=v)
        for v in ("v1", "v2")
    ]
    real = tagging.apply_basic_tags

    def picky(track):
        if track.video_id == "v1":
            raise OSError("broken file")
        real(track)

    monkeypatch.setattr(tagging, "apply_basic_tags", picky)
    monkeypatch.setattr(tagging, "enrich_with_musicbrainz", lambda t: None)

    core.finish_downloads(BatchResult(tracks=tracks, skipped=0, failed=0))

    with db.get_conn() as conn:
        assert {r["video_id"] for r in db.list_pool_tracks(conn)} == {"v1", "v2"}


def test_failed_daily_mixes_are_tried_again_later(music_root, monkeypatch):
    added = []

    class Fake:
        def add_job(self, fn, trigger, **kw):
            added.append((fn, kw["id"]))

    def fail():
        raise scheduler.daily.DailyFailed("nope")

    monkeypatch.setattr(scheduler.settings, "listenbrainz_user", "someone")
    monkeypatch.setattr(scheduler, "_scheduler", Fake())
    monkeypatch.setattr(scheduler.daily, "run", fail)

    scheduler._run_daily()
    assert [i for _, i in added] == ["daily_mixes_retry"]
    added[0][0]()  # the retry fails too: wait for tomorrow
    assert len(added) == 1
