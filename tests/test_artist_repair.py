import io
import shutil
import subprocess

import pytest
from typer.testing import CliRunner

from crate import artist_repair, audiofile, db, downloader, jellyfin, media, tagging
from crate.cli import app
from crate.config import settings

pytestmark = pytest.mark.skipif(not shutil.which("ffmpeg"), reason="needs ffmpeg")


def _song(video_id, title, tag, recorded, managed=True):
    settings.pool_dir.mkdir(parents=True, exist_ok=True)
    path = settings.pool_dir / f"{video_id} [{video_id}].mp3"
    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=duration=1", str(path)], check=True)
    if managed:
        tagging.mark_pool_track(path, video_id)
    audiofile.write_tags(path, title=title, artist=tag)
    with db.get_conn() as conn:
        db.record_pool_track(conn, video_id, str(path), title=title, artist=recorded)
    return path


def _state(video_id, path):
    with db.get_conn() as conn:
        return audiofile.read_tags(path)[1], db.get_pool_track(conn, video_id)["artist"]


def _listing(rows):
    out = io.StringIO()
    artist_repair.write_list(rows, out)
    out.seek(0)
    return out


@pytest.fixture(autouse=True)
def youtube(monkeypatch):
    """What YouTube credits, per video. None means only an uploader."""
    credits = {"mb": "Yoko Takahashi"}

    def lookup(video_id):
        if video_id == "offline":
            raise OSError("no network")
        return credits.get(video_id)

    monkeypatch.setattr(downloader, "lookup_credit", lookup)
    return credits


@pytest.fixture
def songs(music_root):
    return {
        "mb": _song("mb", "Thesis", "Mathematicus", "Yoko Takahashi"),
        "up": _song("up", "Nightcore - Loser", "Some Uploader", "Some Uploader"),
        "ok": _song("ok", "Song", "Beyoncé", "beyonce"),
        "mine": _song("mine", "Song", "Someone", "Else", managed=False),
    }


def test_list_names_suspects_and_changes_nothing(songs):
    before = {k: p.read_bytes() for k, p in songs.items()}
    rows = artist_repair.suspects()
    assert [(r["group"], r["video_id"], r["new_artist"], r["apply"]) for r in rows] == [
        ("sure", "mb", "Yoko Takahashi", "")
    ]
    assert {k: p.read_bytes() for k, p in songs.items()} == before


def test_doubtful_rows_are_kept_apart(songs, youtube):
    _song("writers", "Idol", "Someone", "YOASOBI, Ayase")
    _song("script", "Song", "Νίκος Βέρτης", "Maraveyas")
    _song("uploader", "Song", "Real Artist", "Some Uploader")
    _song("offline", "Song", "Someone", "Else")
    _song("other", "Song", "Someone", "Else")
    _song("fine", "Song", "Right Name", "Some Uploader")
    _song("twice", "Song", "Madkid, Madkid", "Madkid, Madkid")
    youtube.update(writers="YOASOBI, Ayase", script="Maraveyas", other="Third Name", fine="Right Name")

    rows = artist_repair.suspects()
    assert {r["video_id"]: (r["group"], r["new_artist"]) for r in rows} == {
        "mb": ("sure", "Yoko Takahashi"),
        "twice": ("sure", "Madkid"),
        "writers": ("check", "YOASOBI, Ayase"),
        "script": ("check", "Maraveyas"),
        "uploader": ("check", "Some Uploader"),
        "offline": ("check", "Else"),
        "other": ("check", "Third Name"),
    }
    groups = [r["group"] for r in rows]
    assert groups == sorted(groups, reverse=True)  # sure ones first


def test_only_approved_rows_change_and_undo_restores_them(songs, youtube):
    songs["two"] = _song("two", "Loser", "Wrong Name", "Beck")
    youtube["two"] = "Beck"
    rows = artist_repair.suspects()
    for row in rows:
        row["apply"] = "yes" if row["video_id"] == "mb" else ""
    assert artist_repair.apply(_listing(rows)) == (1, [], None)
    assert _state("mb", songs["mb"]) == ("Yoko Takahashi", "Yoko Takahashi")
    assert _state("two", songs["two"]) == ("Wrong Name", "Beck")

    assert artist_repair.undo() == (1, [], None)
    assert _state("mb", songs["mb"]) == ("Mathematicus", "Yoko Takahashi")
    assert artist_repair.undo() == (0, [], None)


def test_a_later_hand_edit_is_never_overwritten(songs, youtube):
    songs["two"] = _song("two", "Loser", "Wrong Name", "Beck")
    youtube["two"] = "Beck"
    rows = [r | {"apply": "yes"} for r in artist_repair.suspects()]
    audiofile.write_tags(songs["two"], artist="Hand Edit")
    changed, skipped, _ = artist_repair.apply(_listing(rows))
    assert changed == 1 and len(skipped) == 1

    audiofile.write_tags(songs["mb"], artist="Hand Edit")
    restored, skipped, _ = artist_repair.undo()
    assert restored == 0 and len(skipped) == 1
    assert audiofile.read_tags(songs["mb"])[1] == "Hand Edit"


def test_command_line_round_trip(songs, tmp_path):
    runner = CliRunner()
    listed = runner.invoke(app, ["artists", "list"])
    assert listed.exit_code == 0 and "Mathematicus" in listed.stdout
    file = tmp_path / "list.tsv"
    file.write_text(listed.stdout.replace("\n\tsure\tmb\t", "\nyes\tsure\tmb\t"), encoding="utf-8")
    assert "1 song(s) retagged" in runner.invoke(app, ["artists", "apply", str(file)]).stdout
    assert "1 song(s) restored" in runner.invoke(app, ["artists", "undo"]).stdout


@pytest.fixture
def server(songs, youtube, monkeypatch):
    """A connected Jellyfin that records what it is asked to refresh."""
    for name, value in [("jellyfin_url", "http://jf"), ("jellyfin_api_key", "k"), ("jellyfin_user_id", "u"), ("media_server", "jellyfin")]:
        monkeypatch.setattr(settings, name, value)
    monkeypatch.setattr(jellyfin, "_audio_ids_by_name", lambda **kw: {songs["mb"].name: "item-mb"})
    asked = []
    monkeypatch.setattr(jellyfin, "_send", lambda method, path, params: asked.append((method, path, params)))
    return asked


def _approved():
    return _listing([r | {"apply": "yes"} for r in artist_repair.suspects()])


def test_apply_and_undo_have_jellyfin_reread_the_song(server):
    assert artist_repair.apply(_approved()) == (1, [], None)
    assert artist_repair.undo() == (1, [], None)
    assert [(m, p) for m, p, _ in server] == [("POST", "/Items/item-mb/Refresh")] * 2
    assert server[0][2]["ReplaceAllMetadata"] == "true"
    assert server[0][2]["ReplaceAllImages"] == "false"


@pytest.mark.parametrize("fails", ["_audio_ids_by_name", "_send"])
def test_the_retag_stands_when_jellyfin_cannot_be_reached(server, songs, monkeypatch, fails):
    def down(*args, **kwargs):
        raise media.LookupFailed("unreachable")

    monkeypatch.setattr(jellyfin, fails, down)
    changed, skipped, warning = artist_repair.apply(_approved())
    assert (changed, skipped) == (1, [])
    assert "efresh" in warning
    assert _state("mb", songs["mb"])[0] == "Yoko Takahashi"
