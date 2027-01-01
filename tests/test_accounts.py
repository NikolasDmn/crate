"""Personal accounts: who may see and change what, and the upgrade from a
single-user database."""

from __future__ import annotations

import sqlite3
import time

import httpx
import jwt
import pytest

from crate import accounts, auth_api, core, db, fingerprint, jellyfin, media, navidrome
from crate.config import settings

NICK = media.Account(id="owner-id", name="nick", admin=True)
ANA = media.Account(id="ana-id", name="Ana")
BEN = media.Account(id="ben-id", name="Ben")
PEOPLE = [NICK, ANA, BEN]


@pytest.fixture
def server(music_root, monkeypatch):
    monkeypatch.setattr(settings, "media_server", "jellyfin")
    monkeypatch.setattr(settings, "jellyfin_user_id", "owner-id")
    monkeypatch.setattr(media, "is_configured", lambda: True)
    monkeypatch.setattr(media, "trigger_scan", lambda: None)
    monkeypatch.setattr(media, "native_playlists", lambda: False)
    monkeypatch.setattr(media, "list_accounts", lambda include_disabled=False: PEOPLE)
    monkeypatch.setattr(
        media, "sign_in",
        lambda name, pw, private_ids: next((a for a in PEOPLE if a.name == name and pw == "right"), None),
    )
    accounts.forget_accounts()
    auth_api._failures.clear()
    yield
    accounts.forget_accounts()


def _client(**kw):
    from fastapi.testclient import TestClient

    from crate.api import app

    return TestClient(app, **kw)


def _signed_in(name):
    client = _client()
    assert client.post("/auth/login", json={"username": name, "password": "right"}).status_code == 200
    return client


@pytest.fixture
def server_mode(server, monkeypatch):
    monkeypatch.setattr(settings, "auth_mode", "server")


def test_off_by_default_needs_no_sign_in(server):
    client = _client()
    assert client.get("/listen/api/playlists").status_code == 200
    assert client.get("/auth/me").json()["mode"] == "off"


def test_everything_needs_a_sign_in(server_mode):
    client = _client()
    for path in ("/playlists", "/listen/api/playlists", "/listen/api/adds", "/events",
                 "/listen/api/stream/abcdefgh12", "/openapi.json", "/reconcile/preview"):
        assert client.get(path).status_code == 401, path
    page = client.get("/", headers={"accept": "text/html"}, follow_redirects=False)
    assert page.status_code == 303 and page.headers["location"] == "/login"
    assert client.get("/health").status_code == 200
    assert client.get("/login").status_code == 200


def test_wrong_password_and_too_many_tries(server_mode):
    client = _client()
    body = {"username": "Ben", "password": "wrong"}
    codes = [client.post("/auth/login", json=body).status_code for _ in range(9)]
    assert codes == [401] * 8 + [429]


def test_an_empty_password_is_refused(server_mode, monkeypatch):
    monkeypatch.setattr(media, "sign_in", lambda *a: pytest.fail("must not ask the server"))
    assert _client().post("/auth/login", json={"username": "Ana", "password": ""}).status_code == 401


def test_cookie_is_http_only_and_only_its_hash_is_stored(server_mode):
    client = _client()
    r = client.post("/auth/login", json={"username": "Ana", "password": "right"})
    cookie = r.headers["set-cookie"].lower()
    assert "httponly" in cookie and "samesite=lax" in cookie
    token = client.cookies[accounts.COOKIE]
    with db.get_conn() as conn:
        stored = [r["token_hash"] for r in conn.execute("SELECT token_hash FROM sessions")]
    assert token not in stored and len(stored) == 1
    client.post("/auth/logout")
    client.cookies.set(accounts.COOKIE, token)
    assert client.get("/playlists").status_code == 401


