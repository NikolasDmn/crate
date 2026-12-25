"""Get FLAC: MusicBrainz lookup, the Lidarr request, following it, and the
swap. Lidarr and MusicBrainz answer from fakes and fixture JSON."""

from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone
from pathlib import Path

import musicbrainzngs
import pytest

from crate import db, fingerprint, lidarr, media, reconcile, upgrade_requests as ur, upgrades
from crate.config import settings

FIXTURES = Path(__file__).parent / "fixtures"
VID = "daftpunk001"


def mb_fixture(**edit):
    data = json.loads((FIXTURES / "musicbrainz_recordings.json").read_text(encoding="utf-8"))
    return data


@pytest.fixture
def mb(monkeypatch):
    data = mb_fixture()
    monkeypatch.setattr(musicbrainzngs, "search_recordings", lambda **kw: data)
    return data


class FakeLidarr:
    """Just enough of Lidarr, recording what crate asks it to do."""

    def __init__(self):
        self.artists = []
        self.albums = {}  # artist id -> [album]
        self.calls = []
        self.files = 0
        self.queued = False

    def __call__(self, method, path, *, params=None, body=None):
        self.calls.append((method, path, body))
        if (method, path) == ("GET", "/artist"):
            return self.artists
        if path == "/artist/lookup":
            return [{"foreignArtistId": params["term"].removeprefix("lidarr:"), "artistName": "Daft Punk"}]
        if path == "/qualityprofile":
            return [{"id": 1, "name": "Any"}, {"id": 7, "name": "Lossless"}]
        if path == "/metadataprofile":
            return [{"id": 2, "name": "Standard"}]
        if path == "/rootfolder":
            return [{"path": "/music"}]
        if (method, path) == ("POST", "/artist"):
            artist = {**body, "id": 41}
            self.artists.append(artist)
            self.albums[41] = [{"id": 99, "foreignAlbumId": "rg-discovery"}]
            return artist
        if (method, path) == ("GET", "/album"):
            return self.albums.get(params["artistId"], [])
        if path == "/album/monitor" or path == "/command":
            return {}
        if path.startswith("/album/"):
            return {"statistics": {"trackFileCount": self.files}}
        if path == "/queue":
            return {"records": [{"id": 1}] if self.queued else []}
        raise AssertionError((method, path))


@pytest.fixture
def fake(monkeypatch):
    monkeypatch.setattr(settings, "lidarr_url", "http://lidarr.test")
    monkeypatch.setattr(settings, "lidarr_api_key", "k")
    f = FakeLidarr()
    monkeypatch.setattr(lidarr, "_call", f)
    monkeypatch.setattr(ur, "_sleep", lambda s: None)
    return f


@pytest.fixture
def want(music_root, pool_track):
    pool_track(VID, "One More Time", "Daft Punk", 320000)
    with db.get_conn() as conn:
        db.insert_want(conn, VID, 47)
        conn.execute("INSERT INTO play_counts VALUES (?, 47, 9, NULL)", (VID,))


def state():
    with db.get_conn() as conn:
        return db.get_want(conn, VID)


# --- MusicBrainz ------------------------------------------------------------------------------


def test_the_album_is_the_earliest_official_studio_album():
    recording = mb_fixture()["recording-list"][0]
    assert ur.pick_release_group(recording["release-list"]) == {"id": "rg-discovery", "title": "Discovery"}
    assert ur.pick_release_group([]) is None
    only_live = [mb_fixture()["recording-list"][1]["release-list"][0]]
    assert ur.pick_release_group(only_live)["id"] == "rg-alive"  # better than nothing


def test_resolve_picks_the_matching_recording_and_ignores_live_and_covers(mb):
    res = ur.resolve("One More Time", "Daft Punk", 320000)
    assert (res.recording_id, res.artist_id, res.release_group_id) == ("rec-greatest-hits", "artist-dp", "rg-discovery")
    assert res.certain


def test_resolve_is_unsure_without_a_length_to_check(mb):
    for rec in mb["recording-list"]:
        rec.pop("length")
    assert ur.resolve("One More Time", "Daft Punk", 320000).certain is False


