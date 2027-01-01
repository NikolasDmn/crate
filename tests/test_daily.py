from __future__ import annotations

from datetime import date

import httpx
import pytest

from crate import daily
from crate.config import settings
from crate.daily import Song


def song(artist, title, family=None, plays=0, score=0.0):
    return Song(artist=artist, title=title, plays=plays, score=score, family=family)


def test_norm_makes_the_same_song_equal():
    assert daily.key("Artist", "Song (feat. X)") == daily.key("ARTIST", "song [Remastered]")
    assert daily.key("A", "Don't Stop!") == daily.key("a", "Dont stop")


def test_family_of_uses_first_matching_tag():
    assert daily.family_of(["seen live", "Hip-Hop", "rock"]) == "Rap"
    assert daily.family_of(["j-pop", "pop"]) == "Japanese"
    assert daily.family_of(["seen live"]) is None


def test_buckets_need_a_tenth_of_listening_and_cap_at_three():
    heard = [
        song("a", "1", "Rap", 50),
        song("b", "2", "Rock", 30),
        song("c", "3", "Pop", 12),
        song("d", "4", "Jazz", 5),
        song("e", "5", "Metal", 3),
    ]
    assert daily.pick_buckets(heard) == ["Rap", "Rock", "Pop"]
    assert daily.pick_buckets(heard, max_mixes=2) == ["Rap", "Rock"]
    assert daily.pick_buckets([]) == []


def _world():
    heard = [song(f"rapper{i % 40}", f"hit{i}", "Rap", 100 - i) for i in range(80)]
    library = [song(f"rapper{i % 40}", f"deep{i}", None) for i in range(60)]
    library += [song(h.artist, h.title) for h in heard]  # the library has what he plays
    library += [song("rapper1", "hit1")]  # already heard: not a barely-played pick
    library += [song("stranger", "x")]  # artist outside the bucket
    recs = [song(f"new{i}", f"t{i}", "Rap", score=50 - i) for i in range(60)]
    recs += [song("rapper1", "hit1", "Rap", score=99)]  # already heard
    recs += [song("rapper2", "deep2", "Rap", score=99)]  # already in library
    return heard, library, recs


def test_mix_has_the_planned_split_and_respects_the_rules():
    heard, library, recs = _world()
    recent = {daily.key("rapper0", "hit0")}
    (mix,) = daily.build_mixes(
        heard=heard, library=library, recs=recs, recent=recent, day=date(2026, 12, 18)
    )
    by_kind = {k: [p for p in mix.picks if p.kind == k] for k in ("known", "library", "new")}
    assert len(mix.picks) == 50
    assert len(by_kind["known"]) == 25 and len(by_kind["library"]) == 12
    assert len(by_kind["new"]) == 13 and mix.picks[0].kind == "known"
    names = [(p.song.artist, p.song.title) for p in mix.picks]
    assert len(set(names)) == 50
    assert ("rapper0", "hit0") not in names  # heard this week
    assert ("stranger", "x") not in names
    assert ("rapper1", "hit1") not in [(p.song.artist, p.song.title) for p in by_kind["library"] + by_kind["new"]]
    assert ("rapper2", "deep2") not in [(p.song.artist, p.song.title) for p in by_kind["new"]]
    for kind in by_kind:
        per_artist = {}
        for p in by_kind[kind]:
            per_artist[p.song.artist] = per_artist.get(p.song.artist, 0) + 1
        assert max(per_artist.values()) <= 2


def test_same_day_same_mix_and_new_songs_are_capped():
    heard, library, recs = _world()
    args = dict(heard=heard, library=library, recs=recs, recent=set(), day=date(2026, 12, 18))
    a = daily.build_mixes(**args)
    b = daily.build_mixes(**args)
    assert [[(p.kind, p.song.title) for p in m.picks] for m in a] == [[(p.kind, p.song.title) for p in m.picks] for m in b]
    two = daily.build_mixes(**{**args, "heard": heard + [song(f"r{i}", f"g{i}", "Rock", 100 - i) for i in range(80)]}, new_cap=15)
    assert sum(1 for m in two for p in m.picks if p.kind == "new") <= 15


def test_missing_new_songs_are_filled_with_known_ones():
    heard, library, _ = _world()
    (mix,) = daily.build_mixes(heard=heard, library=library, recs=[], recent=set(), day=date(2026, 12, 18))
    assert len(mix.picks) == 50
    assert not [p for p in mix.picks if p.kind == "new"]


def test_resolve_skips_live_and_wrong_length(monkeypatch):
    hits = [
        {"videoId": "live", "title": "Song (Live)", "duration_seconds": 200},
        {"videoId": "long", "title": "Song", "duration_seconds": 400},
        {"videoId": "ok", "title": "Song", "duration_seconds": 201},
    ]
    monkeypatch.setattr(daily.ytmusic, "search_songs", lambda q, limit=5: hits)
    assert daily.resolve_video(Song("A", "Song", duration_ms=200000)) == "ok"
    monkeypatch.setattr(daily.ytmusic, "search_songs", lambda q, limit=5: hits[:2])
    assert daily.resolve_video(Song("A", "Song", duration_ms=200000)) is None


