"""Fingerprint matching: the same recording found by its sound.

Pure comparison tests use synthetic fingerprints. The fpcalc tests make
real audio with ffmpeg and are skipped where the tools aren't installed
(CI installs them).
"""

from __future__ import annotations

import random
import shutil
import subprocess

import httpx
import pytest

from crate import db, fingerprint, jellyfin, reconcile
from crate.config import settings

needs_tools = pytest.mark.skipif(
    not (shutil.which("fpcalc") and shutil.which("ffmpeg")),
    reason="needs fpcalc and ffmpeg",
)


@pytest.fixture(autouse=True)
def _indexing_allowed():
    # Other tests start and stop the app, which leaves indexing stopped.
    fingerprint.allow_indexing()


def _random_fp(seed: int, n: int = 950) -> list[int]:
    rng = random.Random(seed)
    return [rng.getrandbits(32) for _ in range(n)]


def _noisy(fp: list[int], bits_per_item: int, seed: int = 99) -> list[int]:
    """Same audio through a lossy encoder: a few bits flip here and there."""
    rng = random.Random(seed)
    out = []
    for v in fp:
        for _ in range(bits_per_item):
            v ^= 1 << rng.randrange(32)
        out.append(v)
    return out


class TestCompare:
    def test_identical_fingerprints_match(self):
        fp = _random_fp(1)
        sim = fingerprint.compare(fp, fp)
        assert sim.matched and sim.bit_error == 0

    def test_a_lossy_copy_matches(self):
        fp = _random_fp(1)
        # Flip ~3 of 32 bits per item (~9%), but keep every 4th item exact
        # so alignment votes exist, as real encodes do.
        copy = [v if i % 4 == 0 else n for i, (v, n) in enumerate(zip(fp, _noisy(fp, 3)))]
        assert fingerprint.compare(fp, copy).matched

    def test_a_copy_with_a_lead_in_matches_at_the_right_offset(self):
        fp = _random_fp(1)
        lead_in = _random_fp(7, n=40)  # ~5s of YouTube intro
        sim = fingerprint.compare(fp, lead_in + fp)
        assert sim.matched
        assert sim.offset_items == 40

    def test_different_recordings_do_not_match(self):
        sim = fingerprint.compare(_random_fp(1), _random_fp(2))
        assert not sim.matched
        assert sim.bit_error > 0.4

    def test_a_short_overlap_is_not_enough(self):
        fp = _random_fp(1, n=100)  # ~12s, under MIN_OVERLAP_SECONDS
        assert not fingerprint.compare(fp, fp).matched

    def test_pack_round_trips(self):
        fp = _random_fp(3)
        assert fingerprint.unpack(fingerprint.pack(fp)) == fp


def _index(conn, item_id, fp, *, title="Song", duration_ms=180000, artist="Artist"):
    db.upsert_library_fingerprint(
        conn,
        item_id=item_id,
        server_path=f"/media/music/{item_id}.flac",
        title=title,
        artist=artist,
        duration_ms=duration_ms,
        container="flac",
        fingerprint=fingerprint.pack(fp) if fp else None,
        error=None if fp else "unreadable",
    )


class TestBestLibraryMatch:
    def test_finds_the_song_that_sounds_the_same(self, music_root):
        fp = _random_fp(1)
        with db.get_conn() as conn:
            _index(conn, "other", _random_fp(2))
            _index(conn, "same", fp)
        found = fingerprint.best_library_match(fp, 181000)
        assert found is not None and found.candidate.item_id == "same"

    def test_ignores_songs_of_a_very_different_length(self, music_root):
        fp = _random_fp(1)
        with db.get_conn() as conn:
            _index(conn, "same", fp, duration_ms=400000)
        assert fingerprint.best_library_match(fp, 180000) is None