def test_resolve_refuses_a_different_duration_or_artist(mb):
    with pytest.raises(ur.NoMatch):
        ur.resolve("One More Time", "Daft Punk", 200000)
    with pytest.raises(ur.NoMatch):
        ur.resolve("One More Time", "Someone Else Entirely", 320000)


def test_resolve_keeps_japanese_titles(monkeypatch):
    rec = {"recording-list": [{"id": "r", "ext:score": "100", "title": "春雷", "length": "240000",
                               "artist-credit": [{"artist": {"id": "a", "name": "米津玄師"}}],
                               "release-list": [{"id": "x", "release-group": {"id": "g", "title": "Bootleg", "primary-type": "Album"}}]}]}
    monkeypatch.setattr(musicbrainzngs, "search_recordings", lambda **kw: rec)
    assert ur.resolve("春雷", "米津玄師", 240000).certain
    with pytest.raises(ur.NoMatch):
        ur.resolve("Lemon", "米津玄師", 240000)


# --- the request --------------------------------------------------------------------------------


def test_get_flac_adds_the_artist_unmonitored_and_searches_only_that_album(want, mb, fake):
    ur.start(VID)
    assert state()["status"] == "requested"
    ur.run(VID)
    added = next(b for m, p, b in fake.calls if (m, p) == ("POST", "/artist"))
    assert added["monitored"] is False and added["addOptions"]["monitor"] == "none"
    assert added["qualityProfileId"] == 7 and added["rootFolderPath"] == "/music"
    assert ("PUT", "/album/monitor", {"albumIds": [99], "monitored": True}) in fake.calls
    assert ("POST", "/command", {"name": "AlbumSearch", "albumIds": [99]}) in fake.calls
    row = state()
    assert row["status"] == "searching" and row["lidarr_album_id"] == 99 and row["lidarr_artist_id"] == 41
    assert row["mbid_recording"] == "rec-greatest-hits" and row["requested_at"]


def test_a_known_artist_is_not_added_again(want, mb, fake):
    fake.artists = [{"id": 5, "foreignArtistId": "artist-dp"}]
    fake.albums[5] = [{"id": 12, "foreignAlbumId": "rg-discovery"}]
    ur.start(VID)
    ur.run(VID)
    assert not any((m, p) == ("POST", "/artist") for m, p, _ in fake.calls)
    assert state()["lidarr_album_id"] == 12


def test_an_unsure_match_waits_for_a_yes(want, mb, fake):
    for rec in mb["recording-list"]:
        rec.pop("length")
    ur.start(VID)
    ur.run(VID)
    assert state()["status"] == "confirm" and "Discovery" in state()["note"]
    assert fake.calls == []  # Lidarr untouched until you say yes
    ur.confirm(VID, True)
    ur.run(VID, confirmed=True)
    assert state()["status"] == "searching"


def test_saying_no_puts_it_back_in_the_list(want, mb, fake):
    for rec in mb["recording-list"]:
        rec.pop("length")
    ur.start(VID)
    ur.run(VID)
    ur.confirm(VID, False)
    assert state()["status"] == "candidate" and state()["mb_release_group_id"] is None


def test_no_musicbrainz_match_is_shown_as_needing_you(want, monkeypatch, fake):
    monkeypatch.setattr(musicbrainzngs, "search_recordings", lambda **kw: {"recording-list": []})
    ur.start(VID)
    ur.run(VID)
    assert state()["status"] == "needs_manual" and "No MusicBrainz match" in state()["note"]


def test_an_album_lidarr_does_not_list_needs_you(want, mb, fake, monkeypatch):
    monkeypatch.setattr(ur, "ALBUM_WAIT_S", 0)
    fake.artists = [{"id": 5, "foreignArtistId": "artist-dp"}]
    ur.start(VID)
    ur.run(VID)
    assert state()["status"] == "needs_manual" and "album not found in Lidarr" in state()["note"]


