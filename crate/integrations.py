"""Extras that a music server and a player don't need, each with a switch.

The ones that talk to another service (Maloja, Lidarr, ListenBrainz, Discord)
are off until their address or name is set. YouTube needs no address, so its
switch is kept in the database: off on a new install, on for a server that
ran before the switch existed (see db.init_db).
"""

from __future__ import annotations

from fastapi import HTTPException

from . import db

YOUTUBE = "youtube"


def on(name: str) -> bool:
    with db.get_conn() as conn:
        return db.get_meta(conn, f"integration:{name}") == "1"


def switch(name: str, value: bool) -> None:
    with db.get_conn() as conn:
        db.set_meta(conn, f"integration:{name}", "1" if value else "0")


def youtube() -> bool:
    return on(YOUTUBE)


def require_youtube() -> None:
    """For routes that exist only while YouTube is on."""
    if not youtube():
        raise HTTPException(404, "YouTube is switched off")
