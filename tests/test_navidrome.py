"""The Navidrome adapter's half of the contract.

Everything here is translation: does crate ask Subsonic the right question,
and does it turn the answer into a Candidate that core can trust. The
decisions those candidates feed into are tested elsewhere, against the port.
"""

from __future__ import annotations

import hashlib

import httpx
import pytest

from crate.config import settings
from crate.mediaserver import LookupFailed
from crate.mediaserver.navidrome import NavidromeServer

PASSWORD = "hunter2"


def subsonic(status="ok", **payload):
    """A Subsonic envelope. Note the HTTP status is 200 either way -- that is
    the point of the failure tests below."""
    return {"subsonic-response": {"status": status, "version": "1.16.1", **payload}}


def song(**overrides):
    base = {
        "id": "nd-1",
        "path": "/music/Artist/Album/01 - Song.flac",
        "title": "Song",
        "artist": "Artist",
        "duration": 180,
        "suffix": "FLAC",
    }
    base.update(overrides)
    return base


@pytest.fixture
def navidrome(monkeypatch):
    monkeypatch.setattr(settings, "navidrome_url", "http://nd.example/")
    monkeypatch.setattr(settings, "navidrome_username", "crate")
    monkeypatch.setattr(settings, "navidrome_password", PASSWORD)
    monkeypatch.setattr(settings, "external_library_ids", "1,2")
    return NavidromeServer()


class TestAuth:
    def test_token_is_salted_md5_of_the_password(self, navidrome, mock_http):
        seen = []

        def handler(request):
            seen.append(request.url.params)
            return httpx.Response(200, json=subsonic(searchResult3={"song": []}))

        mock_http(handler)
        navidrome.search_external("Song")

        params = seen[0]
        assert params["u"] == "crate"
        assert params["c"] == "crate"
        assert params["f"] == "json"
        assert params["v"]
        salt = params["s"]
        assert params["t"] == hashlib.md5((PASSWORD + salt).encode()).hexdigest()

    def test_the_password_never_crosses_the_wire(self, navidrome, mock_http):
        seen = []

        def handler(request):
            seen.append(str(request.url))
            return httpx.Response(200, json=subsonic(searchResult3={"song": []}))

        mock_http(handler)
        navidrome.search_external("Song")

        assert PASSWORD not in seen[0]

    def test_the_salt_changes_between_requests(self, navidrome, mock_http):
        salts = []

        def handler(request):
            salts.append(request.url.params["s"])
            return httpx.Response(200, json=subsonic(searchResult3={"song": []}))

        mock_http(handler)
        navidrome.search_external("A")
        navidrome.search_external("B")

        assert salts[0] != salts[1]


class TestSearchIsScoped:
    """Rule 1. crate's pool is a separate Navidrome library, and the search
    must be confined server-side to the user's own -- not filtered afterwards.
    """

    def test_every_configured_library_is_named_on_the_query(self, navidrome, mock_http):
        seen = []

        def handler(request):
            seen.append(request.url.params.get_list("musicFolderId"))
            return httpx.Response(200, json=subsonic(searchResult3={"song": []}))

        mock_http(handler)
        navidrome.search_external("Song")

        assert seen == [["1", "2"]]

    def test_no_allowlist_means_no_search_at_all(self, navidrome, monkeypatch):
        monkeypatch.setattr(settings, "external_library_ids", "")
        assert not navidrome.match_capable()
        with pytest.raises(LookupFailed):
            navidrome.search_external("Song")

    def test_only_songs_are_requested(self, navidrome, mock_http):
        seen = []

        def handler(request):
            seen.append(dict(request.url.params))
            return httpx.Response(200, json=subsonic(searchResult3={"song": []}))

        mock_http(handler)
        navidrome.search_external("Song", limit=5)

        assert seen[0]["albumCount"] == "0"
        assert seen[0]["artistCount"] == "0"
        assert seen[0]["songCount"] == "5"
        assert seen[0]["query"] == "Song"


class TestUnknownIsNeverAMatch:
    """Rule 3, in Navidrome's dialect. Subsonic answers HTTP 200 even when it
    refuses the request, so the envelope has to be read -- otherwise a
    rejected lookup is indistinguishable from one that found nothing, which
    is the failure that hid a broken dedupe for all of v0.2.2.
    """

    def test_a_failed_envelope_raises_despite_http_200(self, navidrome, mock_http):
        mock_http(
            lambda r: httpx.Response(
                200,
                json=subsonic(
                    status="failed",
                    error={"code": 40, "message": "Wrong username or password"},
                ),
            )
        )
        with pytest.raises(LookupFailed, match="Wrong username or password"):
            navidrome.search_external("Song")

    def test_http_error_raises(self, navidrome, mock_http):
        mock_http(lambda r: httpx.Response(500, text="boom"))
        with pytest.raises(LookupFailed):
            navidrome.search_external("Song")

    def test_malformed_json_raises(self, navidrome, mock_http):
        mock_http(lambda r: httpx.Response(200, text="<html>nope"))
        with pytest.raises(LookupFailed):
            navidrome.search_external("Song")

    def test_timeout_raises(self, navidrome, mock_http):
        def handler(request):
            raise httpx.ConnectTimeout("timed out")

        mock_http(handler)
        with pytest.raises(LookupFailed):
            navidrome.search_external("Song")

    def test_an_empty_result_is_a_successful_answer(self, navidrome, mock_http):
        mock_http(lambda r: httpx.Response(200, json=subsonic(searchResult3={"song": []})))
        assert navidrome.search_external("Song") == []

    def test_a_missing_result_block_is_also_an_answer(self, navidrome, mock_http):
        mock_http(lambda r: httpx.Response(200, json=subsonic()))
        assert navidrome.search_external("Song") == []


