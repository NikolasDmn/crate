"""Shared fixtures.

Every test gets its own MUSIC_ROOT. `crate.config.settings` is a module-level
singleton read at import time, so the env var is set before crate is imported
and the settings object is repointed per-test.
"""

from __future__ import annotations

import os
import sys
from pathlib import Path

import httpx
import pytest

os.environ.setdefault("MUSIC_ROOT", "/tmp/crate-tests-placeholder")
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))


@pytest.fixture
def music_root(tmp_path, monkeypatch):
    """An isolated crate install rooted at a temp dir."""
    from crate import db
    from crate.config import settings

    root = tmp_path / "music"
    monkeypatch.setattr(settings, "music_root", root)
    settings.ensure_dirs()
    db.init_db()
    return root


@pytest.fixture
def playlist(music_root):
    """A registered playlist named 'mix'."""
    from crate import db

    with db.get_conn() as conn:
        conn.execute(
            "INSERT INTO playlists (yt_id, slug, title, url, synced, created_at) "
            "VALUES ('yt1', 'mix', 'Mix', 'http://example/pl', 0, '2026-01-01T00:00:00+00:00')"
        )
    return "mix"


# One MPEG-1 Layer III frame: 128 kbps, 44.1 kHz, 417 bytes, 1152 samples
# (~26.12 ms). Repeat it and mutagen can actually decode a duration, which
# matters because matching refuses without one.
_MP3_FRAME = b"\xff\xfb\x90\x00" + b"\x00" * 413
_FRAME_MS = 1152 / 44100 * 1000


def write_mp3(path, frames=100):
    """A synthetic but structurally valid MP3, so MP3().info.length works."""
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(_MP3_FRAME * frames)
    return path


@pytest.fixture
def pool_track(music_root):
    """Factory: a real on-disk pool file, marked as crate-owned, with a row.

    The file carries genuine title/artist tags and a decodable duration, so
    tests exercise the same read path production does.
    """
    from mutagen.easyid3 import EasyID3

    from crate import db, tagging

    def make(video_id="v1", title="Song", artist="Artist", duration_ms=180000, owned=True):
        path = write_mp3(music_root / "pool" / f"{title} [{video_id}].mp3")
        tags = EasyID3()
        tags["title"] = title
        tags["artist"] = artist
        tags.save(path)
        if owned:
            tagging.mark_pool_track(path, video_id)
        with db.get_conn() as conn:
            db.record_pool_track(
                conn, video_id, str(path), title=title, artist=artist, duration_ms=duration_ms
            )
        return path

    return make


@pytest.fixture
def candidate():
    """Factory for a search hit from the user's own library."""
    from crate.mediaserver import Candidate

    def make(
        item_id="jf1",
        server_path="/media/music/Artist/(2020) Album/01 - Song.flac",
        title="Song",
        artist="Artist",
        duration_ms=180000,
        container="flac",
    ):
        return Candidate(
            item_id=item_id,
            server_path=server_path,
            title=title,
            artist=artist,
            duration_ms=duration_ms,
            container=container,
        )

    return make


@pytest.fixture(autouse=True)
def _no_cached_backend():
    """The active backend is resolved once and cached, so a test that
    monkeypatches settings would otherwise inherit whatever the previous one
    resolved."""
    from crate import mediaserver

    mediaserver.reset()
    yield
    mediaserver.reset()


@pytest.fixture
def mock_http(monkeypatch):
    """Install a handler for every outbound httpx request.

    Adapters are tested against this rather than a live server, so the tests
    can assert on the exact request shape -- which is where the safety
    properties live (the library scope must be on every query).
    """

    def install(handler):
        transport = httpx.MockTransport(handler)
        real = httpx.Client
        monkeypatch.setattr(
            httpx, "Client", lambda *a, **kw: real(*a, **{**kw, "transport": transport})
        )

    return install


@pytest.fixture
def fake_server(monkeypatch):
    """A stub backend installed as the active one.

    Tests drive it through `search`, `playlists` and `items`; it records
    scans. Patching here rather than inside a concrete adapter keeps the
    tests about crate's behaviour instead of one server's HTTP shape.
    """
    from crate import mediaserver
    from crate.mediaserver.base import MediaServer

    class FakeServer(MediaServer):
        name = "fake"
        duration_precision_ms = 0

        def __init__(self):
            self.scans = 0
            self.search = lambda title, limit=25: []
            self.playlists: dict[str, str] = {}
            self.items: dict[str, list[str]] = {}

        def scan_capable(self):
            return True

        def match_capable(self):
            return True

        def trigger_scan(self):
            self.scans += 1

        def search_external(self, title, limit=25):
            return self.search(title, limit)

        def find_playlist_for_slug(self, slug):
            return self.playlists.get(slug)

        def playlist_item_ids(self, playlist_id):
            return self.items.get(playlist_id, [])

    server = FakeServer()
    monkeypatch.setattr(mediaserver, "_active", server)
    return server