def test_listenbrainz_parsing(monkeypatch):
    def handler(request: httpx.Request) -> httpx.Response:
        path = request.url.path
        if path.endswith("/recordings"):
            return httpx.Response(200, json={"payload": {"recordings": [
                {"artist_name": "A", "track_name": "T", "recording_mbid": "m1", "listen_count": 7},
                {"artist_name": None, "track_name": "x"},
            ]}})
        if "cf/recommendation" in path:
            return httpx.Response(200, json={"payload": {"mbids": [{"recording_mbid": "m2", "score": 3.5}]}})
        if "metadata/recording" in path:
            return httpx.Response(200, json={"m2": {
                "recording": {"name": "New", "length": 190000},
                "artist": {"name": "B"},
                "tag": {"recording": [], "artist": [{"tag": "trap", "count": 4}]},
            }})
        if path.endswith("/listens"):
            return httpx.Response(204)
        raise AssertionError(path)

    real = httpx.Client
    monkeypatch.setattr(
        httpx, "Client",
        lambda *a, **kw: real(*a, **{**kw, "transport": httpx.MockTransport(handler)}),
    )
    (top,) = daily.top_recordings("u", "quarter")
    assert (top.artist, top.title, top.mbid, top.plays) == ("A", "T", "m1", 7)
    assert daily.recommendations("u") == [("m2", 3.5)]
    got = daily.lookup(["m2"])["m2"]
    assert (got.artist, got.title, got.duration_ms, got.family) == ("B", "New", 190000, "Rap")
    assert daily.recent_keys("u") == set()


def test_plan_needs_a_user(monkeypatch):
    monkeypatch.setattr(settings, "listenbrainz_user", "")
    with pytest.raises(daily.DailyFailed):
        daily.plan()


def _mock_lb(monkeypatch, handler):
    real = httpx.Client
    monkeypatch.setattr(
        httpx, "Client",
        lambda *a, **kw: real(*a, **{**kw, "transport": httpx.MockTransport(handler)}),
    )


def test_heard_songs_falls_back_when_quarter_is_empty(monkeypatch):
    asked = []

    def handler(request):
        rng = request.url.params["range"]
        asked.append(rng)
        if rng == "this_year":
            return httpx.Response(200, json={"payload": {"recordings": [
                {"artist_name": "A", "track_name": "T", "listen_count": 3}]}})
        return httpx.Response(204)

    _mock_lb(monkeypatch, handler)
    assert [s.title for s in daily.heard_songs("u")] == ["T"]
    assert asked == ["quarter", "this_year"]


def test_weekly_playlists_give_recording_mbids(monkeypatch):
    def handler(request):
        path = request.url.path
        if path.endswith("/playlists/createdfor"):
            return httpx.Response(200, json={"playlists": [
                {"playlist": {"identifier": "https://listenbrainz.org/playlist/p1"}}]})
        if path.endswith("/playlist/p1"):
            return httpx.Response(200, json={"playlist": {"track": [
                {"identifier": ["https://musicbrainz.org/recording/m1"]},
                {"identifier": "https://musicbrainz.org/recording/m2"},
                {"identifier": []},
            ]}})
        raise AssertionError(path)

    _mock_lb(monkeypatch, handler)
    got = daily.weekly_playlists("u")
    assert [m for m, _ in got] == ["m1", "m2"]
    assert got[0][1] > got[1][1]


def test_radio_candidates_carry_video_ids(monkeypatch):
    monkeypatch.setattr(daily.ytmusic, "find_video", lambda t, a: "seed")
    monkeypatch.setattr(daily.ytmusic, "related", lambda v, n: [
        {"artist": "New", "title": "Song", "video_id": "vid1", "duration_ms": 1000}])
    out = daily.radio_candidates([song("A", "T", "Rap", 5), song("B", "U", "Rock", 5)], ["Rap"], seeds=2)
    assert [(s.video_id, s.family) for s in out] == [("vid1", "Rap")]


def test_dropped_new_songs_are_replaced_from_the_reserve(monkeypatch):
    heard, library, recs = _world()
    (mix,) = daily.build_mixes(heard=heard, library=library, recs=recs, recent=set(), day=date(2026, 12, 18))
    assert len(mix.reserve) > 0
    bad = {p.song.title for p in mix.picks if p.kind == "new"}
    monkeypatch.setattr(settings, "listenbrainz_user", "u")
    monkeypatch.setattr(daily, "heard_songs", lambda u: heard)
    monkeypatch.setattr(daily, "lookup", lambda m: {})
    monkeypatch.setattr(daily, "recommendations", lambda u: [])
    monkeypatch.setattr(daily, "weekly_playlists", lambda u: [])
    monkeypatch.setattr(daily, "radio_candidates", lambda h, f: recs)
    monkeypatch.setattr(daily, "library_songs", lambda: library)
    monkeypatch.setattr(daily, "recent_keys", lambda u: set())
    monkeypatch.setattr(daily, "resolve_video", lambda s: None if s.title in bad else f"v-{s.title}")
    (planned,) = daily.plan(day=date(2026, 12, 18))
    new = [p for p in planned.picks if p.kind == "new"]
    assert new and all(p.song.title not in bad for p in new)
    assert len(planned.picks) >= 45


def test_short_mix_is_topped_up_with_library_songs():
    heard = [song(f"r{i % 40}", f"h{i}", "Rap", 50 - i % 40) for i in range(40)]
    library = [song(f"r{i % 40}", f"d{i}") for i in range(120)] + [song(h.artist, h.title) for h in heard]
    (mix,) = daily.build_mixes(heard=heard, library=library, recs=[], recent=set(), day=date(2026, 12, 18))
    assert len(mix.picks) == 50