def test_each_person_sees_only_their_own_playlists(server_mode):
    ana, ben, nick = _signed_in("Ana"), _signed_in("Ben"), _signed_in("nick")
    slug = ana.post("/listen/api/playlists", json={"title": "Chill"}).json()["slug"]
    other = ben.post("/listen/api/playlists", json={"title": "Chill"}).json()["slug"]
    assert slug != other
    for client in (ben, nick):
        assert client.get(f"/listen/api/playlists/{slug}/tracks").status_code == 404
        assert client.get(f"/listen/api/playlists/{slug}/recommendations").status_code == 404
        assert client.post(f"/listen/api/playlists/{slug}/add", json={"video_id": "vid00000001"}).status_code == 404
        assert client.get(f"/playlists/{slug}/runs").status_code == 404
        assert client.get(f"/playlists/{slug}/cover").status_code == 404
        assert client.post(f"/playlists/{slug}/sync", json={"enabled": False}).status_code == 404
        assert client.post(f"/playlists/{slug}/interval", json={"hours": 1}).status_code == 404
        assert client.post(f"/playlists/{slug}/check").status_code == 404
        assert client.delete(f"/playlists/{slug}").status_code == 404
    assert [p["slug"] for p in ana.get("/playlists").json()] == [slug]
    assert nick.get("/listen/api/playlists").json() == []
    assert ana.delete(f"/playlists/{slug}").status_code == 200


def test_jobs_and_events_stay_with_their_person(server_mode):
    from crate.api import _may_see

    ana, ben = _signed_in("Ana"), _signed_in("Ben")
    slug = ana.post("/listen/api/playlists", json={"title": "Gym"}).json()["slug"]
    with db.get_conn() as conn:
        job = db.create_job(conn, url=f"{db.ADD_JOB_PREFIX}vid00000001", slug=slug, owner="ana-id")
    assert ana.get(f"/jobs/{job}").status_code == 200
    assert ben.get(f"/jobs/{job}").status_code == 404
    assert [a["job_id"] for a in ana.get("/listen/api/adds").json()] == [job]
    assert ben.get("/listen/api/adds").json() == []
    hers, his = accounts.viewer_for(ANA), accounts.viewer_for(BEN)
    for event in ({"type": "playlist", "slug": slug}, {"type": "add", "job_id": job},
                  {"type": "job", "id": job, "slug": None}):
        assert _may_see(hers, event) and not _may_see(his, event)


def test_admin_only_actions(server_mode):
    ben = _signed_in("Ben")
    for method, path in (("get", "/reconcile/preview"), ("post", "/jellyfin/scan"),
                         ("post", "/fingerprint/index"), ("get", "/listen/api/upgrades")):
        assert getattr(ben, method)(path).status_code == 403, path
    assert _signed_in("nick").get("/listen/api/upgrades").status_code == 200


def test_a_removed_user_is_signed_out(server_mode, monkeypatch):
    ben = _signed_in("Ben")
    monkeypatch.setattr(media, "list_accounts", lambda include_disabled=False: [NICK, ANA])
    accounts.forget_accounts()
    assert ben.get("/playlists").status_code == 401


def test_cross_site_posts_are_refused(server_mode):
    ana = _signed_in("Ana")
    r = ana.post("/listen/api/playlists", json={"title": "x"}, headers={"origin": "https://evil.example"})
    assert r.status_code == 403
    assert ana.get("/playlists").json() == []


@pytest.fixture
def proxy_mode(server, monkeypatch):
    monkeypatch.setattr(settings, "auth_mode", "proxy")
    monkeypatch.setattr(settings, "auth_trusted_proxies", "10.0.0.0/24")


def test_the_proxy_header_is_believed_only_from_the_proxy(proxy_mode):
    header = {"X-authentik-username": "ana"}
    trusted = _client(client=("10.0.0.5", 1))
    assert trusted.get("/auth/me", headers=header).json()["name"] == "Ana"
    assert trusted.get("/playlists").status_code == 403
    assert trusted.get("/playlists", headers={"X-authentik-username": "stranger"}).status_code == 403
    for peer in ("10.0.1.5", "203.0.113.9"):
        outside = _client(client=(peer, 1))
        forged = {**header, "X-Forwarded-For": "10.0.0.5"}
        assert outside.get("/playlists", headers=forged).status_code == 403


def test_header_means_nothing_in_server_mode(server_mode):
    client = _client()
    assert client.get("/playlists", headers={"X-authentik-username": "nick"}).status_code == 401


@pytest.mark.parametrize("change", [
    {"auth_mode": "proxy", "auth_trusted_proxies": ""},
    {"auth_mode": "server", "jellyfin_native_playlists": False},
    {"auth_mode": "yes"},
])
def test_refuses_to_start_half_configured(server, monkeypatch, change):
    for key, value in change.items():
        monkeypatch.setattr(settings, key, value)
    with pytest.raises(RuntimeError):
        accounts.check_config()


