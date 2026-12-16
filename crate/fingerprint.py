"""Audio fingerprints: deciding "same recording" from the sound itself.

Names are not enough. The user's library is Lidarr-tagged, often in the
original language ("アトラスサウンドチーム"), while YouTube Music says
"ATLUS Sound Team", writes "-rain-" for "(Rain)", or titles the song in
another language entirely. A Chromaprint fingerprint doesn't care about
any of that: two encodes of one recording fingerprint alike, and two
different recordings do not.

Two halves:

* **The library index** (`index_library`). Every audio item in the user's
  OWN Jellyfin libraries is fingerprinted once and stored. Audio is
  streamed from Jellyfin by item id, so crate needs no mount of the
  library and no path translation, and only allowlisted-library items can
  ever enter the index. Indexing is deliberately slow (one file at a time,
  with a pause between files) so a first run over a large library doesn't
  hammer the disks it lives on.
* **Matching** (`best_library_match`). A pool file's fingerprint is
  compared against index entries of similar length. This feeds reconcile,
  which remains the only thing that acts on a match.
"""

from __future__ import annotations

import json
import logging
import shutil
import subprocess
import threading
import time
from array import array
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

import httpx

from . import db, jellyfin
from .config import settings

log = logging.getLogger(__name__)

FPCALC = "fpcalc"

# fpcalc's default: fingerprint the first two minutes. Plenty to tell
# recordings apart, and it bounds how much of each library file is read.
FINGERPRINT_SECONDS = 120

# One fingerprint item covers ~0.124s of audio (Chromaprint's default
# algorithm). Used to convert item counts to time.
ITEM_SECONDS = 0.1238

# Matching thresholds. Two encodes of the same recording typically
# disagree on well under 10% of fingerprint bits; unrelated audio sits
# near 50%. 0.20 leaves room for lossy encodes and slightly different
# masterings without getting near chance.
MAX_BIT_ERROR = 0.20
# The aligned overlap must cover at least this much audio, so a shared
# intro or a few seconds of silence can't carry a match on its own.
MIN_OVERLAP_SECONDS = 30.0
# How far apart the two copies may start. YouTube uploads often carry a
# few seconds of lead-in the album rip doesn't.
MAX_OFFSET_SECONDS = 15.0
# Durations further apart than this are not compared at all. Generous on
# purpose: video intros/outros make YouTube copies run long. This is only
# a speed filter; the fingerprint decides.
DURATION_WINDOW_MS = 20_000


class FingerprintError(Exception):
    """A fingerprint could not be computed. Means "unknown", never "no
    match" -- callers must not read it as evidence either way."""


def available() -> bool:
    return shutil.which(FPCALC) is not None


def _parse_fpcalc(stdout: bytes) -> list[int]:
    try:
        data = json.loads(stdout)
        fp = data["fingerprint"]
    except (ValueError, KeyError, TypeError) as exc:
        raise FingerprintError(f"unreadable fpcalc output: {exc}") from exc
    if not isinstance(fp, list) or not fp:
        raise FingerprintError("empty fingerprint")
    # fpcalc -raw prints unsigned 32-bit values; keep them that way.
    return [int(v) & 0xFFFFFFFF for v in fp]


