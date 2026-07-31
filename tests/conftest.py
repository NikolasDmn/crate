"""Shared fixtures.

Every test gets its own MUSIC_ROOT. `crate.config.settings` is a module-level
singleton read at import time, so the env var is set before crate is imported
and the settings object is repointed per-test.
"""

from __future__ import annotations

import os
import sys
from pathlib import Path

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


@pytest.fixture
def pool_track(music_root):
    """Factory: a real on-disk pool file, marked as crate-owned, with a row."""
    from crate import db, tagging

    def make(video_id="v1", title="Song", artist="Artist", duration_ms=180000, owned=True):
        path = music_root / "pool" / f"{title} [{video_id}].mp3"
        path.parent.mkdir(parents=True, exist_ok=True)
        # A minimal but real MP3 frame header, so mutagen will write tags.
        path.write_bytes(b"\xff\xfb\x90\x00" + b"\x00" * 4096)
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
    from crate import jellyfin

    def make(
        item_id="jf1",
        server_path="/media/music/Artist/(2020) Album/01 - Song.flac",
        title="Song",
        artist="Artist",
        duration_ms=180000,
        container="flac",
    ):
        return jellyfin.Candidate(
            item_id=item_id,
            server_path=server_path,
            title=title,
            artist=artist,
            duration_ms=duration_ms,
            container=container,
        )

    return make
