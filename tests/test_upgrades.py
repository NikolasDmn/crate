"""FLAC upgrade picks: matching Maloja plays to pool songs, the queue, and
what the page can do with it."""

from __future__ import annotations

import json
from datetime import date
from pathlib import Path

import httpx
import pytest

from crate import db, maloja, scheduler, upgrades
from crate.config import settings

FIXTURES = Path(__file__).parent / "fixtures"
TODAY = date(2026, 12, 18)


def fixture(name):
    return json.loads((FIXTURES / name).read_text(encoding="utf-8"))


@pytest.fixture
def fake_maloja(monkeypatch):
    """Maloja answers from the fixture files, depending on the time range."""
    monkeypatch.setattr(settings, "maloja_url", "http://maloja.test")
    calls = []

    def get(path, params):
        calls.append((path, dict(params)))
        if path == "/charts/tracks":
            return fixture("maloja_charts_90d.json" if "from" in params else "maloja_charts_all.json")
        if path == "/scrobbles":
            return {"status": "ok", "list": [{"time": 1_700_000_000}]}
        raise AssertionError(path)

    monkeypatch.setattr(maloja, "_get", get)
    return calls


@pytest.fixture
def pool(pool_track):
    pool_track("daftpunk001", "One More Time", "Daft Punk", 320000)
    pool_track("harris00001", "One Kiss", "Calvin Harris", 214000)
    pool_track("yonezu00001", "Lemon", "米津玄師", 255000)
    pool_track("yonezu00002", "春雷", "米津玄師", 240000)
    pool_track("beck0000001", "Loser", "Beck", 235000)


def wants():
    with db.get_conn() as conn:
        return {r["video_id"]: dict(r) for r in conn.execute("SELECT * FROM wants")}


def test_plays_are_matched_by_name_and_japanese_titles_keep_their_text(music_root, fake_maloja, pool):
    result = upgrades.refresh(today=TODAY)
    with db.get_conn() as conn:
        counts = {r["video_id"]: dict(r) for r in conn.execute("SELECT * FROM play_counts")}
    # "(Live)" and another artist's "One More Time" are not this song.
    assert counts["daftpunk001"]["plays_all"] == 47 and counts["daftpunk001"]["plays_90d"] == 9
    # Two spellings of one song add up, and "feat." credits are ignored.
    assert counts["harris00001"]["plays_all"] == 25
    assert counts["yonezu00001"]["plays_all"] == 30
    # A Japanese-only title matches itself and nothing else.
    assert counts["yonezu00002"]["plays_all"] == 12
    assert counts["beck0000001"]["plays_all"] == 3
    assert set(result["new"]) == {"daftpunk001", "harris00001", "yonezu00001", "yonezu00002"}


def test_a_different_duration_is_a_different_song(music_root, fake_maloja, pool_track):
    pool_track("daftpunk001", "One More Time", "Daft Punk", 200000)
    upgrades.refresh(today=TODAY)
    assert wants() == {}


def test_only_songs_over_the_threshold_become_wants_and_refresh_is_repeatable(music_root, fake_maloja, pool):
    upgrades.refresh(today=TODAY)
    assert "beck0000001" not in wants()
    assert wants()["daftpunk001"]["status"] == "candidate"
    again = upgrades.refresh(today=TODAY)
    assert again["new"] == []


def test_songs_the_library_already_has_or_reclaimed_are_left_out(music_root, fake_maloja, pool):
    with db.get_conn() as conn:
        db.upsert_library_fingerprint(
            conn, item_id="jf1", server_path="/m/a.flac", title="Lemon", artist="米津玄師",
            duration_ms=255500, container="flac", fingerprint=b"x", error=None,
        )
        ext = db.upsert_external_track(
            conn, server_item_id="jf2", server_path="/m/b.flac", title="One Kiss",
            artist="Calvin Harris", duration_ms=214000,
        )
        db.set_video_link(conn, "harris00001", ext)
    upgrades.refresh(today=TODAY)
    assert "yonezu00001" not in wants()
    # Reclaimed songs never get a row at all.
    assert "harris00001" not in wants()


