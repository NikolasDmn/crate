"""The listen page: merging two search sources, and adding songs.

Jellyfin, YouTube Music and yt-dlp are all replaced with fakes; what is under
test is crate's own decisions (who counts as owned, what lands in the
playlist, what is never deleted).
"""

from __future__ import annotations

import pytest
from conftest import write_mp3

from crate import (
    core,
    db,
    downloader,
    fingerprint,
    listen,
    media,
    tagging,
    ytmusic,
)
from crate.downloader import DownloadedTrack


def yt_song(video_id="vid00000001", title="Espresso", artist="Sabrina Carpenter", ms=175000):
    return {
        "kind": "song", "id": f"yt:{video_id}", "source": "youtube", "video_id": video_id,
        "title": title, "artist": artist, "album": None, "duration_ms": ms, "art": "http://art",
    }


def lib_song(item_id="a" * 32, title="Espresso", artist="Sabrina Carpenter", ms=175500, video_id=None):
    return {
        "kind": "song", "id": f"lib:{item_id}", "source": "library", "item_id": item_id,
        "video_id": video_id, "title": title, "artist": artist, "album": "Short n' Sweet",
        "duration_ms": ms, "art": "/a", "src": "/s", "owned": True,
    }


@pytest.fixture(autouse=True)
def no_scan(monkeypatch):
    monkeypatch.setattr(media, "trigger_scan", lambda: None)


# --- merging -------------------------------------------------------------------


def test_owned_youtube_song_shows_once_as_the_library_copy(music_root):
    merged = listen.merge_songs([lib_song()], [yt_song(), yt_song("vid00000002", "Other Song", "Someone Else", 200000)])
    assert [s["title"] for s in merged] == ["Espresso", "Other Song"]
    assert merged[0]["source"] == "library" and merged[0]["owned"]
    assert merged[1]["source"] == "youtube" and not merged[1]["owned"]


def test_same_title_with_a_different_length_is_not_the_same_song(music_root):
    merged = listen.merge_songs([lib_song(ms=175000)], [yt_song(ms=240000)])
    assert len(merged) == 2


def test_a_pool_song_matches_its_youtube_id_exactly(music_root):
    merged = listen.merge_songs([lib_song(video_id="vid00000001", ms=999)], [yt_song()])
    assert len(merged) == 1


def test_library_index_marks_owned_songs_jellyfin_search_missed(music_root):
    with db.get_conn() as conn:
        db.upsert_library_fingerprint(
            conn, item_id="b" * 32, server_path="/m/x.flac", title="Espresso",
            artist="Sabrina Carpenter", duration_ms=175200, container="flac",
            fingerprint=b"\x00\x00\x00\x00", error=None,
        )
    merged = listen.merge_songs([], [yt_song()])
    assert len(merged) == 1
    assert merged[0]["item_id"] == "b" * 32 and merged[0]["owned"]


def test_albums_and_artists_dedupe_by_name(music_root):
    lib_album = {"title": "Short n' Sweet", "artist": "Sabrina Carpenter"}
    yt_album = {"title": "Short n’ Sweet", "artist": "Sabrina Carpenter"}
    other = {"title": "Emails I Can't Send", "artist": "Sabrina Carpenter"}
    assert len(listen.merge_albums([lib_album], [yt_album, other])) == 2
    assert len(listen.merge_artists([{"name": "Beck"}], [{"name": "BECK"}, {"name": "Beyoncé"}])) == 2


def test_search_survives_one_source_being_down(music_root, monkeypatch):
    def boom(term):
        raise media.LookupFailed("down")

    monkeypatch.setattr(media, "search_listen", boom)
    monkeypatch.setattr(ytmusic, "search", lambda term: {"songs": [yt_song()], "albums": [], "artists": []})
    out = listen.search("espresso")
    assert out["unavailable"] == ["library"]
    assert [s["title"] for s in out["songs"]] == ["Espresso"]