OLD_PLAYLISTS = """
CREATE TABLE playlists (
    yt_id TEXT PRIMARY KEY, slug TEXT UNIQUE NOT NULL, title TEXT NOT NULL, url TEXT NOT NULL,
    synced INTEGER NOT NULL DEFAULT 0, interval_hours REAL, last_checked TEXT, created_at TEXT NOT NULL);
INSERT INTO playlists VALUES ('PL1', 'mix', 'Mix', 'http://x', 1, 6.0, '2026-01-02', '2026-01-01');
"""


def test_an_old_database_keeps_every_playlist_for_the_server_owner(tmp_path, monkeypatch):
    monkeypatch.setattr(settings, "music_root", tmp_path)
    settings.ensure_dirs()
    old = sqlite3.connect(settings.db_path)
    old.executescript(OLD_PLAYLISTS)
    old.close()
    db.init_db()
    db.init_db()
    with db.get_conn() as conn:
        p = db.get_playlist_by_slug(conn, "mix")
        assert (p.owner, p.yt_id, p.synced, p.interval_hours, p.last_checked) == ("", "PL1", True, 6.0, "2026-01-02")
        # The same YouTube playlist can now belong to a second person.
        db.upsert_playlist(conn, yt_id="PL1", slug="mix-2", title="Mix", url="http://x", owner="ana-id")
        assert len(db.list_playlists(conn)) == 2
        assert [x.slug for x in db.list_playlists(conn, "")] == ["mix"]
    kept = sqlite3.connect(settings.state_dir / "state.db.pre-accounts")
    assert kept.execute("SELECT slug FROM playlists").fetchall() == [("mix",)]
    kept.close()


def test_one_persons_removal_keeps_a_song_another_still_has(server, pool_track, monkeypatch):
    monkeypatch.setattr(media, "other_playlist_filenames", lambda slugs: set())
    monkeypatch.setattr(media, "favourite_filenames", lambda: set())
    path = pool_track(video_id="a")
    with db.get_conn() as conn:
        for slug, owner in (("mine", ""), ("hers", "ana-id")):
            db.create_local_playlist(conn, slug=slug, title=slug, owner=owner)
            db.append_playlist_item(conn, slug, {"source": "pool", "video_id": "a"})
    core.remove_playlist("mine", purge=True)
    assert path.exists()
    core.remove_playlist("hers", purge=True)
    assert not path.exists()


def test_daily_mix_names_are_kept_for_the_server_owner(music_root):
    with db.get_conn() as conn:
        assert db.unique_slug(conn, "daily-mix-1", "ana-id") == "my-daily-mix-1"
        assert db.unique_slug(conn, "daily-mix-1", "") == "daily-mix-1"


def _mock_http(monkeypatch, handler):
    real = httpx.Client
    monkeypatch.setattr(
        httpx, "Client", lambda *a, **kw: real(*a, **{**kw, "transport": httpx.MockTransport(handler)})
    )


def test_jellyfin_sign_in_hides_old_playlists_and_keeps_no_token(music_root, monkeypatch):
    monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
    seen = []

    def handler(request):
        seen.append((request.url.path, request.headers["authorization"], request.content))
        if request.url.path == "/Users/AuthenticateByName":
            return httpx.Response(200, json={"AccessToken": "tok", "User": {"Id": "u1", "Name": "nick"}})
        return httpx.Response(204)

    _mock_http(monkeypatch, handler)
    account = jellyfin.sign_in("nick", "pw", lambda a: ["p1"])
    assert account.id == "u1"
    assert [path for path, _, _ in seen] == ["/Users/AuthenticateByName", "/Playlists/p1", "/Sessions/Logout"]
    assert b'"IsPublic":false' in seen[1][2].replace(b" ", b"") and 'Token="tok"' in seen[1][1]


def test_jellyfin_makes_personal_playlists_private(server_mode, pool_track, monkeypatch):
    monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
    monkeypatch.setattr(settings, "jellyfin_api_key", "k")
    with db.get_conn() as conn:
        db.create_local_playlist(conn, slug="hers", title="Hers", owner="ana-id")
    bodies = []

    def handler(request):
        if request.url.path == "/Items":
            return httpx.Response(200, json={"Items": [], "TotalRecordCount": 0})
        bodies.append(request.content)
        return httpx.Response(200, json={"Id": "new"})

    _mock_http(monkeypatch, handler)
    jellyfin._NAME_IDS["at"] = 0.0
    jellyfin.sync_playlist("hers", "Hers", [])
    assert b"ana-id" in bodies[0] and b'"IsPublic":false' in bodies[0].replace(b" ", b"")


