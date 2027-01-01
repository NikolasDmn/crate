"""The phone app's side door: pairing, keys, and what a switched-off YouTube hides."""

from __future__ import annotations

import hashlib
import hmac
import sqlite3
import time

import pytest
from test_accounts import _client, _signed_in, server, server_mode  # noqa: F401

from crate import accounts, core, db, devices, keep, listen, media, scheduler, upgrade_requests
from crate.config import settings

VID = "abcdefghijk"


def _pair(client, name="Pixel"):
    code = client.post("/listen/api/devices/code").json()["code"]
    answer = _client().post("/app/api/pair", json={"code": code, "name": name})
    assert answer.status_code == 200
    return {"Authorization": f"Bearer {answer.json()['key']}"}


def test_a_code_works_once_and_gives_that_person_in(server_mode):
    ana = _signed_in("Ana")
    made = ana.post("/listen/api/devices/code").json()
    assert "server=http%3A%2F%2Ftestserver" in made["link"] and made["qr"].startswith("data:image/svg+xml")
    typed = made["code"].lower().replace("-", " ")
    phone = _client()
    key = phone.post("/app/api/pair", json={"code": typed, "name": "Pixel"}).json()["key"]
    assert phone.post("/app/api/pair", json={"code": typed}).status_code == 403
    about = phone.get("/app/api/about", headers={"Authorization": f"Bearer {key}"}).json()
    assert about["name"] == "Ana" and about["youtube"] is True
    # The key opens the app's routes and nothing else.
    assert phone.get("/listen/api/playlists", headers={"Authorization": f"Bearer {key}"}).status_code == 401


def test_no_key_no_entry_even_with_accounts_off(server):
    client = _client()
    assert client.get("/app/api/about").status_code == 401
    assert client.get("/app/api/about", headers={"Authorization": "Bearer nope"}).status_code == 401
    assert client.get("/app/api/about", headers=_pair(client)).status_code == 200


def test_codes_run_out_and_a_new_one_replaces_the_old(server_mode, monkeypatch):
    ana = _signed_in("Ana")
    first = ana.post("/listen/api/devices/code").json()["code"]
    second = ana.post("/listen/api/devices/code").json()["code"]
    assert devices.pair(first, "x") is None
    now = devices.time.time()
    monkeypatch.setattr(devices.time, "time", lambda: now + devices.CODE_SECONDS + 1)
    assert devices.pair(second, "x") is None


def test_guessing_codes_is_limited(server_mode):
    client = _client()
    answers = [client.post("/app/api/pair", json={"code": f"WRONG{i}"}).status_code for i in range(9)]
    assert answers == [403] * 8 + [429]


def test_phones_are_private_and_can_be_cut_off(server_mode):
    ana, ben = _signed_in("Ana"), _signed_in("Ben")
    key = _pair(ana)
    [phone] = ana.get("/listen/api/devices").json()
    assert phone["name"] == "Pixel"
    assert ben.get("/listen/api/devices").json() == []
    assert ben.delete(f"/listen/api/devices/{phone['id']}").status_code == 404
    assert ana.delete(f"/listen/api/devices/{phone['id']}").status_code == 200
    assert _client().get("/app/api/about", headers=key).status_code == 401


def test_someone_removed_from_the_server_loses_the_phone_too(server_mode, monkeypatch):
    key = _pair(_signed_in("Ana"))
    monkeypatch.setattr(media, "list_accounts", lambda include_disabled=False: [])
    accounts.forget_accounts()
    assert _client().get("/app/api/about", headers=key).status_code == 401


def test_a_phone_paired_without_accounts_is_nobody_once_they_are_on(server, monkeypatch):
    key = _pair(_client())
    monkeypatch.setattr(settings, "auth_mode", "server")
    assert _client().get("/app/api/about", headers=key).status_code == 401


