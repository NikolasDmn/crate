"""Which backend crate ends up talking to.

The interesting cases are the ambiguous ones. crate deciding for itself
which server is ground truth for "does the user already own this track" is
how you get a dedupe decision made against the wrong library, so an
ambiguous configuration must fail loudly rather than resolve to a guess.
"""

from __future__ import annotations

import pytest

from crate import mediaserver
from crate.config import settings


def configure(monkeypatch, *, jellyfin=False, navidrome=False, media_server=""):
    monkeypatch.setattr(settings, "media_server", media_server)
    monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example" if jellyfin else "")
    monkeypatch.setattr(settings, "jellyfin_api_key", "k" if jellyfin else "")
    monkeypatch.setattr(settings, "navidrome_url", "http://nd.example" if navidrome else "")
    monkeypatch.setattr(settings, "navidrome_username", "u" if navidrome else "")
    monkeypatch.setattr(settings, "navidrome_password", "p" if navidrome else "")


class TestInference:
    def test_jellyfin_alone_is_inferred(self, monkeypatch):
        configure(monkeypatch, jellyfin=True)
        assert mediaserver.select().name == "jellyfin"

    def test_navidrome_alone_is_inferred(self, monkeypatch):
        configure(monkeypatch, navidrome=True)
        assert mediaserver.select().name == "navidrome"

    def test_nothing_configured_yields_the_null_server(self, monkeypatch):
        configure(monkeypatch)
        server = mediaserver.select()
        assert server.name == "none"
        assert not server.scan_capable()
        assert not server.match_capable()

    def test_two_configured_backends_refuse_to_resolve(self, monkeypatch):
        """The one case crate must not guess at."""
        configure(monkeypatch, jellyfin=True, navidrome=True)
        with pytest.raises(RuntimeError, match="MEDIA_SERVER"):
            mediaserver.select()


class TestExplicitChoiceWins:
    def test_media_server_breaks_the_tie(self, monkeypatch):
        configure(monkeypatch, jellyfin=True, navidrome=True, media_server="navidrome")
        assert mediaserver.select().name == "navidrome"

    def test_media_server_overrides_what_is_configured(self, monkeypatch):
        """Explicit beats inference even when it contradicts it -- otherwise
        'choosing' would mean deleting environment variables."""
        configure(monkeypatch, navidrome=True, media_server="jellyfin")
        assert mediaserver.select().name == "jellyfin"

    def test_none_disables_a_configured_backend(self, monkeypatch):
        configure(monkeypatch, jellyfin=True, media_server="none")
        assert mediaserver.select().name == "none"

    def test_case_and_padding_are_tolerated(self, monkeypatch):
        configure(monkeypatch, navidrome=True, media_server="  Navidrome ")
        assert mediaserver.select().name == "navidrome"

    def test_an_unknown_name_is_refused(self, monkeypatch):
        configure(monkeypatch, jellyfin=True, media_server="plex")
        with pytest.raises(RuntimeError, match="plex"):
            mediaserver.select()


class TestNullServer:
    """Core calls the port unconditionally, so 'no server' has to be a
    server. It must be honest about not knowing rather than reporting that
    it looked and found nothing."""

    @pytest.fixture
    def null(self, monkeypatch):
        configure(monkeypatch)
        return mediaserver.select()

    def test_scans_are_a_no_op(self, null):
        assert null.trigger_scan() is None

    @pytest.mark.parametrize(
        "call",
        [
            lambda s: s.search_external("Song"),
            lambda s: s.find_playlist_for_slug("mix"),
            lambda s: s.playlist_item_ids("id"),
        ],
    )
    def test_every_lookup_reports_that_it_could_not_ask(self, null, call):
        with pytest.raises(mediaserver.LookupFailed):
            call(null)


class TestActiveIsCached:
    def test_resolved_once_then_reused(self, monkeypatch):
        configure(monkeypatch, jellyfin=True)
        first = mediaserver.active()
        assert mediaserver.active() is first

    def test_reset_re_reads_configuration(self, monkeypatch):
        configure(monkeypatch, jellyfin=True)
        assert mediaserver.active_name() == "jellyfin"
        configure(monkeypatch, navidrome=True)
        mediaserver.reset()
        assert mediaserver.active_name() == "navidrome"
