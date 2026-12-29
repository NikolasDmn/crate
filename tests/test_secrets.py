"""Keys must not reach logs or the page, and library file names must not run
as HTML."""

from __future__ import annotations

import logging
import re
from pathlib import Path

import httpx
import pytest

from crate import listen_api, maloja, media, navidrome, upgrades
from crate.config import settings

WEB = Path(__file__).resolve().parents[1] / "crate" / "web"


def _refuse(request):
    return httpx.Response(403)


@pytest.fixture
def refused(monkeypatch):
    """Every HTTP call answers 403."""
    real = httpx.Client
    transport = httpx.MockTransport(_refuse)
    monkeypatch.setattr(httpx, "Client", lambda *a, **kw: real(*a, **{**kw, "transport": transport}))
    monkeypatch.setattr(httpx, "get", lambda url, **kw: real(transport=transport).get(url, **kw))
    monkeypatch.setattr(httpx, "post", lambda url, **kw: real(transport=transport).post(url, **kw))


def test_a_maloja_error_does_not_carry_the_key(refused, monkeypatch):
    monkeypatch.setattr(settings, "maloja_url", "http://maloja.example")
    monkeypatch.setattr(settings, "maloja_api_key", "SECRETKEY")
    with pytest.raises(maloja.MalojaError) as err:
        maloja.track_charts()
    assert "SECRETKEY" not in str(err.value) and "403" in str(err.value)
    assert err.value.__cause__ is None and err.value.__suppress_context__


def test_a_navidrome_error_does_not_carry_the_login(refused, monkeypatch):
    monkeypatch.setattr(settings, "navidrome_url", "http://nd.example")
    monkeypatch.setattr(settings, "navidrome_username", "u")
    monkeypatch.setattr(settings, "navidrome_password", "p")
    with pytest.raises(media.LookupFailed) as err:
        navidrome._get("ping.view")
    assert not re.search(r"[?&](t|s)=[0-9a-f]", str(err.value))


def test_a_failed_digest_does_not_log_the_webhook(refused, music_root, monkeypatch, caplog):
    monkeypatch.setattr(settings, "discord_webhook_url", "https://discord.com/api/webhooks/1/SECRETTOKEN")
    monkeypatch.setattr(upgrades, "overview", lambda: {
        "picks": [{"video_id": "v", "title": "T", "artist": "A", "plays_all": 12}], "candidates": []})
    with caplog.at_level(logging.INFO):
        assert upgrades.digest(["v"]) is False
    assert "SECRETTOKEN" not in caplog.text


def test_request_urls_are_not_logged(caplog):
    caplog.set_level(logging.INFO)  # what LOG_LEVEL=INFO does in the app
    # httpx logs every full URL at INFO, keys in the query included.
    assert logging.getLogger("httpx").getEffectiveLevel() >= logging.WARNING


def test_album_ref_cannot_reach_other_server_paths(monkeypatch):
    called = []
    monkeypatch.setattr(media, "album_detail", lambda i: called.append(i))
    for ref in ("lib:..", "lib:abc?x=1", "lib:a/b"):
        with pytest.raises(Exception) as err:
            listen_api.album(ref)
        assert getattr(err.value, "status_code", None) == 404
    assert called == []


def test_the_page_never_builds_html_from_data():
    source = (WEB / "static" / "listen" / "app.js").read_text()
    assert not re.findall(r"innerHTML\s*=\s*`[^`]*\$\{", source)
