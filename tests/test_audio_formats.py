"""Keeping YouTube's own audio: the same tags, marks and covers in every kind
of file, and a download that doesn't touch the sound."""
import http.server
import shutil
import subprocess
import threading
from functools import partial

import mutagen
import pytest

from crate import audiofile, core, db, downloader, reconcile, replaygain, tagging
from crate.config import settings
from crate.downloader import DownloadedTrack

needs_ffmpeg = pytest.mark.skipif(not (shutil.which("ffmpeg") and shutil.which("ffprobe")), reason="needs ffmpeg")
VID = "vid00000001"


def ffmpeg(*args):
    subprocess.run(["ffmpeg", "-v", "error", "-y", *map(str, args)], check=True)


def sound(path):
    """A hash of the encoded audio itself, whatever file it is in."""
    return subprocess.run(
        ["ffmpeg", "-v", "error", "-i", str(path), "-map", "0:a", "-c", "copy", "-f", "md5", "-"],
        check=True, capture_output=True, text=True,
    ).stdout


@pytest.fixture
def make(tmp_path):
    def run(suffix, *more):
        path = tmp_path / f"source{suffix}"
        codec = {".m4a": "aac", ".webm": "libopus", ".opus": "libopus", ".mp3": "libmp3lame"}[suffix]
        ffmpeg("-f", "lavfi", "-i", "sine=440:duration=3", "-c:a", codec, *more, path)
        return path

    return run


@needs_ffmpeg
@pytest.mark.parametrize("suffix", audiofile.SUFFIXES)
def test_every_format_keeps_the_same_things(make, suffix, music_root):
    source = make(suffix)
    path = settings.pool_dir / f"Song [{VID}]{suffix}"
    path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy(source, path)
    before = sound(path)

    assert not tagging.is_crate_managed(path)
    assert tagging.crate_video_id(path) is None
    assert audiofile.cover(path) is None

    tagging.apply_basic_tags(DownloadedTrack(path=path, title="Artist - Song", artist=None, track_number=3, video_id=VID))
    tagging.mark_pool_track(path, VID)

    title, artist, duration = tagging.read_file_metadata(path)
    assert (title, artist) == ("Song", "Artist")
    assert abs(duration - 3000) < 150
    assert tagging.is_crate_managed(path)
    assert tagging.crate_video_id(path) == VID
    kind, kbps = tagging.read_audio_quality(path)
    assert kind == suffix[1:] and kbps > 10
    assert sound(path) == before
    # Tagging again leaves the mark alone.
    audiofile.write_tags(path, artist="Someone else")
    assert tagging.is_crate_managed(path)


@pytest.mark.parametrize("suffix", audiofile.SUFFIXES)
def test_a_broken_file_is_never_owned(tmp_path, suffix):
    path = tmp_path / f"broken{suffix}"
    path.write_bytes(b"CRATE_MANAGED 1 " * 50)
    assert not tagging.is_crate_managed(path)
    assert tagging.crate_video_id(path) is None


