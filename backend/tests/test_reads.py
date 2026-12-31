"""How many links are read at once."""

from __future__ import annotations

import asyncio
import threading
import time

import pytest

from app import reads
from app.config import get_settings
from app.errors import AppError, ErrorCode


class Counted:
    def __init__(self, takes: float) -> None:
        self.takes, self.now, self.most, self.total = takes, 0, 0, 0
        self.lock = threading.Lock()

    def reader(self, url: str) -> str:
        with self.lock:
            self.now += 1
            self.total += 1
            self.most = max(self.most, self.now)
        time.sleep(self.takes)
        with self.lock:
            self.now -= 1
        return url.upper()


@pytest.fixture(autouse=True)
def slots(monkeypatch):
    monkeypatch.setattr(reads, "_slots", asyncio.Semaphore(get_settings().max_concurrent_reads))


async def test_only_a_few_different_links_at_once() -> None:
    count = Counted(0.05)
    results = await asyncio.gather(*(reads.read(count.reader, f"u{i}") for i in range(20)))
    assert results == [f"U{i}" for i in range(20)]
    assert count.most == get_settings().max_concurrent_reads and count.total == 20


async def test_the_same_link_is_read_once() -> None:
    count = Counted(0.1)
    tasks = [asyncio.create_task(reads.read(count.reader, "same")) for _ in range(8)]
    await asyncio.sleep(0.02)
    tasks[0].cancel()  # the one who asked first leaving changes nothing for the rest
    results = await asyncio.gather(*tasks, return_exceptions=True)
    assert results[1:] == ["SAME"] * 7 and count.total == 1
    assert not reads._running


async def test_waiting_too_long_is_busy(monkeypatch) -> None:
    monkeypatch.setattr(get_settings(), "read_wait", 0.05)
    count = Counted(0.4)
    results = await asyncio.gather(
        *(reads.read(count.reader, f"u{i}") for i in range(5)), return_exceptions=True
    )
    busy = [r for r in results if isinstance(r, AppError)]
    assert len(busy) == 5 - get_settings().max_concurrent_reads
    assert busy[0].code is ErrorCode.BUSY and busy[0].status_code == 503
    assert await reads.read(count.reader, "after") == "AFTER"


async def test_whoever_asks_is_told_when_it_takes_too_long(monkeypatch) -> None:
    monkeypatch.setattr(get_settings(), "read_limit", 0.05)
    count = Counted(0.3)
    with pytest.raises(AppError) as caught:
        await reads.read(count.reader, "slow")
    assert caught.value.status_code == 504 and "too long" in caught.value.message
    # Still going, so asking again waits for that one instead of starting another.
    monkeypatch.setattr(get_settings(), "read_limit", 5)
    assert await reads.read(count.reader, "slow") == "SLOW" and count.total == 1


async def test_a_timeout_of_its_own_is_passed_on() -> None:
    def fails(url: str) -> None:
        raise asyncio.TimeoutError("the site's")

    with pytest.raises(asyncio.TimeoutError, match="the site's"):
        await reads.read(fails, "u")