class TestIndexLibrary:
    @pytest.fixture
    def library(self, music_root, monkeypatch, candidate):
        items = [candidate(item_id=f"jf{i}", title=f"Song {i}") for i in range(3)]
        monkeypatch.setattr(jellyfin, "list_external_audio", lambda: list(items))
        calls = []

        def fake_fp(item_id, timeout=300.0):
            calls.append(item_id)
            if item_id == "jf1":
                raise fingerprint.FingerprintError("unreadable")
            return _random_fp(int(item_id[2:]))

        monkeypatch.setattr(fingerprint, "fingerprint_library_item", fake_fp)
        return {"items": items, "calls": calls}

    def test_indexes_everything_and_records_failures(self, library):
        result = fingerprint.index_library(delay_seconds=0)
        assert result == {"indexed": 3, "failed": 1, "removed": 0}
        status = fingerprint.index_status()
        assert status["fingerprinted"] == 2 and status["unreadable"] == 1

    def test_a_second_pass_only_retries_what_is_missing(self, library):
        fingerprint.index_library(delay_seconds=0)
        library["calls"].clear()
        fingerprint.index_library(delay_seconds=0)
        assert library["calls"] == ["jf1"]

    def test_items_gone_from_the_server_leave_the_index(self, library):
        fingerprint.index_library(delay_seconds=0)
        del library["items"][0]
        result = fingerprint.index_library(delay_seconds=0)
        assert result["removed"] == 1
        with db.get_conn() as conn:
            assert "jf0" not in db.indexed_library_item_ids(conn)

    def test_a_failed_listing_changes_nothing(self, library, monkeypatch):
        fingerprint.index_library(delay_seconds=0)

        def boom():
            raise jellyfin.LookupFailed("server down")

        monkeypatch.setattr(jellyfin, "list_external_audio", boom)
        assert "error" in fingerprint.index_library(delay_seconds=0)
        assert fingerprint.index_status()["fingerprinted"] == 2


class TestListExternalAudio:
    def test_pages_through_the_library(self, music_root, monkeypatch):
        monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
        monkeypatch.setattr(settings, "jellyfin_api_key", "k")
        monkeypatch.setattr(settings, "jellyfin_user_id", "u")
        monkeypatch.setattr(settings, "external_library_ids", "LIB_A")
        starts = []

        def handler(request):
            start = int(request.url.params["StartIndex"])
            starts.append(start)
            assert request.url.params["ParentId"] == "LIB_A"
            items = [
                {"Id": f"i{n}", "Path": f"/m/{n}.flac", "Name": f"S{n}"}
                for n in range(start, min(start + 2, 5))
            ]
            return httpx.Response(200, json={"Items": items, "TotalRecordCount": 5})

        transport = httpx.MockTransport(handler)
        real_client = httpx.Client
        monkeypatch.setattr(
            httpx, "Client", lambda *a, **kw: real_client(*a, **{**kw, "transport": transport})
        )
        got = jellyfin.list_external_audio(page_size=2)
        assert [c.item_id for c in got] == ["i0", "i1", "i2", "i3", "i4"]
        assert starts == [0, 2, 4]


class TestReconcileWithFingerprints:
    @pytest.fixture
    def setup(self, playlist, pool_track, monkeypatch):
        pool_track(video_id="v1", title="Beneath the Mask -rain-",
                   artist="ATLUS Sound Team", duration_ms=180000)
        with db.get_conn() as conn:
            db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])
        fp = _random_fp(1)
        monkeypatch.setattr(fingerprint, "available", lambda: True)
        monkeypatch.setattr(fingerprint, "pool_fingerprint", lambda vid, path: fp)
        monkeypatch.setattr(jellyfin, "search_external", lambda *a, **k: [])
        return fp

    def test_same_audio_under_other_names_is_proposed(self, setup):
        with db.get_conn() as conn:
            _index(conn, "jf-rain", setup, title="Beneath the Mask (Rain)",
                   artist="アトラスサウンドチーム")
            _index(conn, "jf-other", _random_fp(2))
        plan = reconcile.preview()
        assert plan["ready_count"] == 1
        prop = plan["proposals"][0]
        assert prop["server_item_id"] == "jf-rain"
        assert prop["match_method"] == "fingerprint"

    def test_a_name_match_that_sounds_different_is_dropped(self, setup, candidate, monkeypatch):
        cand = candidate(item_id="jf-name", title="Beneath the Mask -rain-",
                         artist="ATLUS Sound Team", duration_ms=180000)
        monkeypatch.setattr(jellyfin, "search_external", lambda *a, **k: [cand])
        with db.get_conn() as conn:
            _index(conn, "jf-name", _random_fp(5))
        assert reconcile.preview()["proposals"] == []

    def test_a_name_match_the_audio_confirms_keeps_both_reasons(self, setup, candidate, monkeypatch):
        cand = candidate(item_id="jf-name", title="Beneath the Mask -rain-",
                         artist="ATLUS Sound Team", duration_ms=180000)
        monkeypatch.setattr(jellyfin, "search_external", lambda *a, **k: [cand])
        with db.get_conn() as conn:
            _index(conn, "jf-name", setup)
        prop = reconcile.preview()["proposals"][0]
        assert prop["match_method"] == "metadata"
        assert "audio agrees" in prop["match_detail"]

    def test_different_versions_are_not_proposed_even_if_they_sound_alike(self, setup):
        with db.get_conn() as conn:
            _index(conn, "jf-live", setup, title="Beneath the Mask (Live)")
        assert reconcile.preview()["proposals"] == []

    def test_an_unreadable_pool_file_falls_back_to_names(self, setup, candidate, monkeypatch):
        def broken(vid, path):
            raise fingerprint.FingerprintError("fpcalc failed")

        monkeypatch.setattr(fingerprint, "pool_fingerprint", broken)
        cand = candidate(item_id="jf-name", title="Beneath the Mask -rain-",
                         artist="ATLUS Sound Team", duration_ms=180000)
        monkeypatch.setattr(jellyfin, "search_external", lambda *a, **k: [cand])
        with db.get_conn() as conn:
            _index(conn, "jf-other", _random_fp(2))
        prop = reconcile.preview()["proposals"][0]
        assert prop["server_item_id"] == "jf-name"


