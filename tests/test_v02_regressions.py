"""Regression tests for the two data-loss bugs v0.2 shipped.

These are the reason the test suite exists. Each maps to a specific
historical failure:

* `ba95a47` -- crate could not recognise its own files across a mount
  boundary, matched itself, and deleted an entire playlist.
* `1b18829` -- the fix made path visibility mandatory, so every lookup
  silently failed and dedupe quietly did nothing for an entire release.

Both were failures to distinguish "crate's own file" and "couldn't check"
from "a genuine duplicate". The tests below assert those distinctions
directly rather than testing the code that happens to implement them.
"""

from __future__ import annotations

import httpx
import pytest

from crate import matching
from crate.config import settings
from crate.mediaserver import LookupFailed
from crate.mediaserver.jellyfin import JellyfinServer
from crate.mediaserver.navidrome import NavidromeServer


class Backend:
    """One configured adapter, plus the two things a test needs to poke at
    it: how to read the library scope off an outbound request, and what an
    empty successful answer looks like in that server's dialect.

    Everything asserted through this fixture is a property of the *port*, so
    every backend has to pass all of it. A new adapter that cannot is not
    safe to ship.
    """

    def __init__(self, name, server, scope_of, empty_json):
        self.name = name
        self.server = server
        self.scope_of = scope_of
        self.empty_json = empty_json


def _jellyfin_backend(monkeypatch, *, libraries):
    monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
    monkeypatch.setattr(settings, "jellyfin_api_key", "k")
    monkeypatch.setattr(settings, "jellyfin_user_id", "u")
    monkeypatch.setattr(settings, "external_library_ids", libraries)
    return Backend(
        "jellyfin",
        JellyfinServer(),
        lambda params: params.get_list("ParentId"),
        {"Items": []},
    )


def _navidrome_backend(monkeypatch, *, libraries):
    monkeypatch.setattr(settings, "navidrome_url", "http://nd.example")
    monkeypatch.setattr(settings, "navidrome_username", "crate")
    monkeypatch.setattr(settings, "navidrome_password", "pw")
    monkeypatch.setattr(settings, "external_library_ids", libraries)
    return Backend(
        "navidrome",
        NavidromeServer(),
        lambda params: params.get_list("musicFolderId"),
        {"subsonic-response": {"status": "ok", "searchResult3": {"song": []}}},
    )


_BACKEND_BUILDERS = {"jellyfin": _jellyfin_backend, "navidrome": _navidrome_backend}


@pytest.fixture(params=sorted(_BACKEND_BUILDERS))
def backend(request, music_root, monkeypatch):
    """A search-capable backend, one per supported media server."""
    return _BACKEND_BUILDERS[request.param](monkeypatch, libraries="LIB_A,LIB_B")


@pytest.fixture(params=sorted(_BACKEND_BUILDERS))
def unallowlisted_backend(request, music_root, monkeypatch):
    """The same, with no library allowlist configured."""
    return _BACKEND_BUILDERS[request.param](monkeypatch, libraries="")


class TestSelfMatchIsStructurallyImpossible:
    """ba95a47: crate deleted its own files.

    v3's defence is that the candidate query is scoped server-side to an
    allowlist of the user's own libraries, so crate's files are never in the
    result set to begin with. That must hold under every path configuration,
    including ones where crate cannot resolve paths at all.
    """

    @pytest.mark.parametrize(
        "path_from,path_to",
        [
            ("", ""),  # no translation configured
            ("/media/music-misc", "/data/music-misc"),  # correct mapping
            ("/wrong/prefix", "/also/wrong"),  # misconfigured
            ("/media", ""),  # degenerate
        ],
    )
    def test_no_library_allowlist_means_no_matching(self, music_root, monkeypatch, path_from, path_to):
        """With no allowlist, crate refuses to search at all -- it cannot
        match anything, its own files included, regardless of path config."""
        monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
        monkeypatch.setattr(settings, "jellyfin_api_key", "k")
        monkeypatch.setattr(settings, "jellyfin_user_id", "u")
        monkeypatch.setattr(settings, "jellyfin_path_from", path_from)
        monkeypatch.setattr(settings, "jellyfin_path_to", path_to)
        monkeypatch.setattr(settings, "external_library_ids", "")

        with pytest.raises(LookupFailed):
            JellyfinServer().search_external("Anything")

    def test_no_backend_will_search_without_an_allowlist(self, unallowlisted_backend):
        """The same refusal, on every backend. An adapter that searches
        unscoped and filters afterwards is the v0.2 design."""
        assert not unallowlisted_backend.server.match_capable()
        with pytest.raises(LookupFailed):
            unallowlisted_backend.server.search_external("Anything")

    def test_search_is_scoped_to_allowlisted_libraries(self, backend, mock_http):
        """Every request must confine itself server-side to an allowlisted
        library.

        This is the whole safety property: crate's own library is never
        queried, so a self-match cannot be returned and then have to be
        filtered out by fallible path arithmetic. Jellyfin spells the scope
        ParentId and Navidrome spells it musicFolderId; the requirement is
        the same.
        """
        seen = []

        def handler(request: httpx.Request) -> httpx.Response:
            seen.append(backend.scope_of(request.url.params))
            return httpx.Response(200, json=backend.empty_json)

        mock_http(handler)
        backend.server.search_external("Song")

        assert seen, "no request was made at all"
        for scope in seen:
            assert scope, f"{backend.name} issued an unscoped query"
            assert set(scope) <= {"LIB_A", "LIB_B"}
        assert sorted({lib for scope in seen for lib in scope}) == ["LIB_A", "LIB_B"]