def test_a_new_install_starts_without_youtube_and_an_update_keeps_it(tmp_path, monkeypatch):
    from crate import integrations

    monkeypatch.setattr(settings, "music_root", tmp_path / "new")
    db.init_db()
    assert not integrations.youtube() and not integrations.on("swap")

    monkeypatch.setattr(settings, "music_root", tmp_path / "old")
    settings.ensure_dirs()
    with sqlite3.connect(settings.db_path) as conn:
        conn.executescript(db.SCHEMA)
        conn.execute("DROP TABLE devices")
    db.init_db()
    assert integrations.youtube() and integrations.on("swap")
    assert (settings.state_dir / "state.db.pre-app").exists()
    integrations.switch("youtube", False)
    db.init_db()
    assert not integrations.youtube()


def test_every_extra_that_is_set_up_has_a_switch(server, monkeypatch):
    from crate import health, integrations, lidarr, maloja

    client = _client()
    url = "/listen/api/integrations"
    assert [s["name"] for s in client.get(url).json()["switches"]] == ["youtube"]
    monkeypatch.setattr(settings, "maloja_url", "http://maloja.test")
    monkeypatch.setattr(settings, "discord_webhook_url", "http://discord.test/hook")
    assert [(s["name"], s["on"]) for s in client.get(url).json()["switches"]] == [("youtube", True), ("maloja", True), ("discord", True)]
    assert maloja.configured() and not lidarr.configured()
    client.post(f"{url}/maloja", json={"on": False})
    client.post(f"{url}/discord", json={"on": False})
    assert not maloja.configured()
    monkeypatch.setattr(health.httpx, "post", lambda *a, **k: pytest.fail("sent a message"))
    assert health._tell("sync", "x") is False
    assert client.post(f"{url}/nope", json={"on": True}).status_code == 404
    client.post(f"{url}/maloja", json={"on": True})
    assert integrations.active("maloja")


def test_youtube_off_leaves_no_way_in(server, playlist, monkeypatch):
    client = _client()
    key = _pair(client)
    monkeypatch.setattr(listen.ytmusic, "search", lambda term: pytest.fail("asked YouTube"))
    monkeypatch.setattr(media, "search_listen", lambda term, limit=12: {"songs": [], "albums": [], "artists": []})
    assert client.post("/listen/api/integrations/youtube", json={"on": False}).json()["youtube"] is False
    assert client.get("/app/api/about", headers=key).json()["youtube"] is False
    assert client.get("/app/api/youtube/search?q=song", headers=key).status_code == 404
    assert client.post(f"/app/api/youtube/{VID}/keep", json={}, headers=key).status_code == 404
    assert client.get("/listen/api/search?q=song").json()["unavailable"] == []
    assert client.post("/jobs", json={"url": "https://youtube.com/playlist?list=x"}).status_code == 404
    assert client.post("/playlists/mix/check").status_code == 404
    monkeypatch.setattr(scheduler, "_run_check", lambda *a: pytest.fail("synced"))
    with db.get_conn() as conn:
        db.set_synced(conn, "mix", True)
    scheduler._check_due_playlists()


def test_only_admins_switch(server_mode):
    assert _signed_in("Ana").post("/listen/api/integrations/youtube", json={"on": False}).status_code == 403


def test_keeping_a_song_ends_with_its_id_on_the_server(server, pool_track, monkeypatch):
    client = _client()
    key = _pair(client)
    path = pool_track(VID, title="Late Song", artist="Someone")
    found: list = []
    scans: list = []
    monkeypatch.setattr(media, "search_listen", lambda term, limit=12: {"songs": found, "albums": [], "artists": []})
    monkeypatch.setattr(media, "trigger_scan", lambda: scans.append(1))
    keep._running.clear()

    def ask():
        return client.post(f"/app/api/youtube/{VID}/keep", json={}, headers=key).json()

    assert ask()["status"] == "downloading"  # the test client runs the work before the next request
    assert ask()["status"] == "scanning"
    assert ask()["status"] == "scanning" and len(scans) == 1
    found.append(media.Track("jf-9", f"/elsewhere/{path.name}", "Late Song", "Someone", None, 180000, "jf-9"))
    assert ask() == {"status": "ready", "item_id": "jf-9"}
    # Navidrome doesn't say where the file is.
    found[:] = [
        media.Track("other", "crate/x/Late Song.mp3", "Late Song", "Someone", None, 240000, "other"),
        media.Track("nd-9", "crate/x/Late Song.mp3", "Late Song", "Someone", None, 180900, "nd-9"),
    ]
    assert ask() == {"status": "ready", "item_id": "nd-9"}

    # On no playlist, but kept on purpose: a prune must leave it.
    monkeypatch.setattr(media, "is_configured", lambda: False)
    assert core.find_orphans() == ([], [])
    with pytest.raises(sqlite3.IntegrityError), db.get_conn() as conn:
        db.delete_pool_track(conn, VID)


