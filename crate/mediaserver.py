from __future__ import annotations

import sqlite3
from pathlib import Path

from . import db, jellyfin, navidrome

_BACKEND_META_KEY = "active_backend"

# crate only supports one media server backend at a time -- whichever of
# Jellyfin/Navidrome is configured is "ground truth" for scanning and
# dedupe. Precedence (Jellyfin first) only matters if validate_single_backend
# was somehow bypassed; in normal operation at most one of these is ever
# configured.
_BACKENDS = (jellyfin, navidrome)


def _scan_backend():
    for backend in _BACKENDS:
        if backend.scan_configured():
            return backend
    return None


def _dedupe_backend():
    for backend in _BACKENDS:
        if backend.is_configured():
            return backend
    return None


def active_backend_name() -> str | None:
    """Which backend is currently in play ("jellyfin"/"navidrome"), based on
    the broader scan-configured tier -- i.e. "which media server does the
    user have set up at all," not just "which one is dedupe-capable."""
    backend = _scan_backend()
    if backend is jellyfin:
        return "jellyfin"
    if backend is navidrome:
        return "navidrome"
    return None


def is_configured() -> bool:
    """Whether a dedupe-capable media server backend is configured."""
    return _dedupe_backend() is not None


def find_track(title: str, artist: str | None, *, exclude_path: Path | None = None) -> Path | None:
    backend = _dedupe_backend()
    if backend is None:
        return None
    return backend.find_track(title, artist, exclude_path=exclude_path)


def trigger_scan() -> None:
    backend = _scan_backend()
    if backend is not None:
        backend.trigger_scan()


def check_and_record_backend_switch(conn: sqlite3.Connection) -> bool:
    """Detect whether the active backend differs from last time crate ran
    (persisted in the meta table), and record the current one either way.

    Only returns True on a genuine switch between two *different configured*
    backends -- Jellyfin to Navidrome or back. First-time setup (previously
    unconfigured) and teardown (now unconfigured) both return False: there's
    nothing stale to reconcile yet in either case, since dedupe simply
    wasn't active before, or isn't active now.
    """
    current = active_backend_name()
    previous = db.get_meta(conn, _BACKEND_META_KEY)
    db.set_meta(conn, _BACKEND_META_KEY, current or "")
    return bool(previous) and bool(current) and previous != current


def validate_single_backend() -> None:
    """crate only supports one media server backend at a time. Refuse to
    start if both Jellyfin and Navidrome appear configured rather than
    silently picking one -- an ambiguous dedupe/scan ground truth is worse
    than a loud failure at boot."""
    if jellyfin.scan_configured() and navidrome.scan_configured():
        raise RuntimeError(
            "Both Jellyfin and Navidrome are configured, but crate only supports "
            "one media server backend at a time. Unset either the JELLYFIN_* or "
            "the NAVIDROME_* environment variables and restart."
        )