def test_library_song_is_marked_when_it_is_a_crate_pool_file(music_root, pool_track):
    pool_track(video_id="vid00000001", title="Espresso")
    item = media.Track(item_id="c" * 32, path="/media/pool/Espresso [vid00000001].mp3", title="Espresso",
                       artist=None, album=None, duration_ms=175000, art_id="c" * 32)
    assert listen.library_song(item)["video_id"] == "vid00000001"
    item.path = "/media/music/Espresso.flac"
    assert listen.library_song(item)["video_id"] is None


def test_a_library_album_opens_from_the_id_search_gives_it(music_root, monkeypatch):
    album = media.Album(item_id="b" * 32, title="Short n' Sweet", artist="Sabrina Carpenter",
                        year=2024, art_id="b" * 32)
    song = media.Track(item_id="c" * 32, path="/media/music/Espresso.flac", title="Espresso",
                       artist="Sabrina Carpenter", album="Short n' Sweet", duration_ms=175000,
                       art_id="b" * 32)
    monkeypatch.setattr(media, "album_detail", lambda i: (album, [song]))
    ref = listen.library_album(album)["id"]
    page = listen.album(ref)
    assert page["title"] == "Short n' Sweet"
    assert [s["item_id"] for s in page["songs"]] == ["c" * 32]
    # Links saved before the "lib:" rename still open.
    assert listen.album(f"jf:{'b' * 32}")["title"] == "Short n' Sweet"


# --- playlists --------------------------------------------------------------------


def test_new_playlists_get_unique_slugs_and_an_m3u(music_root):
    a = listen.create_playlist("Road Trip")
    b = listen.create_playlist("Road Trip")
    assert (a["slug"], b["slug"]) == ("road-trip", "road-trip-2")
    assert a["local"] and (music_root / "playlists" / "road-trip.m3u").exists()
    with pytest.raises(listen.AddError):
        listen.create_playlist("   ")


def test_a_library_song_is_added_once_and_written_to_the_m3u(music_root, monkeypatch):
    slug = listen.create_playlist("Mix")["slug"]
    item = media.Track(item_id="d" * 32, path="/media/music/A/Song.flac", title="Song", artist="A",
                       album=None, duration_ms=180000, art_id="d" * 32)
    monkeypatch.setattr(media, "get_track", lambda i: item)
    assert listen.add_library_item(slug, "d" * 32) == {"status": "added"}
    assert listen.add_library_item(slug, "d" * 32) == {"status": "already"}
    assert "/media/music/A/Song.flac" in (music_root / "playlists" / "mix.m3u").read_text()
    tracks = listen.playlist_tracks(slug)
    assert [t["item_id"] for t in tracks] == ["d" * 32]


def test_a_crate_pool_song_from_the_library_is_added_as_the_pool_track(music_root, pool_track, monkeypatch):
    path = pool_track(video_id="vid00000001", title="Pooled")
    slug = listen.create_playlist("Mix")["slug"]
    monkeypatch.setattr(media, "get_track", lambda i: media.Track(item_id="e" * 32, path=str(path), title="Pooled", artist=None, album=None, duration_ms=None, art_id="e" * 32))
    listen.add_library_item(slug, "e" * 32)
    with db.get_conn() as conn:
        assert db.video_ids_in_playlist(conn, slug) == {"vid00000001"}


def test_missing_library_item_is_a_clear_error(music_root, monkeypatch):
    slug = listen.create_playlist("Mix")["slug"]
    monkeypatch.setattr(media, "get_track", lambda i: None)
    with pytest.raises(listen.AddError):
        listen.add_library_item(slug, "f" * 32)


def test_a_source_sync_keeps_songs_added_by_hand(music_root, pool_track, playlist):
    pool_track(video_id="vidSOURCE01")
    pool_track(video_id="vidMANUAL01", title="Mine")
    with db.get_conn() as conn:
        db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "vidSOURCE01"}])
        db.append_playlist_item(conn, playlist, {"source": "pool", "video_id": "vidMANUAL01"})
    entry = downloader.PlaylistEntry(video_id="vidSOURCE01", title="x", index=1)
    core._sync_membership(playlist, [entry])
    with db.get_conn() as conn:
        assert [r["video_id"] for r in db.playlist_items_for(conn, playlist)] == ["vidSOURCE01", "vidMANUAL01"]