def test_keeping_a_song_you_own_answers_with_your_copy(server, monkeypatch):
    client = _client()
    key = _pair(client)
    with db.get_conn() as conn:
        mine = db.upsert_external_track(conn, server_item_id="mine", server_path="/m/a.flac", title="A")
    monkeypatch.setattr(listen, "obtain", lambda vid, report: {"source": "external", "external_id": mine, "how": ""})
    keep._running.clear()
    client.post(f"/app/api/youtube/{VID}/keep", json={}, headers=key)
    assert client.post(f"/app/api/youtube/{VID}/keep", json={}, headers=key).json() == {"status": "ready", "item_id": "mine"}


def test_a_failed_keep_says_so_and_can_be_tried_again(server, monkeypatch):
    client = _client()
    key = _pair(client)

    def fail(vid, report):
        raise listen.AddError("YouTube didn't return that song.")

    monkeypatch.setattr(listen, "obtain", fail)
    keep._running.clear()
    url = f"/app/api/youtube/{VID}/keep"
    client.post(url, json={}, headers=key)
    assert client.post(url, json={}, headers=key).json() == {"status": "error", "error": "YouTube didn't return that song."}
    assert client.post(url, json={}, headers=key).json()["status"] == "downloading"


def test_a_wrong_setting_for_one_extra_does_not_stop_crate(server, monkeypatch):
    monkeypatch.setattr(settings, "listenbrainz_user", "someone")
    monkeypatch.setattr(settings, "daily_time", "breakfast")
    monkeypatch.setattr(scheduler, "_scheduler", None)
    running = scheduler.start()
    try:
        assert running.get_job("sync_check_poll") and not running.get_job("daily_mixes")
    finally:
        scheduler.shutdown()


def _want(vid=VID, plays=34):
    with db.get_conn() as conn:
        conn.execute("INSERT INTO play_counts (video_id, plays_all, plays_90d) VALUES (?, ?, ?)", (vid, plays, 5))
        db.insert_want(conn, vid, plays)


def test_upgrades_are_offered_only_with_maloja_and_only_to_admins(server_mode, monkeypatch):
    admin, ben = _pair(_signed_in("nick")), _pair(_signed_in("Ben"))
    phone = _client()

    def seen(key):
        return phone.get("/app/api/about", headers=key).json()["upgrades"], phone.get("/app/api/upgrades", headers=key).status_code

    assert seen(admin) == seen(ben) == (False, 404)
    monkeypatch.setattr(settings, "maloja_url", "http://maloja")
    assert seen(admin) == (True, 200)
    assert seen(ben) == (False, 404)
    assert phone.get("/app/api/upgrades").status_code == 401


