"""Play counts from Maloja's HTTP API.

Only the API is used, never Maloja's sqlite file: reading that while Maloja
writes to it can lock it.
"""

from __future__ import annotations

import logging
from dataclasses import dataclass
from datetime import date
from typing import Optional

import httpx

from . import integrations
from .config import settings
from .redact import redact

log = logging.getLogger(__name__)

API = "/apis/mlj_1"
TIMEOUT = 30.0


class MalojaError(Exception):
    pass


@dataclass
class ChartEntry:
    artists: list[str]
    title: str
    plays: int
    length_s: Optional[int] = None


def configured() -> bool:
    return integrations.active(integrations.MALOJA)


def _get(path: str, params: dict) -> dict:
    if settings.maloja_api_key:
        params = {**params, "key": settings.maloja_api_key}
    url = settings.maloja_url.rstrip("/") + API + path
    try:
        resp = httpx.get(url, params=params, timeout=TIMEOUT)
        resp.raise_for_status()
        body = resp.json()
    except (httpx.HTTPError, ValueError) as exc:
        raise MalojaError(f"Maloja didn't answer: {redact(exc)}") from None
    if not isinstance(body, dict) or body.get("status", "ok") != "ok":
        raise MalojaError(f"Maloja said no: {str(body)[:200]}")
    return body


def track_charts(since: Optional[date] = None) -> list[ChartEntry]:
    """Every track with its play count, from `since` to now (all time when
    None). Maloja's date format is YYYY/MM/DD."""
    params = {"from": since.strftime("%Y/%m/%d")} if since else {}
    entries = []
    for item in _get("/charts/tracks", params).get("list", []):
        track = item.get("track") or {}
        title = track.get("title")
        if not title:
            continue
        entries.append(
            ChartEntry(
                artists=[a for a in track.get("artists") or [] if a],
                title=title,
                plays=int(item.get("scrobbles") or 0),
                length_s=track.get("length") or None,
            )
        )
    return entries


def last_played(artists: list[str], title: str) -> Optional[int]:
    """Unix time of the newest scrobble of a track, or None."""
    params = {"title": title, "perpage": 1}
    if artists:
        params["artist"] = artists[0]
    rows = _get("/scrobbles", params).get("list", [])
    times = [r.get("time") for r in rows if isinstance(r.get("time"), int)]
    return max(times) if times else None