def test_local_playlists_are_never_due_for_sync_or_checkable(music_root):
    slug = listen.create_playlist("Mix")["slug"]
    with db.get_conn() as conn:
        conn.execute("UPDATE playlists SET synced = 1 WHERE slug = ?", (slug,))
        assert db.due_for_sync(conn, 12) == []
    with pytest.raises(ValueError):
        core.sync_check(slug)


def test_init_db_adds_the_manual_column_to_an_older_database(music_root):
    with db.get_conn() as conn:
        conn.execute("ALTER TABLE playlist_items DROP COLUMN manual")
    db.init_db()
    with db.get_conn() as conn:
        assert "manual" in {r["name"] for r in conn.execute("PRAGMA table_info(playlist_items)")}


# --- adding a YouTube song ----------------------------------------------------------


class Fake:
    """Stands in for yt-dlp and the tagging chain, writing a real pool file."""

    def __init__(self, music_root, monkeypatch, *, title="New Song", artist="Band", ms=200000, fail=False):
        self.music_root, self.title, self.artist, self.ms, self.fail = music_root, title, artist, ms, fail
        self.downloads = 0
        monkeypatch.setattr(downloader, "list_playlist_entries", self.entries)
        monkeypatch.setattr(downloader, "download_new_tracks", self.download)
        monkeypatch.setattr(tagging, "apply_basic_tags", lambda t: None)
        monkeypatch.setattr(tagging, "enrich_with_musicbrainz", lambda t: None)
        monkeypatch.setattr(tagging, "mark_pool_track", lambda p, v: None)
        monkeypatch.setattr(listen.replaygain, "apply_replaygain", lambda paths: None)
        monkeypatch.setattr(fingerprint, "available", lambda: False)

    def entries(self, url):
        return [downloader.PlaylistEntry(video_id=url[-11:], title=self.title, index=1, duration_ms=self.ms, artist=self.artist)]

    def download(self, url, on_progress=None):
        self.downloads += 1
        if self.fail:
            return downloader.BatchResult(tracks=[], skipped=0, failed=1)
        vid = url[-11:]
        path = write_mp3(self.music_root / "pool" / f"{self.title} [{vid}].mp3")
        track = DownloadedTrack(path=path, title=self.title, artist=self.artist, track_number=1, video_id=vid, duration_ms=self.ms)
        return downloader.BatchResult(tracks=[track], skipped=0, failed=0)


def statuses():
    seen = []
    return seen, lambda status, message: seen.append(status)


def test_a_new_youtube_song_is_downloaded_and_added(music_root, monkeypatch):
    fake = Fake(music_root, monkeypatch)
    slug = listen.create_playlist("Mix")["slug"]
    seen, report = statuses()
    out = listen.add_video(slug, "vid00000001", report)
    assert "downloaded" in out and fake.downloads == 1
    assert seen == ["matching", "downloading", "matching"]
    with db.get_conn() as conn:
        assert db.video_ids_in_playlist(conn, slug) == {"vid00000001"}
    assert (music_root / "pool" / "New Song [vid00000001].mp3").exists()


def test_a_song_already_in_the_pool_is_not_downloaded_again(music_root, pool_track, monkeypatch):
    fake = Fake(music_root, monkeypatch)
    pool_track(video_id="vid00000001")
    slug = listen.create_playlist("Mix")["slug"]
    listen.add_video(slug, "vid00000001", lambda *a: None)
    assert fake.downloads == 0
    assert "Already in" in listen.add_video(slug, "vid00000001", lambda *a: None)


def test_a_song_you_own_is_linked_by_name_without_downloading(music_root, candidate, monkeypatch):
    fake = Fake(music_root, monkeypatch)
    monkeypatch.setattr(core.settings, "external_library_ids", "lib1")
    monkeypatch.setattr(media, "search_external", lambda title, limit=25: [candidate(title="New Song", artist="Band", duration_ms=200500)])
    slug = listen.create_playlist("Mix")["slug"]
    out = listen.add_video(slug, "vid00000001", lambda *a: None)
    assert "from your library" in out and fake.downloads == 0
    with db.get_conn() as conn:
        assert [r["source"] for r in db.playlist_items_for(conn, slug)] == ["external"]