@pytest.fixture
def youtube(tmp_path, music_root):
    """yt-dlp's own download and processing, with files from this machine."""
    folder = tmp_path / "web"
    folder.mkdir()

    class Quiet(http.server.SimpleHTTPRequestHandler):
        def log_message(self, *args):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), partial(Quiet, directory=str(folder)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_port}"
    ffmpeg("-f", "lavfi", "-i", "color=red:s=320x320", "-frames:v", "1", folder / "cover.jpg")
    # YouTube's AAC comes in fragments, its Opus in WebM.
    ffmpeg("-f", "lavfi", "-i", "sine=440:duration=3", "-c:a", "aac", "-movflags", "+frag_keyframe+empty_moov+dash", folder / "a.m4a")
    ffmpeg("-f", "lavfi", "-i", "sine=440:duration=3", "-c:a", "libopus", "-b:a", "160k", folder / "b.webm")

    def fetch():
        info = {
            "id": VID, "title": "Song", "uploader": "Artist", "extractor": "youtube", "extractor_key": "Youtube",
            "webpage_url": f"https://www.youtube.com/watch?v={VID}", "duration": 3,
            "thumbnails": [{"url": f"{base}/cover.jpg", "id": "0"}],
            "formats": [
                {"format_id": "140", "url": f"{base}/a.m4a", "ext": "m4a", "acodec": "mp4a.40.2", "vcodec": "none",
                 "abr": 129, "container": "m4a_dash"},
                {"format_id": "251", "url": f"{base}/b.webm", "ext": "webm", "acodec": "opus", "vcodec": "none", "abr": 160},
            ],
        }
        opts = {**downloader._download_opts(None), "ignoreerrors": False}
        with downloader.yt_dlp.YoutubeDL(opts) as ydl:
            done = ydl.process_ie_result(info, download=True)
        return downloader._batch_from_entries([done], set())

    fetch.folder = folder
    yield fetch
    server.shutdown()


@needs_ffmpeg
@pytest.mark.parametrize("wanted, source, suffix", [("m4a", "a.m4a", ".m4a"), ("opus", "b.webm", ".opus")])
def test_a_download_keeps_the_sound(youtube, monkeypatch, music_root, wanted, source, suffix):
    monkeypatch.setattr(settings, "audio_format", wanted)
    monkeypatch.setattr(settings, "musicbrainz_lookup", False)
    batch = youtube()
    assert batch.failed == 0
    path = batch.tracks[0].path
    assert path.name == f"Song [{VID}]{suffix}"
    assert sound(path) == sound(youtube.folder / source)
    assert [p.name for p in settings.pool_dir.iterdir()] == [path.name], "nothing left over"

    image, kind = audiofile.cover(path)
    assert kind in ("image/jpeg", "image/png") and len(image) > 100
    core.finish_downloads(batch)
    assert audiofile.cover(path)[0] == image, "tagging keeps the cover"
    assert sound(path) == sound(youtube.folder / source)
    assert reconcile._owns(path, VID) == (True, "owned")


@needs_ffmpeg
def test_mp3_still_works(youtube, monkeypatch, music_root):
    monkeypatch.setattr(settings, "audio_format", "mp3")
    path = youtube().tracks[0].path
    assert path.suffix == ".mp3"
    assert audiofile.cover(path)


@needs_ffmpeg
def test_a_restart_adopts_every_format(make, music_root):
    settings.pool_dir.mkdir(parents=True, exist_ok=True)
    for n, suffix in enumerate(audiofile.SUFFIXES):
        shutil.copy(make(suffix), settings.pool_dir / f"Song {n} [vid0000000{n}]{suffix}")
        downloader.add_to_archive(f"vid0000000{n}")
    (settings.pool_dir / "Notes [vid00000009].txt").write_text("not a song")
    assert core.adopt_unrecorded_downloads() == 3
    with db.get_conn() as c:
        assert {r["video_id"] for r in db.list_pool_tracks(c)} == {"vid00000000", "vid00000001", "vid00000002"}


@pytest.mark.skipif(not (shutil.which("rsgain") and shutil.which("ffmpeg")), reason="needs rsgain and ffmpeg")
@pytest.mark.parametrize("mode", ["track", "album"])
def test_loudness_is_written_beside_the_marks(make, music_root, monkeypatch, mode):
    monkeypatch.setattr(settings, "rsgain_mode", mode)
    paths = [make(suffix) for suffix in audiofile.SUFFIXES]
    for path in paths:
        tagging.mark_pool_track(path, VID)
    replaygain.apply_replaygain(paths)
    for path in paths:
        gains = [key for key in mutagen.File(path).keys() if key.lower().endswith("replaygain_track_gain")]
        assert gains, f"no loudness in {path.name}"
        assert tagging.is_crate_managed(path) and tagging.crate_video_id(path) == VID