def test_a_lidarr_error_is_shown_not_raised(want, mb, fake, monkeypatch):
    def broken(*a, **k):
        raise lidarr.LidarrError("Lidarr didn't answer: down")

    monkeypatch.setattr(lidarr, "_call", broken)
    ur.start(VID)
    ur.run(VID)
    assert "Lidarr didn't answer" in state()["note"] and state()["status"] == "needs_manual"


def test_a_missing_quality_profile_says_which_ones_exist(want, mb, fake, monkeypatch):
    monkeypatch.setattr(settings, "lidarr_quality_profile", "FLAC 24")
    ur.start(VID)
    ur.run(VID)
    assert "no qualityprofile named 'FLAC 24'" in state()["note"]


def test_start_is_refused_without_lidarr_or_when_busy(want, monkeypatch, fake):
    monkeypatch.setattr(settings, "lidarr_url", "")
    with pytest.raises(ur.RequestRefused, match="Lidarr isn't set up"):
        ur.start(VID)
    monkeypatch.setattr(settings, "lidarr_url", "http://lidarr.test")
    monkeypatch.setattr(settings, "upgrades_max_requests", 1)
    with db.get_conn() as conn:
        db.insert_want(conn, "other000001", 20)
        db.update_want(conn, "other000001", status="searching")
    with pytest.raises(ur.RequestRefused, match="already running"):
        ur.start(VID)
    monkeypatch.setattr(settings, "upgrades_max_requests", 3)
    ur.start(VID)
    with pytest.raises(ur.RequestRefused, match="already has a request"):
        ur.start(VID)
    with pytest.raises(upgrades.Busy):
        upgrades.ignore(VID)


# --- following it --------------------------------------------------------------------------------


@pytest.fixture
def searching(want, fake):
    with db.get_conn() as conn:
        db.update_want(conn, VID, status="searching", lidarr_album_id=99,
                       requested_at=datetime.now(timezone.utc).isoformat())


def test_a_download_in_the_queue_just_waits(searching, fake):
    fake.queued = True
    ur.poll()
    assert state()["status"] == "searching" and state()["note"] == "Downloading"


def test_nothing_found_after_seven_days_needs_you(searching, fake):
    with db.get_conn() as conn:
        db.update_want(conn, VID, requested_at=(datetime.now(timezone.utc) - timedelta(days=8)).isoformat())
    ur.poll()
    assert state()["status"] == "needs_manual" and "7 days" in state()["note"]


def test_imported_files_trigger_the_swap(searching, fake, monkeypatch):
    fake.files = 12
    steps = []
    monkeypatch.setattr(media, "trigger_scan", lambda: steps.append("scan"))
    monkeypatch.setattr(fingerprint, "index_library", lambda: steps.append("index"))
    monkeypatch.setattr(reconcile, "reconcile_one", lambda vid: steps.append(vid) or ("applied", ""))
    ur.poll()
    assert steps == ["scan", "index", VID] and state()["status"] == "done"


def test_a_held_swap_is_shown_with_the_reason(searching, fake, monkeypatch):
    fake.files = 12
    monkeypatch.setattr(media, "trigger_scan", lambda: None)
    monkeypatch.setattr(fingerprint, "index_library", lambda: None)
    monkeypatch.setattr(reconcile, "reconcile_one", lambda vid: ("held", "the audio match isn't confirmed"))
    ur.poll()
    assert state()["status"] == "needs_manual" and "Reconcile held: the audio" in state()["note"]
    assert upgrades.overview()["requests"][0]["video_id"] == VID


def test_a_library_that_lags_is_waited_for_then_given_up_on(searching, fake, monkeypatch):
    fake.files = 12
    monkeypatch.setattr(media, "trigger_scan", lambda: None)
    monkeypatch.setattr(fingerprint, "index_library", lambda: None)
    monkeypatch.setattr(reconcile, "reconcile_one", lambda vid: ("missing", "not yet"))
    ur.poll()
    assert state()["status"] == "fetched"
    ur.poll()
    assert state()["status"] == "fetched"
    with db.get_conn() as conn:
        conn.execute("UPDATE wants SET updated_at = ? WHERE video_id = ?",
                     ((datetime.now(timezone.utc) - timedelta(days=3)).isoformat(), VID))
    ur.poll()
    assert state()["status"] == "needs_manual" and "never listed" in state()["note"]