def test_a_fingerprint_match_after_download_uses_the_library_copy_and_removes_the_fresh_file(
    music_root, candidate, monkeypatch
):
    Fake(music_root, monkeypatch)
    monkeypatch.setattr(fingerprint, "available", lambda: True)
    monkeypatch.setattr(fingerprint, "pool_fingerprint", lambda vid, path: [1, 2, 3])
    monkeypatch.setattr(
        fingerprint, "best_library_match",
        lambda fp, ms: fingerprint.LibraryMatch(candidate=candidate(item_id="lib-9"), similarity=None),
    )
    slug = listen.create_playlist("Mix")["slug"]
    out = listen.add_video(slug, "vid00000001", lambda *a: None)
    assert "from your library" in out
    assert not list((music_root / "pool").glob("*.mp3"))
    with db.get_conn() as conn:
        assert db.get_pool_track(conn, "vid00000001") is None
        assert [r["server_item_id"] for r in db.playlist_items_for(conn, slug)] == ["lib-9"]


def test_a_failed_fingerprint_check_just_keeps_the_download(music_root, monkeypatch):
    Fake(music_root, monkeypatch)
    monkeypatch.setattr(fingerprint, "available", lambda: True)

    def boom(*a):
        raise fingerprint.FingerprintError("fpcalc died")

    monkeypatch.setattr(fingerprint, "pool_fingerprint", boom)
    slug = listen.create_playlist("Mix")["slug"]
    assert "downloaded" in listen.add_video(slug, "vid00000001", lambda *a: None)


def test_a_failed_download_is_reported_and_adds_nothing(music_root, monkeypatch):
    Fake(music_root, monkeypatch, fail=True)
    slug = listen.create_playlist("Mix")["slug"]
    with pytest.raises(listen.AddError):
        listen.add_video(slug, "vid00000001", lambda *a: None)
    with db.get_conn() as conn:
        assert db.playlist_items_for(conn, slug) == []


def test_a_bad_video_id_is_refused_before_anything_runs(music_root, monkeypatch):
    fake = Fake(music_root, monkeypatch)
    slug = listen.create_playlist("Mix")["slug"]
    with pytest.raises(listen.AddError):
        listen.add_video(slug, "x; rm -rf /", lambda *a: None)
    assert fake.downloads == 0


def test_the_job_records_each_phase_and_the_outcome(music_root, monkeypatch):
    Fake(music_root, monkeypatch)
    slug = listen.create_playlist("Mix")["slug"]
    with db.get_conn() as conn:
        job_id = db.create_job(conn, url="add:vid00000001", slug=slug)
    listen.run_add_job(job_id, slug, "vid00000001")
    with db.get_conn() as conn:
        view = listen.job_view(db.get_job(conn, job_id))
    assert view["status"] == "added" and view["video_id"] == "vid00000001"
    assert "Added to Mix" in view["message"]


def test_a_failed_job_ends_as_error_with_the_reason(music_root, monkeypatch):
    Fake(music_root, monkeypatch, fail=True)
    slug = listen.create_playlist("Mix")["slug"]
    with db.get_conn() as conn:
        job_id = db.create_job(conn, url="add:vid00000001", slug=slug)
    listen.run_add_job(job_id, slug, "vid00000001")
    with db.get_conn() as conn:
        view = listen.job_view(db.get_job(conn, job_id))
    assert view["status"] == "error" and "download" in view["message"]


# --- recommendations -------------------------------------------------------------------


def rec_song(vid, title, artist="Band", ms=200000):
    return {"kind": "song", "id": f"yt:{vid}", "source": "youtube", "video_id": vid, "title": title,
            "artist": artist, "album": None, "duration_ms": ms, "art": None}


