"""Keeps yt-dlp current inside a running container, without trusting a new
version blindly: each is installed beside the one in use, has to fetch a
song first, and can be taken back.

    python3 -m crate.ytdlp_update          look for a newer version and try it
    python3 -m crate.ytdlp_update undo     go back to the one before

YouTube changes far more often than crate is released, so the version in the
image stops working within weeks. Versions live in YTDLP_DIR, and the
entrypoint puts `current` in front of the image's own. A running crate has
loaded its version already, and uses a new one from its next start.
"""

from __future__ import annotations

import importlib.metadata
import os
import shutil
import subprocess
import sys
import urllib.request
from json import load
from pathlib import Path

HOME = Path(os.environ.get("YTDLP_DIR", "/opt/yt-dlp"))
CURRENT, PREVIOUS, REFUSED = HOME / "current", HOME / "previous", HOME / "refused"

# One song, the way crate fetches them: find its audio, and get the start of it.
_TRIAL = """
import sys, yt_dlp
with yt_dlp.YoutubeDL({"quiet": True, "format": "bestaudio[ext=m4a]/bestaudio/best", "socket_timeout": 15}) as ydl:
    info = ydl.extract_info("https://music.youtube.com/watch?v=lYBUbBu4W08", download=False)
    request = yt_dlp.networking.Request(info["url"], headers={**info.get("http_headers", {}), "Range": "bytes=0-65535"})
    sys.exit(0 if len(ydl.urlopen(request).read(65536)) > 10000 else 1)
"""


def _say(text: str) -> None:
    print(f"[yt-dlp] {text}", flush=True)


def _newest() -> str:
    with urllib.request.urlopen("https://pypi.org/pypi/yt-dlp/json", timeout=20) as answer:
        return load(answer)["info"]["version"]


def _in_use() -> str:
    """The version crate loads at its next start."""
    return CURRENT.resolve().name if CURRENT.exists() else importlib.metadata.version("yt-dlp")


def _install(version: str, folder: Path) -> None:
    subprocess.run(
        [sys.executable, "-m", "pip", "install", "--quiet", "--no-cache-dir", "--disable-pip-version-check",
         "--no-input", "--target", str(folder), f"yt-dlp[default]=={version}"],
        check=True, timeout=100,
    )


def _works(folder: Path) -> bool:
    """A folder without a yt-dlp tries the one in the image."""
    try:
        done = subprocess.run([sys.executable, "-c", _TRIAL], env={**os.environ, "PYTHONPATH": str(folder)},
                              capture_output=True, text=True, timeout=45)
    except subprocess.TimeoutExpired:
        return False
    if done.returncode:
        _say((done.stderr.strip().splitlines() or ["no reason given"])[-1][:300])
    return done.returncode == 0


def _point(link: Path, folder: Path | None) -> None:
    """In one step, so that crate never starts without one."""
    if folder is None:
        link.unlink(missing_ok=True)
        return
    fresh = link.with_name(f"{link.name}.new")
    fresh.unlink(missing_ok=True)
    fresh.symlink_to(folder)
    fresh.replace(link)


def _version(text: str) -> tuple[int, ...]:
    return tuple(int(part) if part.isdigit() else 0 for part in text.split("."))


def update() -> bool:
    """Whether another version is in use now."""
    newest, now = _newest(), _in_use()
    if _version(newest) <= _version(now):
        _say(f"{now} is the newest")
        return False
    if REFUSED.exists() and REFUSED.read_text().strip() == newest:
        _say(f"staying on {now}, {newest} was taken back")
        return False
    HOME.mkdir(parents=True, exist_ok=True)
    fresh, folder = HOME / f"{newest}.new", HOME / newest
    shutil.rmtree(fresh, ignore_errors=True)
    try:
        _install(newest, fresh)
        # When the one in use can't either, there is nothing to lose.
        if not _works(fresh) and _works(CURRENT):
            _say(f"staying on {now}, {newest} could not fetch a song. It is tried again next time")
            return False
        shutil.rmtree(folder, ignore_errors=True)
        fresh.rename(folder)
    finally:
        shutil.rmtree(fresh, ignore_errors=True)
    before = CURRENT.resolve() if CURRENT.exists() else None
    _point(PREVIOUS, before)
    _point(CURRENT, folder)
    for old in HOME.iterdir():
        if old.is_dir() and not old.is_symlink() and old not in (folder, before):
            shutil.rmtree(old, ignore_errors=True)
    _say(f"{now} -> {newest}, used from crate's next start")
    return True


def undo() -> bool:
    """Back to the version before, and away from this one for good."""
    if not CURRENT.exists():
        _say(f"{_in_use()} came with crate, there is none before it")
        return False
    REFUSED.write_text(CURRENT.resolve().name)
    _point(CURRENT, PREVIOUS.resolve() if PREVIOUS.exists() else None)
    _point(PREVIOUS, None)
    _say(f"back to {_in_use()}, used from crate's next start")
    return True


if __name__ == "__main__":
    try:
        undo() if sys.argv[1:] == ["undo"] else update()
    except Exception as exc:  # noqa: BLE001 -- the version in use keeps working
        _say(f"not updated: {exc}")
        sys.exit(1)