class TestFakePathsAreRefused:
    """Rule 2. Navidrome synthesises `AlbumArtist/Album/NN - Title.suffix`
    from tags unless the player has Report Real Path enabled. That path
    resolves to nothing, so an m3u entry built from it would be a track that
    silently vanishes -- and for reconcile, a file deleted in exchange for a
    replacement that was never there.
    """

    def test_a_relative_path_candidate_is_dropped(self, navidrome, mock_http):
        mock_http(
            lambda r: httpx.Response(
                200,
                json=subsonic(
                    searchResult3={"song": [song(path="Artist/Album/01 - Song.flac")]}
                ),
            )
        )
        assert navidrome.search_external("Song") == []

    def test_a_real_path_candidate_is_kept(self, navidrome, mock_http):
        mock_http(
            lambda r: httpx.Response(200, json=subsonic(searchResult3={"song": [song()]}))
        )
        assert len(navidrome.search_external("Song")) == 1

    def test_a_song_with_no_path_is_dropped(self, navidrome, mock_http):
        payload = song()
        del payload["path"]
        mock_http(
            lambda r: httpx.Response(200, json=subsonic(searchResult3={"song": [payload]}))
        )
        assert navidrome.search_external("Song") == []


class TestCandidateTranslation:
    def test_fields_map_onto_the_shared_shape(self, navidrome, mock_http):
        mock_http(
            lambda r: httpx.Response(200, json=subsonic(searchResult3={"song": [song()]}))
        )
        cand = navidrome.search_external("Song")[0]

        assert cand.item_id == "nd-1"
        assert cand.server_path == "/music/Artist/Album/01 - Song.flac"
        assert cand.title == "Song"
        assert cand.artist == "Artist"
        assert cand.container == "flac"

    def test_seconds_become_milliseconds(self, navidrome, mock_http):
        mock_http(
            lambda r: httpx.Response(
                200, json=subsonic(searchResult3={"song": [song(duration=175)]})
            )
        )
        assert navidrome.search_external("Song")[0].duration_ms == 175000

    def test_a_missing_duration_stays_unknown(self, navidrome, mock_http):
        """Rather than becoming zero -- matching refuses on an unknown
        duration, and that refusal is load-bearing."""
        payload = song()
        del payload["duration"]
        mock_http(
            lambda r: httpx.Response(200, json=subsonic(searchResult3={"song": [payload]}))
        )
        assert navidrome.search_external("Song")[0].duration_ms is None


class TestDurationPrecisionIsDeclared:
    def test_navidrome_reports_whole_seconds(self, navidrome):
        assert navidrome.duration_precision_ms == 1000

    def test_core_tolerances_are_tightened_not_loosened(self, navidrome):
        """Subsonic truncates, so a reported gap understates the real one by
        up to a second. Tightening keeps the bound honest."""
        assert navidrome.effective_tolerance_ms(3000) == 2000
        assert navidrome.effective_tolerance_ms(2000) == 1000


class TestPlaylistVerification:
    def test_playlist_is_found_by_name(self, navidrome, mock_http):
        mock_http(
            lambda r: httpx.Response(
                200,
                json=subsonic(
                    playlists={
                        "playlist": [
                            {"id": "pl-1", "name": "roadtrip"},
                            {"id": "pl-2", "name": "other"},
                        ]
                    }
                ),
            )
        )
        assert navidrome.find_playlist_for_slug("roadtrip") == "pl-1"
        assert navidrome.find_playlist_for_slug("missing") is None

    def test_playlist_entries_are_returned_in_order(self, navidrome, mock_http):
        mock_http(
            lambda r: httpx.Response(
                200,
                json=subsonic(
                    playlist={"entry": [{"id": "a"}, {"id": "b"}, {"no": "id"}]}
                ),
            )
        )
        assert navidrome.playlist_item_ids("pl-1") == ["a", "b"]

    def test_an_unindexed_playlist_is_not_a_failure(self, navidrome, mock_http):
        """'Not there yet' and 'could not ask' must stay distinguishable:
        reconcile polls on the first and rolls back on neither."""
        mock_http(lambda r: httpx.Response(200, json=subsonic(playlists={})))
        assert navidrome.find_playlist_for_slug("roadtrip") is None


class TestScanIsBestEffort:
    def test_a_failed_scan_does_not_raise(self, navidrome, mock_http):
        mock_http(lambda r: httpx.Response(500, text="boom"))
        assert navidrome.trigger_scan() is None

    def test_an_unconfigured_scan_does_not_raise(self, monkeypatch):
        monkeypatch.setattr(settings, "navidrome_url", "")
        assert NavidromeServer().trigger_scan() is None

    def test_the_scan_endpoint_is_hit(self, navidrome, mock_http):
        seen = []

        def handler(request):
            seen.append(request.url.path)
            return httpx.Response(200, json=subsonic())

        mock_http(handler)
        navidrome.trigger_scan()

        assert seen == ["/rest/startScan.view"]


class TestCapabilityTiers:
    def test_scanning_needs_no_allowlist(self, navidrome, monkeypatch):
        monkeypatch.setattr(settings, "external_library_ids", "")
        assert navidrome.scan_capable()
        assert not navidrome.match_capable()

    def test_the_reason_names_the_missing_setting(self, navidrome, monkeypatch):
        monkeypatch.setattr(settings, "external_library_ids", "")
        assert "EXTERNAL_LIBRARY_IDS" in navidrome.unavailable_reason()

    def test_a_fully_configured_server_reports_no_reason(self, navidrome):
        assert navidrome.match_capable()
        assert navidrome.unavailable_reason() is None
