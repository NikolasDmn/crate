from __future__ import annotations

import pytest

from crate import db, health, scheduler
from crate.config import settings


@pytest.fixture
def sent(monkeypatch, music_root):
    monkeypatch.setattr(settings, "discord_webhook_url", "https://discord.invalid/hook")
    db.init_db()
    messages = []

    class Ok:
        def raise_for_status(self):
            pass

    def post(url, json, timeout):
        messages.append(json["content"])
        return Ok()

    monkeypatch.setattr(health.httpx, "post", post)
    return messages


def test_one_alert_when_a_job_starts_failing_then_daily(sent):
    health.record("daily", True, now=1000)
    health.record("daily", False, "boom", now=2000)
    health.record("daily", False, "boom", now=3000)
    assert sent == ["crate: Daily mixes failed. boom"]
    health.record("daily", False, "boom", now=2000 + health.REPEAT_SECONDS)
    assert len(sent) == 2
    health.record("daily", True, now=200000)
    health.record("daily", False, "again", now=200001)
    assert len(sent) == 3


def test_no_keys_in_what_is_kept_or_sent(sent):
    health.record("upgrades", False, "GET http://maloja/x?key=hunter2 failed")
    assert "hunter2" not in sent[0]
    assert "hunter2" not in health.overview()["jobs"][0]["detail"]


def test_held_songs_are_listed(sent):
    held = [{"title": "A", "artist": "B", "reason": "not lossless"}]
    health.record("swap", True, "0 swapped, 1 held", held=held)
    assert health.overview()["held"] == held


def test_a_playlist_that_failed_last_keeps_sync_red(sent):
    with db.get_conn() as conn:
        for slug, error in (("bad", "gone"), ("good", None)):
            db.upsert_playlist(conn, yt_id=slug, slug=slug, title=slug, url="u")
            db.set_synced(conn, slug, True)
            db.finish_run(conn, db.start_run(conn, slug), error=error)
    scheduler._record_sync()
    assert sent == ["crate: Playlist sync failed. 1 synced playlist couldn't sync."]
