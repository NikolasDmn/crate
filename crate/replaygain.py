from __future__ import annotations

import logging
import subprocess
from pathlib import Path

from .config import settings

log = logging.getLogger(__name__)


def apply_replaygain(paths: list[Path]) -> None:
    """Run rsgain on the given files (track gain by default, per the design
    doc: these are mixed-source playlist dumps, not cohesive albums, so
    per-track gain makes more sense than album gain in the common case).
    """
    if not paths:
        return

    # "-s i" is what writes the tags. Without it rsgain only prints what it measured.
    mode = settings.rsgain_mode.lower()
    if mode == "album":
        # -a treats the given files as one album; group per playlist folder
        # so each playlist's batch gets its own album gain calculation.
        by_dir: dict[str, list[str]] = {}
        for p in paths:
            by_dir.setdefault(str(p.parent), []).append(str(p))
        for files in by_dir.values():
            _run(["rsgain", "custom", "-s", "i", "-a", *files])
    else:
        _run(["rsgain", "custom", "-s", "i", *[str(p) for p in paths]])


def _run(cmd: list[str]) -> None:
    try:
        subprocess.run(cmd, check=True, capture_output=True, text=True)
    except FileNotFoundError:
        log.error("rsgain binary not found -- ReplayGain skipped")
    except subprocess.CalledProcessError as exc:
        log.error("rsgain failed: %s", exc.stderr or exc.stdout)