@pytest.fixture
def seeded_playlist(music_root, pool_track):
    pool_track(video_id="seed0000001", title="Seed One", artist="Band")
    pool_track(video_id="seed0000002", title="Seed Two", artist="Band")
    slug = listen.create_playlist("Mix")["slug"]
    with db.get_conn() as conn:
        db.append_playlist_item(conn, slug, {"source": "pool", "video_id": "seed0000001"})
        db.append_playlist_item(conn, slug, {"source": "pool", "video_id": "seed0000002"})
    listen._rec_cache.clear()
    return slug


def test_songs_several_radios_agree_on_rank_first(seeded_playlist, monkeypatch):
    radios = {
        "seed0000001": [rec_song("solo0000001", "Solo A"), rec_song("both0000001", "Both")],
        "seed0000002": [rec_song("both0000001", "Both"), rec_song("solo0000002", "Solo B")],
    }
    monkeypatch.setattr(ytmusic, "related", lambda vid: radios[vid])
    out = listen.recommend(seeded_playlist)["songs"]
    assert out[0]["title"] == "Both"
    assert {s["title"] for s in out} == {"Both", "Solo A", "Solo B"}


def test_songs_already_in_the_playlist_are_never_suggested(seeded_playlist, monkeypatch):
    monkeypatch.setattr(
        ytmusic, "related",
        lambda vid: [rec_song("seed0000002", "Seed Two"), rec_song("dupe0000001", "Seed One (Official Audio)"),
                     rec_song("new00000001", "Brand New")],
    )
    assert [s["title"] for s in listen.recommend(seeded_playlist)["songs"]] == ["Brand New"]


def test_a_suggested_song_you_own_is_marked_in_library(seeded_playlist, monkeypatch):
    with db.get_conn() as conn:
        db.upsert_library_fingerprint(
            conn, item_id="b" * 32, server_path="/m/x.flac", title="Brand New", artist="Band",
            duration_ms=200100, container="flac", fingerprint=b"\x00\x00\x00\x00", error=None,
        )
    monkeypatch.setattr(ytmusic, "related", lambda vid: [rec_song("new00000001", "Brand New")])
    song = listen.recommend(seeded_playlist)["songs"][0]
    assert song["owned"] and song["item_id"] == "b" * 32


def test_batches_are_cached_and_refresh_shows_new_songs(seeded_playlist, monkeypatch):
    calls = []
    pool_of_songs = [rec_song(f"song{i:07d}", f"Song {i}") for i in range(40)]

    def radio(vid):
        calls.append(vid)
        return pool_of_songs

    monkeypatch.setattr(ytmusic, "related", radio)
    first = listen.recommend(seeded_playlist)
    n = len(calls)
    assert listen.recommend(seeded_playlist)["cached"] and len(calls) == n
    second = listen.recommend(seeded_playlist, refresh=True)
    assert not set(s["video_id"] for s in first["songs"]) & set(s["video_id"] for s in second["songs"])


def test_a_playlist_of_library_songs_is_seeded_by_name(music_root, monkeypatch):
    slug = listen.create_playlist("Mix")["slug"]
    monkeypatch.setattr(media, "get_track", lambda i: media.Track(item_id=i, path="/m/l.flac", title="Lib Song", artist="Band",
                                                                       album=None, duration_ms=None, art_id=i))
    listen.add_library_item(slug, "a" * 32)
    listen._rec_cache.clear()
    monkeypatch.setattr(ytmusic, "find_video", lambda title, artist: "found000001")
    monkeypatch.setattr(ytmusic, "related", lambda vid: [rec_song("new00000001", "Brand New")] if vid == "found000001" else [])
    assert [s["title"] for s in listen.recommend(slug)["songs"]] == ["Brand New"]


def test_recommendations_fail_clearly(music_root, seeded_playlist, monkeypatch):
    empty = listen.create_playlist("Empty")["slug"]
    with pytest.raises(listen.AddError):
        listen.recommend(empty)
    with pytest.raises(KeyError):
        listen.recommend("nope")

    def down(vid):
        raise ytmusic.SearchFailed("offline")

    monkeypatch.setattr(ytmusic, "related", down)
    with pytest.raises(listen.AddError):
        listen.recommend(seeded_playlist)
