"""How the scheduled jobs went. The log is the only other place a failure
shows, and nobody reads it until something has been broken for a week.

One record per job in the meta table. A job that starts failing, or is still
failing a day later, sends one Discord message.
"""

from __future__ import annotations

import json
import logging
import time

import httpx

from . import db, integrations
from .config import settings
from .redact import redact

log = logging.getLogger(__name__)

LABELS = {
    "sync": "Playlist sync",
    "daily": "Daily mixes",
    "upgrades": "Upgrade picks",
    "swap": "Automatic swap",
    "requests": "FLAC requests",
    "index": "Fingerprint index",
}
REPEAT_SECONDS = 24 * 3600
DETAIL_LIMIT = 300
HELD_LIMIT = 30


def get(job: str) -> dict | None:
    with db.get_conn() as conn:
        raw = db.get_meta(conn, f"health:{job}")
    return json.loads(raw) if raw else None


def record(job: str, ok: bool, detail: str = "", *, held: list[dict] | None = None, now: float | None = None) -> None:
    """Note one run. Never raises: this must not break the job it describes."""
    try:
        now = now or time.time()
        before = get(job) or {}
        entry = {"ok": ok, "at": now, "detail": redact(detail)[:DETAIL_LIMIT]}
        if held is not None:
            entry["held"] = [{k: redact(v) for k, v in h.items()} for h in held[:HELD_LIMIT]]
        if not ok:
            told = before.get("told") if not before.get("ok", True) else None
            if told is None or now - told >= REPEAT_SECONDS:
                told = now if _tell(job, entry["detail"]) else None
            entry["told"] = told
        with db.get_conn() as conn:
            db.set_meta(conn, f"health:{job}", json.dumps(entry))
    except Exception:  # noqa: BLE001
        log.exception("couldn't record how %s went", job)


def _tell(job: str, detail: str) -> bool:
    if not (settings.failure_alerts and integrations.active(integrations.DISCORD)):
        return False
    text = f"crate: {LABELS.get(job, job)} failed. {detail}".strip()
    try:
        # No mentions: the detail can quote a song or playlist name.
        httpx.post(
            settings.discord_webhook_url,
            json={"content": text, "allowed_mentions": {"parse": []}},
            timeout=15,
        ).raise_for_status()
    except httpx.HTTPError as exc:
        # Not the error itself: it quotes the webhook URL, which is a secret.
        status = getattr(getattr(exc, "response", None), "status_code", None)
        log.warning("couldn't send the failure alert: %s", status or type(exc).__name__)
        return False
    return True


def overview() -> dict:
    jobs = [{"job": job, "label": label, **entry} for job, label in LABELS.items() if (entry := get(job))]
    held = next((j.get("held", []) for j in jobs if j["job"] == "swap"), [])
    return {
        "jobs": [{k: j[k] for k in ("job", "label", "ok", "at", "detail")} for j in jobs],
        "held": held,
    }
