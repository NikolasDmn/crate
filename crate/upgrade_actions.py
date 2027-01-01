"""What can be done with a FLAC upgrade, for the web page and the app alike.
Each answers with the whole list as it is afterwards, or refuses in HTTP terms."""

from __future__ import annotations

from typing import Callable

from fastapi import BackgroundTasks, HTTPException
from pydantic import BaseModel

from . import listen, upgrade_requests, upgrades


class Confirm(BaseModel):
    accept: bool


def _attempt(video_id: str, action: Callable[[], object]) -> None:
    if not listen.VIDEO_ID_RE.match(video_id):
        raise HTTPException(400, "bad video id")
    try:
        action()
    except upgrades.UnknownSong:
        raise HTTPException(404, "not an upgrade candidate")
    except (upgrades.Busy, upgrade_requests.RequestRefused) as exc:
        raise HTTPException(409, str(exc))


def decide(action: Callable[[str], object], video_id: str) -> dict:
    """Snooze, ignore or restore one."""
    _attempt(video_id, lambda: action(video_id))
    return upgrades.overview()


def get(video_id: str, background_tasks: BackgroundTasks) -> dict:
    """Ask Lidarr for the song's album. The lookup runs in the background."""
    _attempt(video_id, lambda: upgrade_requests.start(video_id))
    background_tasks.add_task(upgrade_requests.run, video_id)
    return upgrades.overview()


def confirm(video_id: str, accept: bool, background_tasks: BackgroundTasks) -> dict:
    _attempt(video_id, lambda: upgrade_requests.confirm(video_id, accept))
    if accept:
        background_tasks.add_task(upgrade_requests.run, video_id, confirmed=True)
    return upgrades.overview()


def retry(video_id: str) -> dict:
    _attempt(video_id, lambda: upgrade_requests.retry(video_id))
    return upgrades.overview()
