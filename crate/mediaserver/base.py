"""The media-server port: the only vocabulary core speaks.

crate supports more than one media server, and the way it does that matters.
v0.2 had two half-implementations that each called their own API *and* made
their own decisions about what counted as a duplicate. The result was two
different dedupe behaviours, one of which deleted a playlist.

So the split here is deliberate and one-directional:

* **Core owns every decision.** What counts as the same recording, how much
  duration drift is allowed, what may be deleted, what proof is required
  first -- all of that lives in `matching.py`, `core.py` and `reconcile.py`
  and is identical no matter which server is attached.
* **A backend owns translation only.** It turns core's questions into its
  server's API calls and turns the answers back into a `Candidate`. It never
  decides whether something is a duplicate.

Adding a new server means writing one adapter that satisfies the contract on
`MediaServer` below. It should not require touching core.
"""

from __future__ import annotations

from abc import ABC, abstractmethod
from dataclasses import dataclass


class LookupFailed(Exception):
    """A lookup could not be completed.

    Deliberately distinct from "no candidates". Conflating the two is how
    v0.2.2 silently disabled itself: every lookup was failing, which read
    identically to "found no duplicates". Callers must treat this as
    "unknown" and never as "confirmed absent".
    """


@dataclass
class Candidate:
    """One audio item from a library the user owns and crate does not.

    A Candidate is by construction not one of crate's own files -- see rule 1
    of the adapter contract. Nothing downstream re-checks that, because
    nothing downstream can: recognising crate's own files after the fact,
    from paths, is exactly what failed twice in v0.2.
    """

    item_id: str
    server_path: str
    title: str
    artist: str | None
    duration_ms: int | None
    container: str | None


class MediaServer(ABC):
    """What core needs from a media server, and what an adapter must promise.

    **The adapter contract.** These are not style guidelines. Each one exists
    because breaking it caused, or would have caused, a specific data-loss
    bug:

    1. **`search_external` must be scoped server-side to the user's own
       libraries.** The result set must be structurally incapable of
       containing a crate-owned file. An adapter that can only filter its own
       files out *after* the server answers does not satisfy this and must
       report `match_capable() is False` instead. This is the load-bearing
       safety property of the whole feature: v0.2 tried to recognise crate's
       own files in a global search result and got it wrong twice, in
       opposite directions.

    2. **`Candidate.server_path` must be a path the server itself resolves
       from an m3u.** It is written into playlists verbatim. An adapter that
       cannot obtain a real one drops the candidate; it never reconstructs,
       translates or guesses a path.

    3. **`LookupFailed` means "could not ask".** Returning an empty list means
       the search succeeded and matched nothing. An adapter must never
       collapse the first into the second -- callers act on the difference.

    4. **`duration_precision_ms` must declare the coarseness of
       `Candidate.duration_ms`.** Core subtracts it from every duration
       tolerance, so a backend that reports whole seconds matches strictly
       less than one reporting milliseconds -- never more.

    Capability is reported in two tiers, because they have genuinely
    different requirements and a server configured for one is commonly not
    configured for the other:

    * `scan_capable` -- can be told to rescan. Needs only a connection.
    * `match_capable` -- can be asked which tracks the user already owns.
      Additionally needs whatever it takes to scope a search to the user's
      own libraries, per rule 1.
    """

    #: Short stable identifier, e.g. "jellyfin". Persisted to detect a
    #: backend switch, so it must not change casually.
    name: str = "unknown"

    #: Quantization of Candidate.duration_ms, in ms. 0 means exact.
    duration_precision_ms: int = 0

    @abstractmethod
    def scan_capable(self) -> bool:
        """Whether a scan can be triggered."""

    @abstractmethod
    def match_capable(self) -> bool:
        """Whether the user's own libraries can be searched safely.

        False is the safe answer. Returning True obliges the adapter to
        rule 1.
        """

    def effective_tolerance_ms(self, base_ms: int) -> int:
        """`base_ms` tightened by however coarsely this server reports
        durations.

        A server that rounds to whole seconds understates the real difference
        by up to that much, so comparing against the raw bound would quietly
        accept matches further apart than the bound is meant to allow.
        Subtracting the precision preserves the guarantee the number
        expresses, at the cost of rejecting some true matches -- which is the
        direction to err in.

        May come out <= 0, meaning this server cannot report durations
        precisely enough to justify the decision being made. Callers must
        treat that as "no matching", not as "tolerance of zero".
        """
        return base_ms - self.duration_precision_ms

    def unavailable_reason(self) -> str | None:
        """Why `match_capable` is False, phrased for a human to act on.

        "Matching is off" and "matching found nothing" look identical from
        the outside, which is precisely the ambiguity that hid v0.2.2's
        silent no-op for a whole release. Adapters should say which setting
        is missing.
        """
        return None

    @abstractmethod
    def trigger_scan(self) -> None:
        """Ask the server to pick up new files. Best-effort: this must never
        raise, because a failed scan nudge should not fail a pull. The
        server's own scheduled scan will catch up regardless."""

    @abstractmethod
    def search_external(self, title: str, limit: int = 25) -> list[Candidate]:
        """Candidates matching `title` from the user's OWN libraries.

        Scoped server-side (rule 1). Raises LookupFailed on any transport or
        decode problem (rule 3).
        """

    @abstractmethod
    def find_playlist_for_slug(self, slug: str) -> str | None:
        """The server's id for the playlist backed by <slug>.m3u, or None if
        it has not been indexed yet. Raises LookupFailed if the server could
        not be asked.

        reconcile uses this to prove an m3u rewrite actually took effect
        before it deletes anything, so "not indexed yet" and "couldn't ask"
        must stay distinguishable.
        """

    @abstractmethod
    def playlist_item_ids(self, playlist_id: str) -> list[str]:
        """Item ids the server currently resolves for a playlist. Raises
        LookupFailed if the server could not be asked."""


class NullServer(MediaServer):
    """No media server configured.

    Exists so core never has to ask "is a server set up?" before every call.
    Scans no-op; every lookup raises LookupFailed, which is honest -- crate
    genuinely cannot tell whether the user owns a given track. Matching is
    gated on `match_capable()` upstream, so those raises are not reached in
    normal operation.
    """

    name = "none"

    def scan_capable(self) -> bool:
        return False

    def match_capable(self) -> bool:
        return False

    def unavailable_reason(self) -> str | None:
        return "no media server is configured"

    def trigger_scan(self) -> None:
        return None

    def search_external(self, title: str, limit: int = 25) -> list[Candidate]:
        raise LookupFailed("no media server is configured")

    def find_playlist_for_slug(self, slug: str) -> str | None:
        raise LookupFailed("no media server is configured")

    def playlist_item_ids(self, playlist_id: str) -> list[str]:
        raise LookupFailed("no media server is configured")