def test_navidrome_hands_a_playlist_to_its_owner(server_mode, monkeypatch):
    with db.get_conn() as conn:
        db.create_local_playlist(conn, slug="chill", title="Chill", owner="ana-id")
    calls = []

    def native(method, path, **kw):
        calls.append((method, path, kw.get("json")))
        return [
            {"id": "1", "name": "Chill", "path": "/m/other/chill-2.m3u", "ownerId": "x"},
            {"id": "2", "name": "Chill", "path": "/m/playlists/chill.m3u", "ownerId": "admin"},
        ] if method == "GET" else {}

    monkeypatch.setattr(navidrome, "_native", native)
    assert navidrome.find_playlist_for_slug("chill") == "2"
    navidrome.assign_owner("chill")
    assert calls[-1] == ("PUT", "/api/playlist/2", {"ownerId": "ana-id", "public": False})


def test_navidrome_ignores_a_users_own_file_of_the_same_name(server_mode, monkeypatch):
    with db.get_conn() as conn:
        db.create_local_playlist(conn, slug="chill", title="Chill", owner="ana-id")
    listing = [{"id": "1", "name": "Chill", "path": "/m/Mixes/chill.m3u", "ownerId": "x"}]
    calls = []

    def native(method, path, **kw):
        calls.append(method)
        return listing

    monkeypatch.setattr(navidrome, "_native", native)
    navidrome.assign_owner("chill")
    navidrome.forget_playlist("chill")
    assert navidrome.find_playlist_for_slug("chill") is None
    assert set(calls) == {"GET"}


def test_navidrome_takes_a_reused_name_back_for_the_server_owner(server_mode, monkeypatch):
    monkeypatch.setattr(settings, "media_server", "navidrome")
    monkeypatch.setattr(settings, "navidrome_username", "nick")
    with db.get_conn() as conn:
        db.create_local_playlist(conn, slug="chill", title="Chill")
    calls = []

    def native(method, path, **kw):
        calls.append((method, kw.get("json")))
        if path == "/api/user":
            return [{"id": "owner-id", "userName": "nick", "isAdmin": True}]
        return [{"id": "1", "name": "Chill", "path": "/m/playlists/chill.m3u", "ownerId": "ana-id"}]

    monkeypatch.setattr(navidrome, "_native", native)
    navidrome.assign_owner("chill")
    assert calls[-1] == ("PUT", {"ownerId": "owner-id", "public": False})


def test_a_song_the_owner_cannot_see_is_not_read_as_removed(server_mode, monkeypatch):
    monkeypatch.setattr(jellyfin, "_get_json", lambda path, params, **kw: {"Items": [{"Id": "a"}]})
    assert jellyfin._visible(["a", "hidden"], "ana-id") == ["a"]
    assert jellyfin._visible(["a", "hidden"], "owner-id") == ["a", "hidden"]


def test_a_playlist_is_only_hidden_once(server):
    with db.get_conn() as conn:
        db.create_local_playlist(conn, slug="old", title="Old")
        db.set_native_playlist(conn, "old", "p1", [])
    assert accounts.private_playlist_ids(NICK) == ["p1"]
    accounts.mark_private("p1")
    assert accounts.private_playlist_ids(NICK) == []


def test_parallel_guesses_cannot_pass_the_limit():
    from concurrent.futures import ThreadPoolExecutor

    auth_api._failures.clear()
    with ThreadPoolExecutor(20) as pool:
        allowed = list(pool.map(lambda _: auth_api.take_try(("1.2.3.4", "nick")), range(100)))
    assert sum(allowed) == auth_api._MAX_FAILURES
    auth_api._failures.clear()


TOKEN = "t" * 32


