"""APP_PROXY: everything goes through it, or none of it does."""

from __future__ import annotations

import http.server
import shutil
import threading

import httpx
import pytest
from pydantic import ValidationError

from app import extractor, resolvers, streaming
from app.config import Settings, get_settings
from app.errors import AppError
from app.extractor import DownloadPlan, MediaSource


@pytest.fixture
def proxy(monkeypatch):
    """A proxy that answers everything itself, and what it was asked for."""
    asked: list[str] = []

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self) -> None:
            asked.append(self.path)
            self.send_response(200)
            self.send_header("Content-Length", "5")
            self.end_headers()
            self.wfile.write(b"media")

        def log_message(self, *args) -> None:
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    monkeypatch.setattr(get_settings(), "proxy", f"http://127.0.0.1:{server.server_address[1]}")
    # On, as on a real server. The proxy decides all the same.
    monkeypatch.setattr(get_settings(), "block_private_media_hosts", True)
    yield asked
    server.shutdown()
    server.server_close()


def plan(needs_ffmpeg: bool) -> DownloadPlan:
    # .invalid never resolves, so only the proxy can have answered.
    source = MediaSource(url="http://media.invalid/a.mp4", headers={}, ext="mp4", protocol="http")
    return DownloadPlan(
        id="a", label="a", ext="mp4", kind="progressive", height=None, filesize=None,
        video=source, audio=None, needs_ffmpeg=needs_ffmpeg,
        container="mp4" if needs_ffmpeg else None,
    )


async def test_media_goes_through_it(proxy) -> None:
    await streaming.check_sources(plan(needs_ffmpeg=False))
    size, chunks = await streaming.open_stream(plan(needs_ffmpeg=False))
    assert (size, b"".join([c async for c in chunks])) == (5, b"media")
    assert set(proxy) == {"http://media.invalid/a.mp4"}


@pytest.mark.skipif(not shutil.which("ffmpeg"), reason="ffmpeg not installed")
async def test_so_does_what_ffmpeg_fetches(proxy) -> None:
    with pytest.raises(AppError):  # "media" isn't a video
        await streaming.open_ffmpeg_stream(plan(needs_ffmpeg=True))
    assert proxy and all(url.endswith("/a.mp4") for url in proxy)


def test_and_so_does_reading_a_link(proxy, monkeypatch) -> None:
    assert extractor._ydl_opts()["proxy"] == get_settings().proxy
    monkeypatch.setattr(
        resolvers.threads, "resolve", lambda client, url: client.get("http://page.invalid/").text
    )
    assert resolvers._resolve_sync("https://www.threads.net/@a/post/1") == "media"
    assert proxy == ["http://page.invalid/"]


@pytest.mark.parametrize("other", ["socks5://host:1080", "https://host:1", "host:3128"])
def test_a_kind_ffmpeg_would_ignore_is_refused(other: str) -> None:
    with pytest.raises(ValidationError, match="http://"):
        Settings(proxy=other)
    assert httpx.URL(Settings(proxy=" http://u:p@host:3128 ").proxy).host == "host"