class TestUnknownIsNeverAMatch:
    """1b18829: an unanswerable lookup must be distinguishable from an
    answered one that found nothing. Conflating them is what let dedupe
    silently disable itself for a whole release.

    Every backend has to honour this, so every backend is checked.
    """

    def test_http_error_raises_rather_than_returning_empty(self, backend, mock_http):
        mock_http(lambda r: httpx.Response(500, text="boom"))
        with pytest.raises(LookupFailed):
            backend.server.search_external("Song")

    def test_timeout_raises(self, backend, mock_http):
        def handler(request):
            raise httpx.ConnectTimeout("timed out")

        mock_http(handler)
        with pytest.raises(LookupFailed):
            backend.server.search_external("Song")

    def test_malformed_json_raises(self, backend, mock_http):
        mock_http(lambda r: httpx.Response(200, text="<html>nope"))
        with pytest.raises(LookupFailed):
            backend.server.search_external("Song")

    def test_empty_result_is_a_successful_answer(self, backend, mock_http):
        """The one case that legitimately means 'no duplicate'."""
        mock_http(lambda r: httpx.Response(200, json=backend.empty_json))
        assert backend.server.search_external("Song") == []

    def test_lookup_failure_does_not_stop_the_pull(self, music_root, fake_server, monkeypatch):
        """A failed lookup must fall through to downloading, never to
        'already have it'."""
        from crate import core
        from crate.downloader import PlaylistEntry

        monkeypatch.setattr(settings, "dedupe_enabled", True)
        fake_server.search = lambda *a, **k: (_ for _ in ()).throw(
            LookupFailed("server down")
        )
        entries = [PlaylistEntry(video_id="v1", title="A - B", index=1, duration_ms=1000)]
        assert core._resolve_from_library(entries) == {}


class TestMatchingRequiresMoreThanTitle:
    """v0.2 matched on normalized title+artist with no duration. On the real
    library that produced four distinct songs called "So What"."""

    def test_same_title_different_artist_is_not_a_match(self):
        r = matching.compare(
            title_a="So What", artist_a="P!nk", duration_a=215200,
            title_b="So What", artist_b="Miles Davis", duration_b=565000,
            tolerance_ms=3000,
        )
        assert not r.matched

    def test_same_title_and_artist_but_wrong_duration_is_not_a_match(self):
        r = matching.compare(
            title_a="I Kissed A Girl", artist_a="Katy Perry", duration_a=179700,
            title_b="I Kissed a Girl", artist_b="Katy Perry", duration_b=184400,
            tolerance_ms=3000,
        )
        assert not r.matched

    def test_missing_duration_refuses_rather_than_falling_back(self):
        """Matching on title+artist alone is precisely the v0.2 rule."""
        r = matching.compare(
            title_a="Song", artist_a="Artist", duration_a=None,
            title_b="Song", artist_b="Artist", duration_b=180000,
            tolerance_ms=3000,
        )
        assert not r.matched
        assert "duration" in r.reason

    def test_version_variants_are_different_recordings(self):
        r = matching.compare(
            title_a="Bohemian Rhapsody", artist_a="Queen", duration_a=355000,
            title_b="Bohemian Rhapsody (Live)", artist_b="Queen", duration_b=355000,
            tolerance_ms=3000,
        )
        assert not r.matched

    def test_genuine_duplicate_still_matches(self):
        r = matching.compare(
            title_a="Espresso", artist_a="Sabrina Carpenter", duration_a=175500,
            title_b="Espresso", artist_b="Sabrina Carpenter", duration_b=175490,
            tolerance_ms=3000,
        )
        assert r.matched

    def test_partial_artist_credit_still_matches(self):
        """crate's own tag carries only MusicBrainz's first credit."""
        r = matching.compare(
            title_a="One Kiss", artist_a="Calvin Harris", duration_a=214000,
            title_b="One Kiss", artist_b="Calvin Harris & Dua Lipa", duration_b=214000,
            tolerance_ms=3000,
        )
        assert r.matched

    def test_short_names_do_not_match_by_containment(self):
        r = matching.compare(
            title_a="Song", artist_a="AJR", duration_a=180000,
            title_b="Song", artist_b="AJR Tribute Band", duration_b=180000,
            tolerance_ms=3000,
        )
        assert not r.matched