def test_picks_rank_by_recent_plays_doubled_plus_all_time(music_root, fake_maloja, pool, monkeypatch):
    monkeypatch.setattr(settings, "upgrades_queue_size", 2)
    upgrades.refresh(today=TODAY)
    view = upgrades.overview(now=1_700_000_000 + 3 * 86400)
    # Lemon 15*2+30=60, One More Time 9*2+47=65, One Kiss 25, 春雷 12.
    assert [p["video_id"] for p in view["picks"]] == ["daftpunk001", "yonezu00001"]
    assert [c["video_id"] for c in view["candidates"]] == ["harris00001", "yonezu00002"]
    top = view["picks"][0]
    assert top["plays_all"] == 47 and top["last_played_days"] == 3 and top["quality"] == "MP3 128k"
    assert top["art"] == "/listen/api/cover/daftpunk001"


def test_not_now_waits_for_half_again_as_many_plays(music_root, fake_maloja, pool):
    upgrades.refresh(today=TODAY)
    upgrades.snooze("daftpunk001")
    row = wants()["daftpunk001"]
    assert row["status"] == "snoozed" and row["snooze_until_plays"] == 71  # ceil(47 * 1.5)
    assert "daftpunk001" not in [p["video_id"] for p in upgrades.overview()["picks"]]
    # Same plays tomorrow: still snoozed.
    upgrades.refresh(today=TODAY)
    assert wants()["daftpunk001"]["status"] == "snoozed"
    # Plays grow past the mark: it comes back.
    with db.get_conn() as conn:
        db.update_want(conn, "daftpunk001", snooze_until_plays=47)
    assert upgrades.refresh(today=TODAY)["new"] == ["daftpunk001"]
    assert wants()["daftpunk001"]["status"] == "candidate"


def test_never_hides_a_song_and_it_can_be_brought_back(music_root, fake_maloja, pool):
    upgrades.refresh(today=TODAY)
    upgrades.ignore("daftpunk001")
    view = upgrades.overview()
    assert [h["video_id"] for h in view["hidden"]] == ["daftpunk001"]
    assert "daftpunk001" not in [p["video_id"] for p in view["picks"] + view["candidates"]]
    # Refreshing never resurrects it.
    upgrades.refresh(today=TODAY)
    assert wants()["daftpunk001"]["status"] == "ignored"
    upgrades.restore("daftpunk001")
    assert upgrades.overview()["picks"][0]["video_id"] == "daftpunk001"
    with pytest.raises(upgrades.UnknownSong):
        upgrades.ignore("nope0000000")


def test_a_removed_pool_song_disappears_from_the_page(music_root, fake_maloja, pool):
    upgrades.refresh(today=TODAY)
    with db.get_conn() as conn:
        conn.execute("DELETE FROM pool_tracks WHERE video_id = 'beck0000001'")
        conn.execute("DELETE FROM pool_tracks WHERE video_id = 'daftpunk001'")
    ids = [p["video_id"] for p in upgrades.overview()["picks"]]
    assert "daftpunk001" not in ids


def test_maloja_down_keeps_the_last_counts(music_root, fake_maloja, pool, monkeypatch):
    upgrades.refresh(today=TODAY)

    def down(path, params):
        raise maloja.MalojaError("down")

    monkeypatch.setattr(maloja, "_get", down)
    with pytest.raises(maloja.MalojaError):
        upgrades.refresh(today=TODAY)
    upgrades.run_daily()  # logs, doesn't raise
    assert upgrades.overview()["picks"]