def _make_audio(path, freq_step: int, codec_args: list[str]):
    expr = (
        f"0.4*sin(2*PI*(220+{freq_step}*floor(mod(t*4,8)))*t)"
        f"+0.2*sin(2*PI*(330+55*floor(mod(t*3,5)))*t)"
    )
    subprocess.run(
        ["ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-f", "lavfi",
         "-i", f"aevalsrc='{expr}':s=44100:d=90", "-ac", "2", *codec_args, str(path)],
        check=True,
    )
    return path


@needs_tools
class TestRealAudio:
    def test_flac_and_opus_of_one_recording_match(self, tmp_path):
        flac = _make_audio(tmp_path / "a.flac", 110, [])
        opus = _make_audio(tmp_path / "a.opus", 110, ["-c:a", "libopus", "-b:a", "128k"])
        other = _make_audio(tmp_path / "b.flac", 70, [])
        a = fingerprint.fingerprint_file(flac)
        assert fingerprint.compare(a, fingerprint.fingerprint_file(opus)).matched
        assert not fingerprint.compare(a, fingerprint.fingerprint_file(other)).matched

    def test_streams_a_library_item_from_jellyfin(self, tmp_path, music_root, monkeypatch):
        flac = _make_audio(tmp_path / "a.flac", 110, [])
        monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
        monkeypatch.setattr(settings, "jellyfin_api_key", "k")
        seen = []

        def handler(request):
            seen.append(request)
            return httpx.Response(200, content=flac.read_bytes())

        transport = httpx.MockTransport(handler)
        real_client = httpx.Client
        monkeypatch.setattr(
            httpx, "Client", lambda *a, **kw: real_client(*a, **{**kw, "transport": transport})
        )
        streamed = fingerprint.fingerprint_library_item("item1")
        assert fingerprint.compare(streamed, fingerprint.fingerprint_file(flac)).matched
        assert seen[0].url.path == "/Audio/item1/stream"
        assert seen[0].headers["Authorization"] == 'MediaBrowser Token="k"'


def _fake_fpcalc(tmp_path, body: str):
    """An executable stand-in for fpcalc, so pipe handling can be tested
    without depending on how chatty the real one is."""
    import stat
    import sys

    script = tmp_path / "fake_fpcalc"
    script.write_text(f"#!{sys.executable}\nimport sys, json, time\n{body}\n")
    script.chmod(script.stat().st_mode | stat.S_IEXEC)
    return str(script)