def test_an_upgrade_can_be_put_off_brought_back_and_asked_for(server, pool_track, monkeypatch):
    pool_track(VID, title="Low Tide")
    _want()
    monkeypatch.setattr(settings, "maloja_url", "http://maloja")
    phone, key = _client(), _pair(_client())

    def do(action, **kw):
        return phone.post(f"/app/api/upgrades/{VID}/{action}", headers=key, **kw)

    [song] = phone.get("/app/api/upgrades", headers=key).json()["songs"]
    assert (song["title"], song["plays"], song["status"]) == ("Low Tide", 34, "candidate")
    assert do("snooze").json()["songs"] == []
    assert len(do("restore").json()["songs"]) == 1
    assert do("get").status_code == 409, "there is no Lidarr to ask"

    monkeypatch.setattr(settings, "lidarr_url", "http://lidarr")
    monkeypatch.setattr(settings, "lidarr_api_key", "k")
    asked = []
    monkeypatch.setattr(upgrade_requests, "run", lambda vid, confirmed=False: asked.append((vid, confirmed)))
    answer = do("get").json()
    assert answer["can_request"] and answer["songs"] == [] and answer["requests"][0]["status"] == "requested"
    with db.get_conn() as conn:
        db.update_want(conn, VID, status="confirm", note="Is it this one?")
    assert do("confirm", json={"accept": True}).status_code == 200
    assert asked == [(VID, False), (VID, True)]


# --- connecting with the account the phone already has ---


def _walk_in(user="Ana", token="good", **more):
    return _client().post("/app/api/sign-in", json={"user": user, "token": token, "name": "Pixel", **more})


@pytest.fixture
def tokens(monkeypatch):
    monkeypatch.setattr(
        media, "token_account",
        lambda name, token, salt: next((a for a in media.list_accounts() if a.name == name and token == "good"), None),
    )


def test_a_phone_signed_in_to_the_music_server_needs_no_code(server_mode, tokens):
    assert _client().get("/app/api/hello").json() == {"crate": True, "server": "jellyfin"}
    key = _walk_in().json()["key"]
    about = _client().get("/app/api/about", headers={"Authorization": f"Bearer {key}"}).json()
    assert about["name"] == "Ana"
    # Ana sees the phone and can cut it off, like one connected with a code.
    ana = _signed_in("Ana")
    [phone] = ana.get("/listen/api/devices").json()
    assert ana.delete(f"/listen/api/devices/{phone['id']}").status_code == 200
    assert _client().get("/app/api/about", headers={"Authorization": f"Bearer {key}"}).status_code == 401


def test_wrong_sign_ins_are_refused_and_limited(server_mode, tokens):
    answers = [_walk_in(token="bad").status_code for _ in range(9)]
    assert answers == [403] * 8 + [429]
    # Someone else's tries don't count against Ben.
    assert _walk_in("Ben").status_code == 200


def test_a_server_that_is_down_is_not_a_wrong_sign_in(server_mode, monkeypatch):
    def down(*_):
        raise media.LookupFailed("no answer")

    monkeypatch.setattr(media, "token_account", down)
    assert _walk_in().status_code == 502


def test_with_accounts_off_only_an_admin_walks_in(server, monkeypatch):
    people = {"boss": media.Account("b", "boss", admin=True), "guest": media.Account("g", "guest")}
    monkeypatch.setattr(media, "token_account", lambda name, token, salt: people[name])
    assert _walk_in("guest").status_code == 403
    key = _walk_in("boss").json()["key"]
    assert _client().get("/app/api/about", headers={"Authorization": f"Bearer {key}"}).status_code == 200


def test_without_a_music_server_there_is_nobody_to_ask(server, monkeypatch):
    monkeypatch.setattr(media, "is_configured", lambda: False)
    assert _client().get("/app/api/hello").json() == {"crate": True, "server": None}
    assert _walk_in().status_code == 404


def _answers(monkeypatch, module, handler):
    import httpx

    real = httpx.Client
    monkeypatch.setattr(module.httpx, "Client", lambda **kw: real(transport=httpx.MockTransport(handler), **kw))


