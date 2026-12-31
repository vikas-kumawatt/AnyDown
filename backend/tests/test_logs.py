"""Logs say what broke, not who watched what."""

from __future__ import annotations

import logging

import httpx
import pytest

from app.logs import HostsOnly, set_up_logging


def _format(message: str, *args: object, exc: Exception | None = None) -> str:
    info = (type(exc), exc, None) if exc else None
    record = logging.LogRecord("app", logging.INFO, "f", 1, message, args, info)
    return HostsOnly("%(message)s").format(record)


@pytest.mark.parametrize(
    ("logged", "expected"),
    [
        ("failed for https://a.example/watch?v=SECRET now", "failed for https://a.example now"),
        ("for url 'https://a.example/x/SECRET?t=SECRET'", "for url 'https://a.example'"),
        ("via socks5://user:SECRET@proxy.example:1080 ok", "via socks5://proxy.example:1080 ok"),
        ("https://a.example?k=SECRET", "https://a.example"),
        ("no address here: 1/2", "no address here: 1/2"),
    ],
)
def test_addresses_are_cut_down_to_the_host(logged: str, expected: str) -> None:
    assert _format("%s", logged) == expected


def test_tracebacks_are_too() -> None:
    request = httpx.Request("GET", "https://a.example/SECRET?token=SECRET")
    response = httpx.Response(403, request=request)
    with pytest.raises(httpx.HTTPStatusError) as caught:
        response.raise_for_status()
    text = _format("failed", exc=caught.value)
    assert "SECRET" not in text
    assert "a.example" in text


def test_every_request_isnt_logged() -> None:
    set_up_logging("info")
    assert not logging.getLogger("httpx").isEnabledFor(logging.INFO)
    assert not logging.getLogger("httpcore").isEnabledFor(logging.INFO)
