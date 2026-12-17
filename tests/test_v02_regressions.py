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

from crate import jellyfin, matching, media
from crate.config import settings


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

        with pytest.raises(jellyfin.LookupFailed):
            jellyfin.search_external("Anything")

    def test_search_is_scoped_to_allowlisted_libraries(self, music_root, monkeypatch):
        """Every request must carry ParentId set to an allowlisted library.

        This is the whole safety property: crate's own library is never
        queried, so a self-match cannot be returned and then have to be
        filtered out by fallible path arithmetic.
        """
        monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
        monkeypatch.setattr(settings, "jellyfin_api_key", "k")
        monkeypatch.setattr(settings, "jellyfin_user_id", "u")
        monkeypatch.setattr(settings, "external_library_ids", "LIB_A,LIB_B")

        seen = []

        def handler(request: httpx.Request) -> httpx.Response:
            seen.append(dict(request.url.params))
            return httpx.Response(200, json={"Items": []})

        transport = httpx.MockTransport(handler)
        real_client = httpx.Client

        def client_factory(*a, **kw):
            kw["transport"] = transport
            return real_client(*a, **kw)

        monkeypatch.setattr(httpx, "Client", client_factory)
        jellyfin.search_external("Song")

        assert [p["ParentId"] for p in seen] == ["LIB_A", "LIB_B"]
        assert all(p["Recursive"] == "true" for p in seen)


class TestUnknownIsNeverAMatch:
    """1b18829: an unanswerable lookup must be distinguishable from an
    answered one that found nothing. Conflating them is what let dedupe
    silently disable itself for a whole release."""

    @pytest.fixture(autouse=True)
    def _configured(self, music_root, monkeypatch):
        monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
        monkeypatch.setattr(settings, "jellyfin_api_key", "k")
        monkeypatch.setattr(settings, "jellyfin_user_id", "u")
        monkeypatch.setattr(settings, "external_library_ids", "LIB_A")

    def _with_transport(self, monkeypatch, handler):
        transport = httpx.MockTransport(handler)
        real_client = httpx.Client
        monkeypatch.setattr(
            httpx, "Client", lambda *a, **kw: real_client(*a, **{**kw, "transport": transport})
        )

    def test_http_error_raises_rather_than_returning_empty(self, monkeypatch):
        self._with_transport(monkeypatch, lambda r: httpx.Response(500, text="boom"))
        with pytest.raises(jellyfin.LookupFailed):
            jellyfin.search_external("Song")

    def test_timeout_raises(self, monkeypatch):
        def handler(request):
            raise httpx.ConnectTimeout("timed out")

        self._with_transport(monkeypatch, handler)
        with pytest.raises(jellyfin.LookupFailed):
            jellyfin.search_external("Song")

    def test_malformed_json_raises(self, monkeypatch):
        self._with_transport(monkeypatch, lambda r: httpx.Response(200, text="<html>nope"))
        with pytest.raises(jellyfin.LookupFailed):
            jellyfin.search_external("Song")

    def test_empty_result_is_a_successful_answer(self, monkeypatch):
        """The one case that legitimately means 'no duplicate'."""
        self._with_transport(monkeypatch, lambda r: httpx.Response(200, json={"Items": []}))
        assert jellyfin.search_external("Song") == []

    def test_lookup_failure_does_not_stop_the_pull(self, music_root, monkeypatch):
        """A failed lookup must fall through to downloading, never to
        'already have it'."""
        from crate import core
        from crate.downloader import PlaylistEntry

        monkeypatch.setattr(settings, "dedupe_enabled", True)
        monkeypatch.setattr(
            core.media, "search_external", lambda *a, **k: (_ for _ in ()).throw(
                media.LookupFailed("server down")
            )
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


class TestJellyfinAuth:
    """Jellyfin with legacy authorization off answers 401 to X-Emby-Token,
    which made every lookup fail. Only the Authorization header works."""

    def test_search_sends_the_mediabrowser_authorization_header(self, music_root, monkeypatch):
        monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
        monkeypatch.setattr(settings, "jellyfin_api_key", "k")
        monkeypatch.setattr(settings, "jellyfin_user_id", "u")
        monkeypatch.setattr(settings, "external_library_ids", "LIB_A")
        seen = []

        def handler(request):
            seen.append(request.headers)
            return httpx.Response(200, json={"Items": []})

        transport = httpx.MockTransport(handler)
        real_client = httpx.Client
        monkeypatch.setattr(
            httpx, "Client", lambda *a, **kw: real_client(*a, **{**kw, "transport": transport})
        )
        jellyfin.search_external("Song")
        assert seen
        assert all(h.get("Authorization") == 'MediaBrowser Token="k"' for h in seen)
        assert all("X-Emby-Token" not in h for h in seen)
