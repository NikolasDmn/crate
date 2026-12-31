"""Phones that may use crate without the browser's sign-in.

A phone gets its own key in one of two ways. It shows the sign-in it already has
on the music server, which crate checks there and doesn't keep. Or a signed-in
person asks for a code and types or scans it on the phone; a code works once,
for ten minutes. Only hashes are stored, so neither a code nor a key can be read
back.
"""

from __future__ import annotations

import hashlib
import hmac
import secrets
import time
from dataclasses import dataclass

from . import accounts, db, media

CODE_SECONDS = 600
# No letters or digits that look alike.
_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
_CODE_LENGTH = 10
# How long a link made for a speaker works.
CAST_SECONDS = 6 * 3600


@dataclass(frozen=True)
class Device:
    id: int
    name: str
    created_at: float
    seen_at: float | None


def _hash(value: str) -> str:
    return hashlib.sha256(value.encode()).hexdigest()


def _plain(code: str) -> str:
    return "".join(c for c in code.upper() if c.isalnum())


def new_code(who: accounts.Viewer) -> str:
    """A fresh code for this person. Their earlier one stops working."""
    code = "".join(secrets.choice(_ALPHABET) for _ in range(_CODE_LENGTH))
    now = time.time()
    with db.get_conn() as conn:
        conn.execute("DELETE FROM device_codes WHERE expires_at < ? OR user_id = ?", (now, who.user_id))
        conn.execute(
            "INSERT INTO device_codes (code_hash, user_id, user_name, expires_at) VALUES (?, ?, ?, ?)",
            (_hash(code), who.user_id, who.name, now + CODE_SECONDS),
        )
    return f"{code[:5]}-{code[5:]}"


def _add(conn, key: str, user_id: str, user_name: str, phone: str) -> None:
    conn.execute(
        "INSERT INTO devices (key_hash, user_id, user_name, name, created_at) VALUES (?, ?, ?, ?, ?)",
        (_hash(key), user_id, user_name, phone.strip()[:60] or "Phone", time.time()),
    )


def sign_in(account: media.Account, phone: str) -> str:
    """A key for a phone whose account the music server just confirmed."""
    key = secrets.token_urlsafe(32)
    # Without accounts a phone belongs to nobody, like one paired with a code.
    user_id, user_name = (account.id, account.name) if accounts.enabled() else ("", "")
    with db.get_conn() as conn:
        _add(conn, key, user_id, user_name, phone)
    return key


def pair(code: str, name: str) -> str | None:
    """The new device's key, or None if the code is wrong, used or too old."""
    key = secrets.token_urlsafe(32)
    now = time.time()
    with db.get_conn() as conn:
        # Deleting is the claim, so two phones can't both use one code.
        row = conn.execute(
            "DELETE FROM device_codes WHERE code_hash = ? AND expires_at > ? RETURNING user_id, user_name",
            (_hash(_plain(code)), now),
        ).fetchone()
        if row is None:
            return None
        _add(conn, key, row["user_id"], row["user_name"], name)
    return key


def viewer(key: str) -> accounts.Viewer | None:
    """Who the phone with this key belongs to, or None if it isn't allowed in."""
    return _viewer(_hash(key))


def cast_viewer(phone: str, video_id: str, until: int, signature: str) -> accounts.Viewer | None:
    """Who a speaker's link stands for, or None if it isn't good any more.

    A speaker can't send a key, so the phone signs a link to one song. The
    signing secret is the hash of the phone's key, which both sides hold. The
    link dies with its time, or when the phone is disconnected.
    """
    now = time.time()
    # A little over CAST_SECONDS, for a phone whose clock runs ahead.
    if not now < until <= now + CAST_SECONDS + 900:
        return None
    with db.get_conn() as conn:
        hashes = [r["key_hash"] for r in conn.execute("SELECT key_hash FROM devices").fetchall()]
    for key_hash in hashes:
        if _hash(key_hash)[:16] == phone:
            good = hmac.new(key_hash.encode(), f"cast|{video_id}|{until}".encode(), hashlib.sha256).hexdigest()
            return _viewer(key_hash) if hmac.compare_digest(good.encode(), signature.encode()) else None
    return None


def _viewer(key_hash: str) -> accounts.Viewer | None:
    now = time.time()
    with db.get_conn() as conn:
        row = conn.execute(
            "SELECT id, user_id, user_name, seen_at FROM devices WHERE key_hash = ?", (key_hash,)
        ).fetchone()
        if row is None:
            return None
        if now - (row["seen_at"] or 0) > 3600:
            conn.execute("UPDATE devices SET seen_at = ? WHERE id = ?", (now, row["id"]))
    if not accounts.enabled():
        return accounts.EVERYONE
    if not row["user_id"]:
        return None  # paired while accounts were off, so it belongs to nobody
    try:
        account = next((a for a in accounts.server_accounts() if a.id == row["user_id"]), None)
    except media.LookupFailed:
        # Server down: still theirs, but without admin rights.
        account = media.Account(id=row["user_id"], name=row["user_name"])
    return accounts.viewer_for(account) if account else None


def of(who: accounts.Viewer) -> list[Device]:
    """This person's phones. With accounts off, everybody's."""
    where, args = ("", ()) if who.owner is None else ("WHERE user_id = ?", (who.user_id,))
    with db.get_conn() as conn:
        rows = conn.execute(
            f"SELECT id, name, created_at, seen_at FROM devices {where} ORDER BY created_at DESC", args
        ).fetchall()
    return [Device(**dict(r)) for r in rows]


def forget(who: accounts.Viewer, device_id: int) -> bool:
    where, args = ("", ()) if who.owner is None else (" AND user_id = ?", (who.user_id,))
    with db.get_conn() as conn:
        return conn.execute(f"DELETE FROM devices WHERE id = ?{where}", (device_id, *args)).rowcount > 0


def forget_key(key: str) -> None:
    with db.get_conn() as conn:
        conn.execute("DELETE FROM devices WHERE key_hash = ?", (_hash(key),))