def test_jellyfin_says_whose_token_it_is(monkeypatch):
    import httpx

    from crate import jellyfin

    monkeypatch.setattr(settings, "jellyfin_url", "http://jelly")
    me = {"Id": "a1", "Name": "Ana", "Policy": {"IsAdministrator": False, "LoginAttemptsBeforeLockout": -1}}
    asked, open_to_anyone, tried = [], [], []

    def handler(request):
        if request.method == "POST":
            tried.append(request.url.path)
            return httpx.Response(200, json={"AccessToken": "t"}) if open_to_anyone else httpx.Response(401)
        asked.append(request)
        return httpx.Response(200, json=me) if 'Token="abc123"' in request.headers["authorization"] else httpx.Response(401)

    _answers(monkeypatch, jellyfin, handler)
    assert jellyfin.token_account("Ana", "abc123", "") == media.Account("a1", "Ana")
    assert str(asked[0].url) == "http://jelly/Users/Me"
    assert jellyfin.token_account("Ana", "wrong", "") is None
    # Nothing that could end the quoted header value is sent at all.
    assert jellyfin.token_account("Ana", 'x", Token="abc123', "") is None
    assert len(asked) == 2
    open_to_anyone.append(True)  # no password: anybody can sign in as Ana
    assert jellyfin.token_account("Ana", "abc123", "") is None
    assert tried[-1] == "/Sessions/Logout"
    # A failed try could lock this account, so none is made.
    open_to_anyone.clear()
    tried.clear()
    me["Policy"]["LoginAttemptsBeforeLockout"] = 3
    assert jellyfin.token_account("Ana", "abc123", "") is None and not tried


def test_navidrome_checks_a_salted_token(monkeypatch):
    import httpx

    from crate import navidrome

    monkeypatch.setattr(settings, "navidrome_url", "http://navi")
    monkeypatch.setattr(navidrome, "list_accounts", lambda include_disabled=False: [media.Account("n1", "ana")])

    def handler(request):
        assert request.url.path == "/rest/ping.view" and not request.url.query  # not in anyone's access log
        ok = b"t=good" in request.content
        return httpx.Response(200, json={"subsonic-response": {"status": "ok" if ok else "failed"}})

    _answers(monkeypatch, navidrome, handler)
    assert navidrome.token_account("Ana", "good", "salt") == media.Account("n1", "ana")
    assert navidrome.token_account("Ana", "bad", "salt") is None
    assert navidrome.token_account("Ana", "good", "") is None


def _speaker_link(key, video=VID, until=None, secret=None):
    """What the app signs for a speaker (CrateServer.speakerUrl)."""
    hashed = lambda v: hashlib.sha256(v.encode()).hexdigest()  # noqa: E731
    secret = secret or hashed(key["Authorization"].removeprefix("Bearer "))
    until = int(until or time.time() + 3600)
    sig = hmac.new(secret.encode(), f"cast|{video}|{until}".encode(), hashlib.sha256).hexdigest()
    return f"/app/api/youtube/{video}/audio?phone={hashed(secret)[:16]}&until={until}&sig={sig}"


def test_a_speaker_gets_the_one_song_it_was_given(server, pool_track):
    client = _client()
    key = _pair(client)
    pool_track(VID)
    speaker = _client()
    assert client.get("/app/api/about", headers=key).json()["cast"] is True
    assert speaker.get(f"/app/api/youtube/{VID}/audio").status_code == 401
    link = _speaker_link(key)
    answer = speaker.get(link)
    assert answer.status_code == 200 and answer.content
    assert speaker.get(link.replace(VID, "zyxwvutsrqp")).status_code == 401
    assert speaker.get(link[:-1] + ("0" if link[-1] != "0" else "1")).status_code == 401
    assert speaker.get(_speaker_link(key, until=time.time() - 1)).status_code == 401
    assert speaker.get(_speaker_link(key, until=time.time() + 90000)).status_code == 401
    client.delete("/app/api/device", headers=key)
    assert speaker.get(link).status_code == 401


def test_a_speaker_waits_while_the_song_is_fetched(server, pool_track, monkeypatch):
    client = _client()
    key = _pair(client)
    monkeypatch.setattr(listen.downloader, "fetch_audio", lambda video_id: pool_track(video_id))
    listen._fetches.clear()
    assert _client().get(_speaker_link(key)).status_code == 200
