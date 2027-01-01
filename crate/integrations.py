"""Extras that a music server and a player don't need, each with a switch on
the web page, kept in the database.

The ones that talk to another service (Maloja, Lidarr, ListenBrainz, Discord)
also need its address or name among the settings, and are on once they have it.
YouTube and swapping need none: they are off on a new install, and on for a
server that ran before they had a switch (see db.init_db).
"""

from __future__ import annotations

from fastapi import HTTPException

from . import db
from .config import settings

YOUTUBE, SWAP, MALOJA, LIDARR, LISTENBRAINZ, DISCORD = "youtube", "swap", "maloja", "lidarr", "listenbrainz", "discord"

# What each needs among the settings, and what the page says about it.
_ALL = {
    YOUTUBE: (lambda: True, "YouTube", "Search and keep songs from YouTube Music, and import playlists. "
              "Switching it off pauses playlist syncs and daily mixes. Songs you already have stay."),
    SWAP: (lambda: settings.auto_swap_enabled and settings.fingerprint_enabled and bool(settings.external_library_id_list),
           "Swap for library copies", "Once a day, a download that your own library has in lossless gives way to that copy. "
           "The download can be restored from the trash."),
    MALOJA: (lambda: bool(settings.maloja_url.strip()), "Maloja", "Play counts, for picking songs worth having as FLAC."),
    LIDARR: (lambda: bool(settings.lidarr_url.strip() and settings.lidarr_api_key.strip()), "Lidarr", "Gets those FLACs."),
    LISTENBRAINZ: (lambda: settings.daily_enabled and bool(settings.listenbrainz_user), "Daily mixes",
                   "Made every day from what you play, with ListenBrainz."),
    DISCORD: (lambda: bool(settings.discord_webhook_url), "Discord", "A message when a scheduled job starts failing, or new songs are worth upgrading."),
}


def on(name: str) -> bool:
    with db.get_conn() as conn:
        return db.get_meta(conn, f"integration:{name}") != "0"


def available(name: str) -> bool:
    """Whether the settings have what it needs."""
    return _ALL[name][0]()


def active(name: str) -> bool:
    return available(name) and on(name)


def known(name: str) -> bool:
    return name in _ALL


def overview() -> dict:
    """For the page: only what can be switched at all."""
    return {
        "youtube": youtube(),
        "switches": [
            {"name": name, "title": title, "about": about, "on": on(name)}
            for name, (_, title, about) in _ALL.items() if available(name)
        ],
    }


def switch(name: str, value: bool) -> None:
    with db.get_conn() as conn:
        db.set_meta(conn, f"integration:{name}", "1" if value else "0")


def youtube() -> bool:
    return on(YOUTUBE)


def require_youtube() -> None:
    """For routes that exist only while YouTube is on."""
    if not youtube():
        raise HTTPException(404, "YouTube is switched off")