def test_a_request_cut_off_by_a_restart_is_not_left_hanging(want, fake):
    with db.get_conn() as conn:
        db.update_want(conn, VID, status="requested")
        conn.execute("UPDATE wants SET updated_at = ? WHERE video_id = ?",
                     ((datetime.now(timezone.utc) - timedelta(minutes=30)).isoformat(), VID))
    ur.poll()
    assert state()["status"] == "needs_manual" and "interrupted" in state()["note"]


def test_a_flac_already_in_the_library_skips_lidarr(want, fake, monkeypatch):
    with db.get_conn() as conn:
        db.upsert_library_fingerprint(
            conn, item_id="jf1", server_path="/m/a.flac", title="One More Time", artist="Daft Punk",
            duration_ms=320100, container="flac", fingerprint=b"x", error=None,
        )
    monkeypatch.setattr(media, "trigger_scan", lambda: None)
    monkeypatch.setattr(fingerprint, "index_library", lambda: None)
    monkeypatch.setattr(reconcile, "reconcile_one", lambda vid: ("applied", ""))
    ur.start(VID)
    ur.run(VID)
    assert state()["status"] == "done" and fake.calls == []


# --- the swap itself ---------------------------------------------------------------------------------


@pytest.fixture
def library(want, candidate, monkeypatch):
    cand = candidate(item_id="jf1", title="One More Time", artist="Daft Punk", duration_ms=320100, container="flac")
    monkeypatch.setattr(media, "search_external", lambda *a, **k: [cand])
    monkeypatch.setattr(reconcile, "_fingerprints_usable", lambda: False)
    return cand


def test_reconcile_one_holds_when_the_audio_is_not_confirmed(library):
    outcome, detail = reconcile.reconcile_one(VID)
    assert outcome == "held" and "isn't confirmed" in detail


def test_reconcile_one_holds_a_lossy_library_copy(library, monkeypatch):
    library.container = "mp3"
    outcome, detail = reconcile.reconcile_one(VID)
    assert outcome == "held" and "not lossless" in detail


def test_reconcile_one_reports_missing_and_gone(want, monkeypatch):
    monkeypatch.setattr(media, "search_external", lambda *a, **k: [])
    monkeypatch.setattr(reconcile, "_fingerprints_usable", lambda: False)
    assert reconcile.reconcile_one(VID)[0] == "missing"
    assert reconcile.reconcile_one("nothere0001")[0] == "gone"


def test_reconcile_one_swaps_only_on_a_clean_fingerprint_match(library, monkeypatch):
    from unittest import mock

    monkeypatch.setattr(reconcile, "_fingerprints_usable", lambda: True)
    monkeypatch.setattr(
        reconcile, "_check_with_fingerprint",
        lambda row, path, match, method, detail: (match, "metadata", "title+artist match; audio agrees (2% bits differ)"),
    )
    path = Path(db_pool_path())
    with mock.patch.object(reconcile, "_verify_playlists_resolve", return_value=(True, "ok")):
        outcome, _ = reconcile.reconcile_one(VID)
    assert outcome == "applied" and not path.exists()


def db_pool_path():
    with db.get_conn() as conn:
        return db.get_pool_track(conn, VID)["path"]


def test_a_failed_swap_is_rolled_back_and_held(library, monkeypatch):
    from unittest import mock

    monkeypatch.setattr(reconcile, "_fingerprints_usable", lambda: True)
    monkeypatch.setattr(
        reconcile, "_check_with_fingerprint",
        lambda row, path, match, method, detail: (match, "metadata", "audio agrees (2% bits differ)"),
    )
    path = Path(db_pool_path())
    with mock.patch.object(reconcile, "_verify_playlists_resolve", return_value=(False, "timed out")):
        outcome, detail = reconcile.reconcile_one(VID)
    assert outcome == "held" and "rolled back" in detail and path.exists()


# --- HTTP ------------------------------------------------------------------------------------------------


