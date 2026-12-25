"""One bad reply from ListenBrainz must not sink the day's mixes."""

from __future__ import annotations

import httpx
import pytest

from crate import daily
from crate.config import settings


@pytest.fixture
def lb(monkeypatch):
    """A scripted ListenBrainz: set `handler`, read `calls`."""
    state = {"calls": [], "handler": None}

    def handle(request: httpx.Request) -> httpx.Response:
        state["calls"].append(request.url.path)
        return state["handler"](request)

    real = httpx.Client
    monkeypatch.setattr(
        httpx, "Client",
        lambda *a, **kw: real(*a, **{**kw, "transport": httpx.MockTransport(handle)}),
    )
    monkeypatch.setattr(daily, "_sleep", lambda s: None, raising=False)
    return state


@pytest.mark.parametrize(
    "bad",
    [
        httpx.Response(200, text="<html>busy</html>"),
        httpx.Response(200, text=""),
        httpx.Response(502, text="bad gateway"),
        httpx.Response(429, text="slow down"),
    ],
)
def test_a_passing_hiccup_is_retried(lb, bad):
    replies = [bad, httpx.Response(200, json={"ok": True})]
    lb["handler"] = lambda request: replies.pop(0)
    assert daily._get("/x") == {"ok": True}


def test_gives_up_after_a_few_tries_and_says_what_came_back(lb):
    lb["handler"] = lambda request: httpx.Response(200, text="<html>maintenance</html>")
    with pytest.raises(daily.DailyFailed, match="maintenance"):
        daily._get("/x")
    assert len(lb["calls"]) == 3


def test_a_refusal_is_not_retried(lb):
    lb["handler"] = lambda request: httpx.Response(404, text="no such user")
    with pytest.raises(daily.DailyFailed):
        daily._get("/x")
    assert len(lb["calls"]) == 1


@pytest.mark.parametrize("broken", ["/cf/recommendation", "/listens", "/createdfor"])
def test_an_extra_source_that_stays_broken_does_not_stop_the_plan(lb, monkeypatch, broken):
    def handler(request: httpx.Request) -> httpx.Response:
        path = request.url.path
        if broken in path:
            return httpx.Response(200, text="nope")
        if "/stats/user/" in path:
            return httpx.Response(200, json={"payload": {"recordings": [
                {"artist_name": "A", "track_name": "T", "recording_mbid": "m1", "listen_count": 9}]}})
        if "/metadata/recording" in path:
            return httpx.Response(200, json={"m1": {
                "recording": {"name": "T"}, "artist": {"name": "A"},
                "tag": {"recording": [{"tag": "rock", "count": 1}]}}})
        return httpx.Response(204)

    lb["handler"] = handler
    monkeypatch.setattr(settings, "listenbrainz_user", "nick")
    monkeypatch.setattr(daily, "library_songs", lambda: [daily.Song("A", "T", item_id="i", server_path="/a.flac")])
    monkeypatch.setattr(daily, "radio_candidates", lambda heard, families: [])
    assert [m.family for m in daily.plan(resolve=False)] == ["Rock"]
