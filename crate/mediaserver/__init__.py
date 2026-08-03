"""Which media server crate is talking to, and how that gets decided.

Selection is explicit-first: `MEDIA_SERVER` names the backend outright, and
whatever it says wins. With it unset, crate infers the backend from whichever
connection section is filled in.

Inference is a convenience, not a guess: if two backends are both configured
and nothing says which to use, crate refuses to start rather than picking one.
An ambiguous ground truth for "does the user already own this track" is worse
than a loud failure at boot -- the same stance v0.2 took in
`validate_single_backend`.
"""

from __future__ import annotations

import logging

from ..config import settings
from .base import Candidate, LookupFailed, MediaServer, NullServer
from .jellyfin import JellyfinServer
from .navidrome import NavidromeServer

log = logging.getLogger(__name__)

__all__ = [
    "Candidate",
    "LookupFailed",
    "MediaServer",
    "NullServer",
    "JellyfinServer",
    "NavidromeServer",
    "active",
    "active_name",
    "select",
    "reset",
]

# Adding a backend should be exactly this: one adapter module, one entry here.
_REGISTRY: dict[str, type[MediaServer]] = {
    "jellyfin": JellyfinServer,
    "navidrome": NavidromeServer,
}

_NONE_ALIASES = {"none", "null", "off", "disabled"}

_active: MediaServer | None = None


def select() -> MediaServer:
    """Resolve the configured backend. Raises RuntimeError on a configuration
    that has no single unambiguous answer."""
    requested = settings.media_server.strip().lower()

    if requested:
        if requested in _NONE_ALIASES:
            return NullServer()
        if requested not in _REGISTRY:
            raise RuntimeError(
                f"MEDIA_SERVER={settings.media_server!r} is not a media server crate "
                f"knows about. Valid values: {', '.join(sorted(_REGISTRY))}, none."
            )
        return _REGISTRY[requested]()

    configured = [name for name, cls in _REGISTRY.items() if cls().scan_capable()]

    if not configured:
        return NullServer()
    if len(configured) == 1:
        return _REGISTRY[configured[0]]()

    raise RuntimeError(
        f"{' and '.join(sorted(configured))} are both configured, but crate uses one "
        "media server at a time. Set MEDIA_SERVER to the one you want, or clear the "
        "other one's variables."
    )


def active() -> MediaServer:
    """The backend in play. Resolved once, then reused."""
    global _active
    if _active is None:
        _active = select()
    return _active


def active_name() -> str:
    return active().name


def reset() -> None:
    """Drop the cached backend so the next call re-reads settings. For tests
    and for anything that legitimately mutates configuration at runtime."""
    global _active
    _active = None