@pytest.fixture
def client(want, fake, mb, monkeypatch):
    from fastapi.testclient import TestClient

    from crate import scheduler
    from crate.api import app

    monkeypatch.setattr(media, "trigger_scan", lambda: None)
    monkeypatch.setattr(scheduler, "start", lambda: None)
    monkeypatch.setattr(settings, "maloja_url", "http://maloja.test")
    with TestClient(app) as c:
        yield c


def test_the_api_runs_get_flac_end_to_end(client):
    assert client.get("/listen/api/upgrades").json()["can_request"] is True
    body = client.post(f"/listen/api/upgrades/{VID}/get").json()
    # The background task has run by the time the response is returned.
    assert [r["video_id"] for r in body["requests"]] in ([VID], [])
    after = client.get("/listen/api/upgrades").json()
    req = after["requests"][0]
    assert req["status"] == "searching" and req["album"] == "Discovery"
    assert req["links"]["musicbrainz"].endswith("rec-greatest-hits")
    assert req["links"]["lidarr"] == "http://lidarr.test/album/rg-discovery"
    assert client.post(f"/listen/api/upgrades/{VID}/get").status_code == 409
    assert client.post(f"/listen/api/upgrades/{VID}/ignore").status_code == 409
    assert client.post("/listen/api/upgrades/nopenopenop/get").status_code == 404


def test_the_scheduler_follows_requests_only_with_lidarr(music_root, monkeypatch):
    from crate import scheduler

    monkeypatch.setattr(scheduler, "_scheduler", None)
    sched = scheduler.start()
    try:
        assert sched.get_job("flac_requests") is None
    finally:
        scheduler.shutdown()
    monkeypatch.setattr(settings, "lidarr_url", "http://l")
    monkeypatch.setattr(settings, "lidarr_api_key", "k")
    sched = scheduler.start()
    try:
        assert sched.get_job("flac_requests") is not None
    finally:
        scheduler.shutdown()


# --- swapping without being asked -----------------------------------------------------------------------


def test_auto_swap_swaps_what_reconcile_calls_clean_and_leaves_the_rest(want, pool_track, monkeypatch):
    pool_track("other000001", "Other", "Artist", 200000)
    pool_track("busy0000001", "Busy", "Artist", 200000)
    monkeypatch.setattr(fingerprint, "index_status", lambda: {"state": "idle"})
    with db.get_conn() as conn:
        db.update_want(conn, VID, status="candidate")
        db.insert_want(conn, "busy0000001", 30)
        db.update_want(conn, "busy0000001", status="searching")
    calls = []
    outcomes = {VID: ("applied", ""), "other000001": ("held", "audio match isn't confirmed")}

    def fake(vid):
        calls.append(vid)
        return outcomes[vid]

    monkeypatch.setattr(reconcile, "reconcile_one", fake)
    result = ur.auto_swap(delay_seconds=0)
    assert (result["swapped"], result["held"]) == (1, 1)
    assert [h["title"] for h in result["held_songs"]] == ["Other"]
    assert sorted(calls) == sorted([VID, "other000001"])  # the request in flight is left to its own follow-up
    assert state()["status"] == "done"


def test_auto_swap_waits_for_the_library_index(want, monkeypatch):
    monkeypatch.setattr(fingerprint, "index_status", lambda: {"state": "indexing"})
    monkeypatch.setattr(reconcile, "reconcile_one", lambda vid: pytest.fail("must not run"))
    assert "still running" in ur.auto_swap(delay_seconds=0)["skipped"]


def test_auto_swap_is_scheduled_only_with_fingerprints_and_can_be_turned_off(music_root, monkeypatch):
    from crate import scheduler

    monkeypatch.setattr(scheduler, "_fingerprinting_possible", lambda: True)
    monkeypatch.setattr(scheduler, "_scheduler", None)
    sched = scheduler.start()
    try:
        assert sched.get_job("auto_swap") is not None
    finally:
        scheduler.shutdown()
    monkeypatch.setattr(settings, "auto_swap_enabled", False)
    sched = scheduler.start()
    try:
        assert sched.get_job("auto_swap") is None
    finally:
        scheduler.shutdown()
