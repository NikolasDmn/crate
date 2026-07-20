from __future__ import annotations

import asyncio

_subscribers: set[asyncio.Queue] = set()
_loop: asyncio.AbstractEventLoop | None = None


def bind_loop(loop: asyncio.AbstractEventLoop) -> None:
    """Called once from the FastAPI lifespan so broadcast() -- invoked from
    BackgroundTasks' threadpool or APScheduler's worker threads, not the
    event loop thread -- has a loop to schedule delivery on."""
    global _loop
    _loop = loop


def subscribe() -> asyncio.Queue:
    queue: asyncio.Queue = asyncio.Queue()
    _subscribers.add(queue)
    return queue


def unsubscribe(queue: asyncio.Queue) -> None:
    _subscribers.discard(queue)


def broadcast(event: dict) -> None:
    """Thread-safe: safe to call from any thread."""
    if _loop is None:
        return
    for queue in list(_subscribers):
        _loop.call_soon_threadsafe(queue.put_nowait, event)
