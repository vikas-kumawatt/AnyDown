"""Reading links: only a few at once, and the same link only once.

A read can take half a minute and a good part of a small server. Without a limit,
a handful of people pasting links could fill the thread pool and stop everything.
"""

from __future__ import annotations

import asyncio
from collections.abc import Callable
from typing import Any

import anyio

from .config import get_settings
from .errors import AppError, ErrorCode

_slots = asyncio.Semaphore(get_settings().max_concurrent_reads)
_running: dict[tuple[str, str], asyncio.Task] = {}


async def read(func: Callable[[str], Any], url: str) -> Any:
    """``func(url)`` in a thread. Whoever asks for the same one meanwhile shares it."""
    key = (func.__qualname__, url)
    task = _running.get(key)
    if task is None:
        task = asyncio.create_task(_run(func, url))
        _running[key] = task
        task.add_done_callback(lambda done: _finished(key, done))
    try:
        # One caller leaving mustn't stop it for the others.
        return await asyncio.wait_for(asyncio.shield(task), get_settings().read_limit)
    except asyncio.TimeoutError as exc:
        if task.done():
            raise  # its own, not ours
        # A thread can't be stopped, so it keeps its place until it's done.
        raise AppError(
            ErrorCode.UPSTREAM_ERROR,
            "That site is taking too long to answer. Try again in a minute.",
            status_code=504,
        ) from exc


def _finished(key: tuple[str, str], task: asyncio.Task) -> None:
    _running.pop(key, None)
    if not task.cancelled():
        task.exception()  # seen, even if everyone who asked has left


async def _run(func: Callable[[str], Any], url: str) -> Any:
    try:
        await asyncio.wait_for(_slots.acquire(), get_settings().read_wait)
    except asyncio.TimeoutError as exc:
        raise AppError(
            ErrorCode.BUSY,
            "The server is busy reading other links. Try again in a moment.",
            status_code=503,
        ) from exc
    try:
        return await anyio.to_thread.run_sync(func, url)
    finally:
        _slots.release()
