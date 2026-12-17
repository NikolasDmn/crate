"""HTTP surface smoke tests.

Deliberately shallow but broad. Their job is to notice when a route stops
responding at all -- a refactor that removed a `db` helper once left the
index page returning 500 while the whole unit suite stayed green, because
nothing here actually rendered a page or called a route.
"""

from __future__ import annotations

import pytest

from crate import db


@pytest.fixture
def client(music_root):
    from fastapi.testclient import TestClient

    from crate.api import app

    with TestClient(app) as c:
        yield c


def test_health_reports_a_version(client):
    body = client.get("/health").json()
    assert body["status"] == "ok"
    assert body["version"]


def test_index_renders_when_empty(client):
    resp = client.get("/classic")
    assert resp.status_code == 200
    assert "CRATE" in resp.text


def test_index_renders_with_playlists_and_versioned_assets(client, playlist, pool_track):
    pool_track(video_id="v1")
    with db.get_conn() as conn:
        db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])

    resp = client.get("/classic")
    assert resp.status_code == 200
    assert "Mix" in resp.text
    # Cache-busted so an upgrade can't serve last version's JS to new markup.
    assert "/static/app.js?v=" in resp.text
    assert "/static/style.css?v=" in resp.text


@pytest.mark.parametrize("path", ["/playlists", "/health"])
def test_json_routes_respond(client, path):
    assert client.get(path).status_code == 200


def test_reconcile_preview_responds_without_a_server_configured(client):
    """No Jellyfin configured is not an error -- it just can't match."""
    body = client.get("/reconcile/preview").json()
    assert body["proposals"] == []
    assert body["ready_count"] == 0


def test_reconcile_apply_rejects_a_stale_plan(client):
    resp = client.post(
        "/reconcile/apply", json={"plan_token": "not-a-real-token", "video_ids": ["v1"]}
    )
    assert resp.status_code == 409


def test_unknown_playlist_is_404_not_500(client):
    assert client.get("/playlists/nope/runs").status_code == 404
    assert client.delete("/playlists/nope").status_code == 404