class TestStreamingPipes:
    """The live deadlock: fpcalc filled its output pipe before reading all
    its input, while crate sat blocked writing that input."""

    @pytest.fixture
    def jellyfin_serving(self, music_root, monkeypatch):
        monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
        monkeypatch.setattr(settings, "jellyfin_api_key", "k")
        transport = httpx.MockTransport(lambda r: httpx.Response(200, content=b"\0" * 4_000_000))
        real_client = httpx.Client
        monkeypatch.setattr(
            httpx, "Client", lambda *a, **kw: real_client(*a, **{**kw, "transport": transport})
        )

    def test_large_output_before_reading_input_does_not_deadlock(
        self, tmp_path, jellyfin_serving, monkeypatch
    ):
        fake = _fake_fpcalc(tmp_path, (
            "sys.stderr.write('x' * 300_000); sys.stderr.flush()\n"
            "sys.stdout.write(json.dumps({'duration': 1, 'fingerprint': list(range(1, 40_000))}))\n"
            "sys.stdout.flush()\n"
            "while sys.stdin.buffer.read(65536): pass\n"
        ))
        monkeypatch.setattr(fingerprint, "FPCALC", fake)
        fp = fingerprint.fingerprint_library_item("item1", timeout=30)
        assert len(fp) == 39_999

    def test_an_fpcalc_that_hangs_is_killed_at_the_deadline(
        self, tmp_path, jellyfin_serving, monkeypatch
    ):
        fake = _fake_fpcalc(tmp_path, "time.sleep(60)")
        monkeypatch.setattr(fingerprint, "FPCALC", fake)
        import time

        started = time.monotonic()
        with pytest.raises(fingerprint.FingerprintError, match="timed out"):
            fingerprint.fingerprint_library_item("item1", timeout=2)
        assert time.monotonic() - started < 15


class TestShortSongs:
    """fpcalc 1.5 exits 3 ("Error decoding audio frame (End of file)") on
    songs shorter than the requested two minutes, but still prints the
    whole fingerprint. Those are real songs, not failures."""

    OUTPUT = "print(json.dumps({'duration': 103, 'fingerprint': list(range(1, 800))}))"

    def test_a_file_whose_fpcalc_exits_nonzero_with_output_is_fingerprinted(
        self, tmp_path, monkeypatch
    ):
        fake = _fake_fpcalc(tmp_path, f"{self.OUTPUT}\nsys.exit(3)")
        monkeypatch.setattr(fingerprint, "FPCALC", fake)
        assert len(fingerprint.fingerprint_file(tmp_path / "song.flac")) == 799

    def test_a_streamed_item_whose_fpcalc_exits_nonzero_with_output_is_fingerprinted(
        self, tmp_path, music_root, monkeypatch
    ):
        monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
        transport = httpx.MockTransport(lambda r: httpx.Response(200, content=b"\0" * 1000))
        real_client = httpx.Client
        monkeypatch.setattr(
            httpx, "Client", lambda *a, **kw: real_client(*a, **{**kw, "transport": transport})
        )
        fake = _fake_fpcalc(
            tmp_path, f"sys.stdin.buffer.read()\n{self.OUTPUT}\nsys.exit(3)"
        )
        monkeypatch.setattr(fingerprint, "FPCALC", fake)
        assert len(fingerprint.fingerprint_library_item("item1", timeout=30)) == 799

    def test_nonzero_exit_without_a_fingerprint_is_still_a_failure(self, tmp_path, monkeypatch):
        fake = _fake_fpcalc(tmp_path, "sys.stderr.write('ERROR: bad file'); sys.exit(2)")
        monkeypatch.setattr(fingerprint, "FPCALC", fake)
        with pytest.raises(fingerprint.FingerprintError, match="bad file"):
            fingerprint.fingerprint_file(tmp_path / "song.flac")

    def test_fpcalc_is_told_to_ignore_decode_errors(self):
        assert "-ignore-errors" in fingerprint._fpcalc_cmd("-")

    def test_songs_that_failed_before_are_retried_on_the_next_pass(
        self, music_root, monkeypatch, candidate
    ):
        """The fix has to heal rows already stored as failures."""
        with db.get_conn() as conn:
            _index(conn, "jf-short", None)
        monkeypatch.setattr(
            jellyfin, "list_external_audio", lambda: [candidate(item_id="jf-short")]
        )
        monkeypatch.setattr(
            fingerprint, "fingerprint_library_item", lambda item_id, timeout=300.0: _random_fp(1)
        )
        assert fingerprint.index_library(delay_seconds=0)["indexed"] == 1
        assert fingerprint.index_status()["unreadable"] == 0
