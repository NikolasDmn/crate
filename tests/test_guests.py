"""The guests' page: what anyone can reach, and what only the phone can."""

from __future__ import annotations

import threading
import time

import pytest
from test_accounts import _client, server, server_mode  # noqa: F401
from test_app_api import _pair

from crate import guests


@pytest.fixture(autouse=True)
def _fresh():
    guests._sessions.clear()


def _open(server_mode_client):
    key = _pair(server_mode_client)
    return key, server_mode_client.post("/app/api/guests", json={}, headers=key).json()["token"]


def _phone_answers(phone, key, token, **answer):
    """Takes the next question and answers it, as the app does."""
    seen = []

    def run():
        [ask] = phone.get(f"/app/api/guests/{token}/next", headers=key).json()["asks"]
        seen.append(ask)
        phone.post(f"/app/api/guests/{token}/answer", json={"id": ask["id"], **answer}, headers=key)

    thread = threading.Thread(target=run)
    thread.start()
    return thread, seen


def test_a_guest_without_an_account_finds_and_adds_a_song(server):
    with _client() as phone, _client() as guest:
        key, token = _open(phone)
        page = guest.get(f"/guest/{token}")
        assert page.status_code == 200 and "default-src 'none'" in page.headers["content-security-policy"]
        song = {"id": "7", "title": "<script>", "artist": "Ada & Finch", "youtube": True}
        # Both clients share the server's event loop, as the phone and a guest do.
        guest.portal = phone.portal
        thread, seen = _phone_answers(phone, key, token, songs=[song])
        page = guest.get(f"/guest/{token}?q=ada").text
        thread.join()
        assert seen[0]["kind"] == "search" and seen[0]["q"] == "ada"
        assert "&lt;script&gt;" in page and "<script>" not in page and "(YouTube)" in page
        thread, seen = _phone_answers(phone, key, token, said="added")
        # Browsers may leave out where a form was sent from.
        sent = guest.post(f"/guest/{token}", data={"id": "7", "q": "ada"}, headers={"origin": "null"}, follow_redirects=False)
        thread.join()
        assert seen[0]["song"] == "7"
        assert sent.status_code == 303 and sent.headers["location"].endswith("said=added")
        # Back at the same results, without asking the phone again.
        again = guest.get(f"/guest/{sent.headers['location']}").text
        assert "Added to the queue" in again and "&lt;script&gt;" in again


def test_only_the_phone_that_opened_a_page_can_serve_or_close_it(server):
    phone = _client()
    key, token = _open(phone)
    other = _pair(phone, "Other")
    assert phone.get(f"/app/api/guests/{token}/next", headers=other).status_code == 404
    assert phone.delete(f"/app/api/guests/{token}", headers=other).status_code == 404
    assert _client().post("/app/api/guests", json={}).status_code == 401
    assert phone.delete(f"/app/api/guests/{token}", headers=key).status_code == 200
    assert _client().get(f"/guest/{token}").status_code == 404


def test_a_page_ends_when_its_phone_goes_quiet_and_too_much_is_refused(server, monkeypatch):
    phone = _client()
    _, token = _open(phone)
    assert _client().post(f"/guest/{token}", content=b"id=" + b"x" * 3000).status_code == 413
    now = guests.time.monotonic()
    monkeypatch.setattr(guests.time, "monotonic", lambda: now + guests.IDLE + 1)
    assert _client().get(f"/guest/{token}").status_code == 404
    assert _client().get("/guest/nothing").status_code == 404


def test_a_scanned_code_still_works_after_crate_restarted(server):
    phone = _client()
    key, token = _open(phone)
    guests._sessions.clear()
    assert phone.get(f"/app/api/guests/{token}/next", headers=key).status_code == 404
    again = phone.post("/app/api/guests", json={"token": token}, headers=key)
    assert again.json()["token"] == token and _client().get(f"/guest/{token}").status_code == 200
    # Opening it once more keeps what is there, and nobody else can take it over.
    session = guests._sessions[token]
    assert phone.post("/app/api/guests", json={"token": token}, headers=key).status_code == 200
    assert guests._sessions[token] is session
    assert phone.post("/app/api/guests", json={"token": token}, headers=_pair(phone, "Other")).status_code == 409
    assert phone.post("/app/api/guests", json={"token": "short"}, headers=key).status_code == 422


def test_guests_at_one_address_are_counted_apart_and_a_quiet_phone_is_not_waited_for(server, monkeypatch):
    with _client() as phone, _client() as one, _client() as two:
        key, token = _open(phone)
        one.portal = two.portal = phone.portal
        seen = []
        for guest in (one, two, one):
            thread, asks = _phone_answers(phone, key, token, songs=[])
            assert "Nothing found" in guest.get(f"/guest/{token}?q=x").text
            thread.join()
            seen.append(asks[0]["guest"])
        assert seen[0] == seen[2] != seen[1]
        monkeypatch.setattr(guests, "MOST_A_MINUTE", 2)
        assert "a lot of songs" in one.get(f"/guest/{token}?q=x").text
        now = guests.time.monotonic()
        monkeypatch.setattr(guests.time, "monotonic", lambda: now + guests.QUIET + 1)
        assert "did not answer" in two.get(f"/guest/{token}?q=x").text


def test_a_song_the_guest_gave_up_on_is_not_added_later(server, monkeypatch):
    with _client() as phone:
        key, token = _open(phone)
        monkeypatch.setattr(guests, "ANSWER", 0.1)
        monkeypatch.setattr(guests, "POLL", 0.1)
        assert phone.post(f"/guest/{token}", data={"id": "7"}).status_code == 503
        assert phone.get(f"/app/api/guests/{token}/next", headers=key).json()["asks"] == []


def test_a_request_the_phone_left_behind_does_not_take_a_guests_question(server):
    with _client() as phone, _client() as guest:
        guest.portal = phone.portal
        key, token = _open(phone)
        left = []
        old = threading.Thread(target=lambda: left.append(phone.get(f"/app/api/guests/{token}/next", headers=key).json()))
        old.start()
        while guests._sessions[token].listening is None:
            time.sleep(0.01)
        first = guests._sessions[token].listening
        thread, seen = _phone_answers(phone, key, token, said="added")
        while guests._sessions[token].listening in (first, None):
            time.sleep(0.01)
        assert guest.post(f"/guest/{token}", data={"id": "7"}, follow_redirects=False).status_code == 303
        thread.join()
        old.join()
        assert left == [{"asks": []}] and seen[0]["song"] == "7"