@pytest.mark.parametrize("mode", ["server", "proxy"])
def test_the_service_token_reads_playlists_and_nothing_else(server, monkeypatch, mode):
    monkeypatch.setattr(settings, "auth_mode", mode)
    monkeypatch.setattr(settings, "auth_trusted_proxies", "10.0.0.0/24")
    monkeypatch.setattr(settings, "auth_service_token", TOKEN)
    with db.get_conn() as conn:
        db.create_local_playlist(conn, slug="mine", title="Mine")
        db.create_local_playlist(conn, slug="hers", title="Hers", owner="ana-id")
    client = _client()
    head = {"X-Crate-Service-Token": TOKEN}
    assert [p["slug"] for p in client.get("/playlists", headers=head).json()] == ["mine"]
    refused = (401, 403)
    for method, path in (("get", "/listen/api/playlists"), ("get", "/playlists/mine/runs"),
                         ("get", "/events"), ("get", "/reconcile/preview"),
                         ("delete", "/playlists/mine"), ("post", "/fingerprint/index")):
        assert client.request(method, path, headers=head).status_code in refused, path
    for bad in ("x" * 32, TOKEN[:-1], ""):
        assert client.get("/playlists", headers={"X-Crate-Service-Token": bad}).status_code in refused


def test_no_service_token_unless_set_and_a_short_one_is_refused(server_mode, monkeypatch):
    assert _client().get("/playlists", headers={"X-Crate-Service-Token": ""}).status_code == 401
    monkeypatch.setattr(settings, "auth_service_token", "short")
    with pytest.raises(RuntimeError):
        accounts.check_config()


def test_fingerprint_status_is_open_and_names_no_files(server_mode, monkeypatch):
    monkeypatch.setitem(fingerprint._status, "last_error", "/music/private song.mp3: bad")
    res = _client().get("/fingerprint/status")
    assert res.status_code == 200
    assert res.json()["last_error"] == "see the crate log"
    assert "private song" not in res.text


JWT_SECRET = "k" * 64
ISSUER = "https://auth.example.com/application/o/crate/"


def _token(secret=JWT_SECRET, algorithm="HS256", **claims):
    body = {"iss": ISSUER, "aud": "cid", "exp": time.time() + 600, "preferred_username": "nick"}
    body.update(claims)
    return jwt.encode({k: v for k, v in body.items() if v is not None}, secret, algorithm)


@pytest.fixture
def jwt_mode(server, monkeypatch):
    monkeypatch.setattr(settings, "auth_mode", "proxy")
    monkeypatch.setattr(settings, "auth_jwt_secret", JWT_SECRET)
    monkeypatch.setattr(settings, "auth_jwt_issuer", ISSUER)
    monkeypatch.setattr(settings, "auth_jwt_audience", "cid")
    accounts.check_config()


def _jwt_get(token=None, peer="10.9.9.9", **headers):
    if token is not None:
        headers["X-authentik-jwt"] = token
    return _client(client=(peer, 1)).get("/playlists", headers=headers)


def test_a_genuine_token_signs_in_from_any_address(jwt_mode):
    with db.get_conn() as conn:
        db.create_local_playlist(conn, slug="mine", title="Mine")
        db.create_local_playlist(conn, slug="hers", title="Hers", owner="ana-id")
    res = _jwt_get(_token(), **{"X-authentik-username": "ana"})
    # The name inside the token counts, not the header.
    assert [p["slug"] for p in res.json()] == ["mine"]


@pytest.mark.parametrize("token", [
    None,
    "not-a-token",
    _token(secret="x" * 64),
    _token(algorithm="none", secret=None),
    _token(algorithm="HS512"),
    _token(iss="https://auth.example.com/application/o/other/"),
    _token(aud="other"),
    _token(exp=1),
    _token(exp=None),
    _token(preferred_username=None),
    _token(preferred_username="stranger"),
])
def test_a_bad_token_is_refused_even_with_a_name_header(jwt_mode, token):
    assert _jwt_get(token, **{"X-authentik-username": "nick"}).status_code == 403


def test_a_trusted_proxy_list_still_applies_with_tokens(jwt_mode, monkeypatch):
    monkeypatch.setattr(settings, "auth_trusted_proxies", "10.0.0.5")
    assert _jwt_get(_token()).status_code == 403
    assert _jwt_get(_token(), peer="10.0.0.5").status_code == 200


@pytest.mark.parametrize("name,value", [
    ("auth_jwt_secret", ""), ("auth_jwt_secret", "short"),
    ("auth_jwt_issuer", ""), ("auth_jwt_audience", ""),
])
def test_half_set_token_settings_refuse_to_start(jwt_mode, monkeypatch, name, value):
    monkeypatch.setattr(settings, name, value)
    monkeypatch.setattr(settings, "auth_trusted_proxies", "10.0.0.5")
    with pytest.raises(RuntimeError):
        accounts.check_config()