def test_maloja_client_sends_the_key_and_date_range(monkeypatch):
    monkeypatch.setattr(settings, "maloja_url", "http://maloja.test/")
    monkeypatch.setattr(settings, "maloja_api_key", "k3y")
    seen = {}

    def get(url, params, timeout):
        seen.update(url=url, params=params)
        return httpx.Response(200, json=fixture("maloja_charts_all.json"), request=httpx.Request("GET", url))

    monkeypatch.setattr(httpx, "get", get)
    entries = maloja.track_charts(date(2026, 9, 19))
    assert seen["url"] == "http://maloja.test/apis/mlj_1/charts/tracks"
    assert seen["params"] == {"from": "2026/09/19", "key": "k3y"}
    assert entries[0].title == "One More Time" and entries[0].plays == 47 and entries[0].artists == ["Daft Punk"]


def test_digest_is_sent_once_a_day_and_only_for_new_songs(music_root, fake_maloja, pool, monkeypatch):
    monkeypatch.setattr(settings, "discord_webhook_url", "http://discord.test/hook")
    monkeypatch.setattr(settings, "public_url", "https://crate.test/")
    sent = []
    monkeypatch.setattr(httpx, "post", lambda url, json, timeout: sent.append(json["content"]) or httpx.Response(
        204, request=httpx.Request("POST", url)))
    new = upgrades.refresh(today=TODAY)["new"]
    assert upgrades.digest([], today=TODAY) is False  # nothing new
    assert upgrades.digest(new, today=TODAY) is True
    assert upgrades.digest(new, today=TODAY) is False  # already told today
    text = sent[0]
    assert text.count("\n") == 4 and "One More Time by Daft Punk (47 plays)" in text
    assert "https://crate.test/" in text and "春雷" not in text  # top 3 only
    monkeypatch.setattr(settings, "upgrades_digest", False)
    assert upgrades.digest(new, today=date(2026, 12, 19)) is False


def test_the_daily_job_is_scheduled_only_with_maloja(music_root, monkeypatch):
    monkeypatch.setattr(scheduler, "_scheduler", None)
    sched = scheduler.start()
    try:
        assert sched.get_job("upgrade_picks") is None
    finally:
        scheduler.shutdown()
    monkeypatch.setattr(settings, "maloja_url", "http://maloja.test")
    sched = scheduler.start()
    try:
        assert sched.get_job("upgrade_picks") is not None
    finally:
        scheduler.shutdown()


# --- HTTP ------------------------------------------------------------------------------------


@pytest.fixture
def client(music_root, fake_maloja, pool, monkeypatch):
    from fastapi.testclient import TestClient

    from crate import media
    from crate.api import app

    monkeypatch.setattr(media, "trigger_scan", lambda: None)
    monkeypatch.setattr(scheduler, "start", lambda: None)
    with TestClient(app) as c:
        yield c


def test_the_api_lists_and_decides(client):
    assert client.get("/listen/api/upgrades").json()["picks"] == []
    body = client.post("/listen/api/upgrades/refresh").json()
    assert body["enabled"] and body["can_request"] is False
    assert body["picks"][0]["video_id"] == "daftpunk001"
    after = client.post("/listen/api/upgrades/daftpunk001/snooze").json()
    assert [s["video_id"] for s in after["snoozed"]] == ["daftpunk001"]
    after = client.post("/listen/api/upgrades/daftpunk001/ignore").json()
    assert [s["video_id"] for s in after["hidden"]] == ["daftpunk001"]
    after = client.post("/listen/api/upgrades/daftpunk001/restore").json()
    assert after["hidden"] == [] and after["picks"][0]["video_id"] == "daftpunk001"
    assert client.post("/listen/api/upgrades/nopenopenop/ignore").status_code == 404
    assert client.post("/listen/api/upgrades/bad id/ignore").status_code in (400, 404)


def test_refresh_says_so_when_maloja_is_down(client, monkeypatch):
    def down(path, params):
        raise maloja.MalojaError("Maloja didn't answer")

    monkeypatch.setattr(maloja, "_get", down)
    assert client.post("/listen/api/upgrades/refresh").status_code == 502


def test_the_card_stays_hidden_without_maloja(client, monkeypatch):
    monkeypatch.setattr(settings, "maloja_url", "")
    assert client.get("/listen/api/upgrades").json()["enabled"] is False
