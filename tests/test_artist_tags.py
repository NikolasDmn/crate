"""Which artist ends up on a freshly downloaded song. MusicBrainz answers from
a fake: its top search hit always scores 100, whether or not it is this song."""

import shutil
import subprocess

import musicbrainzngs
import pytest

from crate import audiofile, tagging
from crate.downloader import DownloadedTrack, _batch_from_entries

pytestmark = pytest.mark.skipif(not shutil.which("ffmpeg"), reason="needs ffmpeg")


def _hit(artist):
    return {"recording-list": [{"ext:score": "100", "artist-credit": [{"artist": {"name": artist}}]}]}


def _download(tmp_path, monkeypatch, mb_artist, **entry):
    path = tmp_path / "song.mp3"
    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=duration=1", str(path)], check=True)
    monkeypatch.setattr(musicbrainzngs, "search_recordings", lambda **kw: _hit(mb_artist))
    entry = {"id": "vid", "requested_downloads": [{"filepath": str(path)}], **entry}
    track = _batch_from_entries([entry], set()).tracks[0]
    tagging.apply_basic_tags(track)
    tagging.enrich_with_musicbrainz(track)
    return track, audiofile.read_tags(path)


@pytest.mark.parametrize(
    "known, found",
    [
        ("Yoko Takahashi", "Mathematicus"),
        ("高橋洋子", "林原めぐみ"),
        ("Queen", "Queens of the Stone Age"),
    ],
)
def test_musicbrainz_cannot_replace_the_artist(tmp_path, monkeypatch, known, found):
    _, tags = _download(tmp_path, monkeypatch, found, title="A Song", artists=[known])
    assert tags == ("A Song", known)


@pytest.mark.parametrize("known, spelled", [("beyonce", "Beyoncé"), ("Ac Dc", "AC/DC")])
def test_musicbrainz_may_respell_the_artist(tmp_path, monkeypatch, known, spelled):
    _, tags = _download(tmp_path, monkeypatch, spelled, title="A Song", artists=[known])
    assert tags == ("A Song", spelled)


@pytest.mark.parametrize(
    "entry, expected",
    [
        # A plain video: the title names the artist, the uploader is anyone.
        ({"title": "Yoko Takahashi - Thesis", "channel": "Some Uploader"}, ("Thesis", "Yoko Takahashi")),
        # Music metadata wins, and its dash is part of the title.
        ({"track": "Thesis - Remastered", "artists": ["Yoko Takahashi"]}, ("Thesis - Remastered", "Yoko Takahashi")),
        ({"title": "Thesis - Remastered", "channel": "Yoko Takahashi - Topic"}, ("Thesis - Remastered", "Yoko Takahashi")),
        ({"title": "Yoko Takahashi - Thesis", "artists": ["Yoko Takahashi"]}, ("Thesis", "Yoko Takahashi")),
        ({"title": "Thesis", "channel": "Yoko Takahashi"}, ("Thesis", "Yoko Takahashi")),
    ],
)
def test_where_the_artist_comes_from(tmp_path, monkeypatch, entry, expected):
    track, tags = _download(tmp_path, monkeypatch, "Mathematicus", **entry)
    assert tags == expected
    assert track.artist == expected[1]  # what the database records
