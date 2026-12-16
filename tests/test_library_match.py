"""Matching playlist entries against the user's own library.

YouTube Music playlists list bare titles ("Loser", not "Artist - Loser").
split_title then finds no artist, and matching refuses anything without
one, so the pre-download pass matched nothing at all. The artist has to
come from the uploading channel instead.
"""

from __future__ import annotations

import pytest

from crate import jellyfin
from crate.config import settings
from crate.downloader import PlaylistEntry, channel_artist


class TestChannelArtist:
    @pytest.mark.parametrize(
        "entry, expected",
        [
            ({"channel": "Beck - Topic"}, "Beck"),
            ({"uploader": "Beck - Topic"}, "Beck"),
            ({"channel": "TaylorSwiftVEVO"}, "TaylorSwift"),
            ({"channel": "Taylor Swift VEVO"}, "Taylor Swift"),
            ({"artist": "Beck", "channel": "Some Uploads"}, "Beck"),
            ({"artists": ["Calvin Harris", "Dua Lipa"], "channel": "x"}, "Calvin Harris"),
            ({"channel": "Topicality"}, "Topicality"),
            ({}, None),
            ({"channel": " - Topic"}, None),
        ],
    )
    def test_extracts_artist(self, entry, expected):
        assert channel_artist(entry) == expected


def _candidate(**kw):
    base = dict(
        item_id="j1",
        server_path="/music/Beck/Mellow Gold/02 Loser.flac",
        title="Loser",
        artist="Beck",
        duration_ms=234_000,
        container="flac",
    )
    base.update(kw)
    return jellyfin.Candidate(**base)


@pytest.fixture
def library(music_root, monkeypatch):
    """Matching switched on, with a library that holds one track."""
    from crate import core

    monkeypatch.setattr(settings, "dedupe_enabled", True)
    monkeypatch.setattr(settings, "external_library_ids", "lib1")
    monkeypatch.setattr(core.jellyfin, "search_external", lambda *a, **k: [_candidate()])
    return core


class TestResolveFromLibrary:
    def test_bare_title_matches_on_channel_artist(self, library):
        entries = [
            PlaylistEntry(
                video_id="v1", title="Loser", index=1, duration_ms=235_000, artist="Beck"
            )
        ]
        assert set(library._resolve_from_library(entries)) == {"v1"}

    def test_bare_title_without_any_artist_still_refuses(self, library):
        """No artist from anywhere: title+duration alone is not enough."""
        entries = [PlaylistEntry(video_id="v1", title="Loser", index=1, duration_ms=235_000)]
        assert library._resolve_from_library(entries) == {}

    def test_bare_title_with_a_different_channel_artist_refuses(self, library):
        entries = [
            PlaylistEntry(
                video_id="v1", title="Loser", index=1, duration_ms=235_000, artist="3 Doors Down"
            )
        ]
        assert library._resolve_from_library(entries) == {}

    def test_artist_in_the_title_wins_over_the_channel(self, library):
        """A reupload channel's name is not the artist; the title says who."""
        entries = [
            PlaylistEntry(
                video_id="v1",
                title="Beck - Loser",
                index=1,
                duration_ms=235_000,
                artist="Random Reuploads",
            )
        ]
        assert set(library._resolve_from_library(entries)) == {"v1"}


class TestOldPoolArtists:
    """Pool rows written before this fix carry the raw channel name.
    Reconcile compares those against the library, so the suffix has to be
    ignored there too, not only for new downloads."""

    def test_topic_suffix_on_a_short_name_still_matches(self):
        from crate import matching

        r = matching.compare(
            title_a="Loser", artist_a="Beck - Topic", duration_a=234_500,
            title_b="Loser", artist_b="Beck", duration_b=234_000,
            tolerance_ms=1000,
        )
        assert r.matched

    def test_a_different_artist_with_a_suffix_still_refuses(self):
        from crate import matching

        r = matching.compare(
            title_a="Loser", artist_a="3 Doors Down - Topic", duration_a=234_500,
            title_b="Loser", artist_b="Beck", duration_b=234_000,
            tolerance_ms=1000,
        )
        assert not r.matched