def fingerprint_file(path: Path, timeout: float = 120.0) -> list[int]:
    """Raw Chromaprint fingerprint of a local audio file."""
    try:
        proc = subprocess.run(
            _fpcalc_cmd(str(path)),
            capture_output=True,
            timeout=timeout,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise FingerprintError(f"fpcalc failed on {path.name}: {exc}") from exc
    return _result(proc.returncode, proc.stdout, proc.stderr, path.name)


def _fpcalc_cmd(*args: str) -> list[str]:
    # -ignore-errors: a song shorter than -length ends mid-request, and
    # fpcalc 1.5 calls that a decode error ("End of file") even though the
    # fingerprint it prints is complete.
    return [FPCALC, "-ignore-errors", "-raw", "-json", "-length", str(FINGERPRINT_SECONDS), *args]


def _result(returncode: int, stdout: bytes, stderr: bytes, what: str) -> list[int]:
    """The fingerprint fpcalc printed. A nonzero exit is only a failure if
    there is no usable fingerprint: fpcalc can exit nonzero after a decode
    error late in a file while still printing a complete fingerprint."""
    try:
        fp = _parse_fpcalc(stdout)
    except FingerprintError:
        if returncode != 0:
            raise FingerprintError(
                f"fpcalc failed on {what}: {stderr.decode(errors='replace').strip()}"
            ) from None
        raise
    if returncode != 0:
        log.debug("fpcalc exited %d on %s but printed a fingerprint; using it", returncode, what)
    return fp


def _drain(stream, sink: list[bytes]) -> None:
    """Read a pipe to EOF. Run in a thread so a chatty fpcalc can never
    block on a full pipe while crate is blocked writing to it."""
    try:
        for chunk in iter(lambda: stream.read(64 * 1024), b""):
            sink.append(chunk)
    except (OSError, ValueError):
        pass


def fingerprint_library_item(item_id: str, timeout: float = 300.0) -> list[int]:
    """Fingerprint a library item by streaming it from Jellyfin into fpcalc.

    The original file is streamed (static=true, no transcode). fpcalc stops
    reading after FINGERPRINT_SECONDS, at which point the rest of the
    download is abandoned -- most of each file is never read.

    fpcalc's stdout and stderr are drained by threads from the start, and a
    watchdog kills it at the deadline. Without both, fpcalc can fill an
    output pipe and stop reading its input, while crate sits blocked
    writing that input -- a deadlock no deadline check in the write loop
    can see.
    """
    url = f"{settings.jellyfin_url.rstrip('/')}/Audio/{item_id}/stream"
    proc = subprocess.Popen(
        _fpcalc_cmd("-"),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    out: list[bytes] = []
    err: list[bytes] = []
    readers = [
        threading.Thread(target=_drain, args=(proc.stdout, out), daemon=True),
        threading.Thread(target=_drain, args=(proc.stderr, err), daemon=True),
    ]
    for t in readers:
        t.start()
    watchdog = threading.Timer(timeout, proc.kill)
    watchdog.daemon = True
    watchdog.start()
    deadline = time.monotonic() + timeout
    try:
        try:
            with httpx.Client(timeout=30.0) as client:
                with client.stream(
                    "GET", url, headers=jellyfin._auth_headers(), params={"static": "true"}
                ) as resp:
                    resp.raise_for_status()
                    for chunk in resp.iter_bytes(64 * 1024):
                        if time.monotonic() > deadline:
                            raise FingerprintError(f"timed out streaming item {item_id}")
                        proc.stdin.write(chunk)
        except (BrokenPipeError, ValueError):
            pass  # fpcalc has all it needs (or was killed) and closed its input
        except httpx.HTTPError as exc:
            raise FingerprintError(f"could not stream item {item_id}: {exc}") from exc
        try:
            proc.stdin.close()
        except (BrokenPipeError, ValueError):
            pass
        try:
            proc.wait(timeout=max(5.0, deadline - time.monotonic()))
        except subprocess.TimeoutExpired as exc:
            raise FingerprintError(f"fpcalc timed out on item {item_id}") from exc
    finally:
        watchdog.cancel()
        if proc.poll() is None:
            proc.kill()
            proc.wait()
        for t in readers:
            t.join(timeout=5.0)
    if proc.returncode != 0 and time.monotonic() > deadline:
        raise FingerprintError(f"fpcalc timed out on item {item_id}")
    return _result(proc.returncode, b"".join(out), b"".join(err), f"item {item_id}")


def pack(fp: list[int]) -> bytes:
    return array("I", fp).tobytes()


def unpack(blob: bytes) -> list[int]:
    a = array("I")
    a.frombytes(blob)
    return a.tolist()


@dataclass
class Similarity:
    bit_error: float
    offset_items: int
    overlap_items: int

    @property
    def matched(self) -> bool:
        return (
            self.bit_error <= MAX_BIT_ERROR
            and self.overlap_items * ITEM_SECONDS >= MIN_OVERLAP_SECONDS
        )


def _bit_error_at(a: list[int], b: list[int], offset: int) -> tuple[float, int]:
    """Mean fraction of differing bits with b shifted `offset` items
    against a (b[i + offset] lines up with a[i])."""
    start = max(0, -offset)
    end = min(len(a), len(b) - offset)
    n = end - start
    if n <= 0:
        return 1.0, 0
    errors = 0
    for i in range(start, end):
        errors += (a[i] ^ b[i + offset]).bit_count()
    return errors / (32 * n), n


def _positions(a: list[int]) -> dict[int, list[int]]:
    positions: dict[int, list[int]] = {}
    for i, v in enumerate(a):
        positions.setdefault(v, []).append(i)
    return positions


def compare(
    a: list[int], b: list[int], a_positions: Optional[dict[int, list[int]]] = None
) -> Similarity:
    """How alike two raw fingerprints are, at their best alignment.

    Candidate alignments come from exact item matches (the same 32-bit
    value at positions i and j votes for offset j - i), which is how
    Chromaprint/AcoustID align too; offset 0 is always tried. Only the few
    most-voted offsets are scored bit by bit, which keeps this linear.
    Pass `a_positions` (from _positions(a)) when comparing one fingerprint
    against many.
    """
    max_offset = int(MAX_OFFSET_SECONDS / ITEM_SECONDS)
    positions = a_positions if a_positions is not None else _positions(a)
    votes: dict[int, int] = {}
    for j, v in enumerate(b):
        for i in positions.get(v, ()):
            off = j - i
            if -max_offset <= off <= max_offset:
                votes[off] = votes.get(off, 0) + 1
    offsets = {0} | {off for off, _ in sorted(votes.items(), key=lambda kv: -kv[1])[:3]}

    best = Similarity(bit_error=1.0, offset_items=0, overlap_items=0)
    for off in offsets:
        err, n = _bit_error_at(a, b, off)
        if n * ITEM_SECONDS < MIN_OVERLAP_SECONDS:
            continue
        if err < best.bit_error:
            best = Similarity(bit_error=err, offset_items=off, overlap_items=n)
    return best


@dataclass
class LibraryMatch:
    candidate: jellyfin.Candidate
    similarity: Similarity


def best_library_match(
    fp: list[int], duration_ms: Optional[int]
) -> Optional[LibraryMatch]:
    """The indexed library item that sounds like `fp`, if any.

    Only items whose duration is within DURATION_WINDOW_MS are compared
    (all of them when the duration is unknown). Returns the closest match
    that clears the thresholds.
    """
    with db.get_conn() as conn:
        rows = db.library_fingerprints_near(conn, duration_ms, DURATION_WINDOW_MS)
    best: Optional[LibraryMatch] = None
    positions = _positions(fp)
    for row in rows:
        sim = compare(fp, unpack(row["fingerprint"]), positions)
        if not sim.matched:
            continue
        if best is None or sim.bit_error < best.similarity.bit_error:
            best = LibraryMatch(
                candidate=jellyfin.Candidate(
                    item_id=row["item_id"],
                    server_path=row["server_path"],
                    title=row["title"] or "",
                    artist=row["artist"],
                    duration_ms=row["duration_ms"],
                    container=row["container"],
                ),
                similarity=sim,
            )
    return best


def pool_fingerprint(video_id: str, path: Path) -> list[int]:
    """A pool file's fingerprint, computed once and cached."""
    with db.get_conn() as conn:
        cached = db.get_pool_fingerprint(conn, video_id)
    if cached is not None:
        return unpack(cached)
    fp = fingerprint_file(path)
    with db.get_conn() as conn:
        db.set_pool_fingerprint(conn, video_id, pack(fp))
    return fp


# --- library indexing ------------------------------------------------------

_index_lock = threading.Lock()
_shutdown = threading.Event()
_status: dict = {"state": "idle", "indexed": 0, "total": 0, "failed": 0, "last_error": None}


def stop_indexing() -> None:
    """Ask a running index pass to stop after the current file (shutdown)."""
    _shutdown.set()


def allow_indexing() -> None:
    """Undo stop_indexing (scheduler start)."""
    _shutdown.clear()


def index_status() -> dict:
    with db.get_conn() as conn:
        counts = db.library_fingerprint_counts(conn)
    return {**_status, **counts}


def index_library(*, delay_seconds: Optional[float] = None, stop: Optional[threading.Event] = None) -> dict:
    """Bring the fingerprint index in line with the user's libraries.

    Adds items not yet indexed, drops items the server no longer has, and
    leaves everything else alone, so after the first run each pass only
    touches what changed. Items that fail are recorded and retried on a
    later pass rather than blocking the rest.
    """
    if not _index_lock.acquire(blocking=False):
        return {"skipped": "an index run is already in progress"}
    delay = settings.fingerprint_index_delay_seconds if delay_seconds is None else delay_seconds
    try:
        _status.update(state="listing", last_error=None)
        try:
            items = jellyfin.list_external_audio()
        except jellyfin.LookupFailed as exc:
            _status.update(state="idle", last_error=str(exc))
            log.warning("fingerprint index: could not list library: %s", exc)
            return {"error": str(exc)}

        live_ids = {c.item_id for c in items}
        with db.get_conn() as conn:
            done = db.indexed_library_item_ids(conn)
            removed = db.delete_library_fingerprints_except(conn, live_ids)
        todo = [c for c in items if c.item_id not in done]
        _status.update(state="indexing", indexed=0, total=len(todo), failed=0)
        log.info(
            "fingerprint index: %d library items, %d to fingerprint, %d removed",
            len(items), len(todo), removed,
        )

        for n, cand in enumerate(todo, start=1):
            if _shutdown.is_set() or (stop is not None and stop.is_set()):
                break
            fp, error = None, None
            try:
                fp = fingerprint_library_item(cand.item_id)
            except FingerprintError as exc:
                error = str(exc)
                _status["failed"] += 1
                _status["last_error"] = error
                log.warning("fingerprint index: %s", error)
            with db.get_conn() as conn:
                db.upsert_library_fingerprint(
                    conn,
                    item_id=cand.item_id,
                    server_path=cand.server_path,
                    title=cand.title,
                    artist=cand.artist,
                    duration_ms=cand.duration_ms,
                    container=cand.container,
                    fingerprint=pack(fp) if fp else None,
                    error=error,
                )
            _status["indexed"] = n
            if n % 100 == 0:
                log.info("fingerprint index: %d/%d", n, len(todo))
            if delay > 0 and n < len(todo):
                _shutdown.wait(delay)

        _status.update(state="idle")
        return {"indexed": _status["indexed"], "failed": _status["failed"], "removed": removed}
    finally:
        _index_lock.release()
