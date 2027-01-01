"""The guests' page: what anyone can reach, and what only the phone can."""

from __future__ import annotations

import threading

import pytest
from test_accounts import _client, server, server_mode  # noqa: F401
from test_app_api import _pair

from crate import guests


@pytest.fixture(autouse=True)
def _fresh():
    guests._sessions.clear()


def _open(server_mode_client):
    key = _pair(server_mode_client)
    return key, server_mode_client.post("/app/api/guests", headers=key).json()["token"]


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
        sent = guest.post(f"/guest/{token}", data={"id": "7", "q": "ada"}, follow_redirects=False)
        thread.join()
        assert seen[0]["song"] == "7"
        assert sent.status_code == 303 and sent.headers["location"].endswith("said=added")


def test_only_the_phone_that_opened_a_page_can_serve_or_close_it(server):
    phone = _client()
    key, token = _open(phone)
    other = _pair(phone, "Other")
    assert phone.get(f"/app/api/guests/{token}/next", headers=other).status_code == 404
    assert phone.delete(f"/app/api/guests/{token}", headers=other).status_code == 404
    assert _client().post("/app/api/guests").status_code == 401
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
