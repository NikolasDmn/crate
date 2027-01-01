"""A new yt-dlp is only used after it fetched a song, and can be taken back."""

import pytest

from crate import ytdlp_update as up


@pytest.fixture
def home(tmp_path, monkeypatch):
    monkeypatch.setattr(up, "HOME", tmp_path)
    for name in ("CURRENT", "PREVIOUS", "REFUSED"):
        monkeypatch.setattr(up, name, tmp_path / name.lower())
    monkeypatch.setattr(up.importlib.metadata, "version", lambda _: "2026.1.1")
    monkeypatch.setattr(up, "_install", lambda version, folder: (folder / "yt_dlp").mkdir(parents=True))
    monkeypatch.setattr(up, "_works", lambda folder: True)
    monkeypatch.setattr(up, "_newest", lambda: "2026.2.1")
    return tmp_path


def test_a_version_that_works_is_used_and_the_one_before_is_kept(home, monkeypatch):
    assert up.update() and up._in_use() == "2026.2.1"
    assert not up.update()  # nothing newer
    for version in ("2026.3.1", "2026.10.1"):
        monkeypatch.setattr(up, "_newest", lambda version=version: version)
        assert up.update()
    assert up._in_use() == "2026.10.1" and up.PREVIOUS.resolve().name == "2026.3.1"
    assert not (home / "2026.2.1").exists()


def test_a_version_that_cannot_fetch_a_song_is_not_used(home, monkeypatch):
    monkeypatch.setattr(up, "_works", lambda folder: folder == up.CURRENT)
    assert not up.update()
    assert up._in_use() == "2026.1.1" and list(home.iterdir()) == []


def test_it_is_used_when_the_one_in_use_is_broken_too(home, monkeypatch):
    monkeypatch.setattr(up, "_works", lambda folder: False)
    assert up.update() and up._in_use() == "2026.2.1"


def test_taking_one_back(home, monkeypatch):
    up.update()
    assert up.undo() and up._in_use() == "2026.1.1"
    assert not up.update()  # the same one doesn't return
    monkeypatch.setattr(up, "_newest", lambda: "2026.2.9")
    assert up.update() and up._in_use() == "2026.2.9"
