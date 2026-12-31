"""Nothing that's fetched may come from inside: not directly, not by a redirect, and
not by way of ffmpeg or yt-dlp.

Here 127.0.0.1 plays the internet and 127.0.0.2 the private network.
"""

from __future__ import annotations

import http.server
import shutil
import socket
import socketserver
import threading

import httpx
import pytest
import yt_dlp

from app import extractor, gate, streaming
from app.config import get_settings
from app.errors import AppError
from app.extractor import DownloadPlan, MediaSource
from app.platforms import is_obviously_private, is_private_address, validate_source_url

SECRET = b"the private page"


@pytest.fixture
def web(monkeypatch):
    """Two hosts on one port. Yields the port and the list of requests that got in."""
    seen: list[tuple[str, str]] = []

    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def do_GET(self):
            here = self.connection.getsockname()[0]
            seen.append((here, self.path))
            port = self.server.server_address[1]
            if self.path.startswith("/inward"):
                self.send_response(302)
                self.send_header("Location", f"http://127.0.0.2:{port}/secret.mp4")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            if self.path.startswith("/list.m3u8"):
                body = (
                    "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\n"
                    f"http://127.0.0.2:{port}/secret.ts\n#EXT-X-ENDLIST\n"
                ).encode()
            else:
                body = SECRET if here == "127.0.0.2" else b"public"
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
        daemon_threads = True

    server = Server(("0.0.0.0", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    monkeypatch.setattr(gate, "is_private_address", lambda address: address != "127.0.0.1")
    monkeypatch.setattr(streaming, "is_private_host", lambda host: host == "127.0.0.2")
    monkeypatch.setattr(get_settings(), "block_private_media_hosts", True)
    yield server.server_address[1], seen
    server.shutdown()
    server.server_close()


def source(url: str, protocol="https", **more) -> MediaSource:
    return MediaSource(url, "mp4", protocol, {}, **more)


def plan(video: MediaSource, ffmpeg: bool) -> DownloadPlan:
    return DownloadPlan(
        id="p", kind="progressive", label="t", ext="mp4", height=1, filesize=None,
        video=video, audio=None, needs_ffmpeg=ffmpeg, container="mp4",
    )


async def test_a_public_address_goes_through(web) -> None:
    port, _ = web
    _, chunks = await streaming.open_direct_stream(source(f"http://127.0.0.1:{port}/a?b=c"))
    assert b"".join([c async for c in chunks]) == b"public"


async def test_a_redirect_inward_is_refused(web) -> None:
    port, seen = web
    with pytest.raises(AppError):
        await streaming.open_direct_stream(source(f"http://127.0.0.1:{port}/inward"))
    assert seen == [("127.0.0.1", "/inward")]


@pytest.mark.skipif(not shutil.which("ffmpeg"), reason="ffmpeg not installed")
@pytest.mark.parametrize(
    ("path", "protocol"), [("inward", "https"), ("list.m3u8", "m3u8_native")]
)
async def test_ffmpeg_is_held_to_it_too(web, path, protocol) -> None:
    port, seen = web
    with pytest.raises(AppError):
        await streaming.open_ffmpeg_stream(
            plan(source(f"http://127.0.0.1:{port}/{path}", protocol), ffmpeg=True)
        )
    assert ("127.0.0.1", f"/{path}") in seen
    assert not [host for host, _ in seen if host == "127.0.0.2"]


def test_yt_dlp_is_held_to_it_too(web) -> None:
    port, seen = web
    with yt_dlp.YoutubeDL({**extractor._ydl_opts(), "cachedir": False}) as ydl:
        with pytest.raises(yt_dlp.utils.DownloadError):
            ydl.extract_info(f"http://127.0.0.1:{port}/inward", download=False)
    assert ("127.0.0.1", "/inward") in seen
    assert not [host for host, _ in seen if host == "127.0.0.2"]


def test_a_tunnel_is_only_opened_to_a_public_address(web) -> None:
    """What https uses. The bytes inside are passed on as they are."""
    port, _ = web
    gate_port = int(gate.url().rsplit(":", 1)[1])

    def ask(host: str) -> bytes:
        with socket.create_connection(("127.0.0.1", gate_port), 5) as conn:
            conn.sendall(f"CONNECT {host}:{port} HTTP/1.1\r\nHost: x\r\n\r\n".encode())
            answer = conn.recv(1000)
            if b" 200 " not in answer:
                return answer
            conn.sendall(b"GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
            body = b""
            while data := conn.recv(1000):
                body += data
            return body

    assert ask("127.0.0.1").endswith(b"public")
    assert ask("127.0.0.2").startswith(b"HTTP/1.1 403")


def test_one_connection_cant_be_reused_for_another_host(web) -> None:
    port, seen = web
    with httpx.Client(proxy=gate.url()) as client:
        assert client.get(f"http://127.0.0.1:{port}/").text == "public"
        assert client.get(f"http://127.0.0.2:{port}/").status_code == 403
    assert [host for host, _ in seen] == ["127.0.0.1"]


@pytest.mark.parametrize(
    "host",
    ["127.1", "2130706433", "0x7f000001", "0177.0.0.1", "[::ffff:10.0.0.1]", "100.100.100.200",
     "169.254.169.254", "168.63.129.16", "[64:ff9b::7f00:1]", "[2002:7f00:1::]", "0"],
)
def test_every_spelling_of_a_private_address_is_refused(host) -> None:
    assert is_obviously_private(host.strip("[]"))
    with pytest.raises(AppError):
        validate_source_url(f"http://{host}/x")


def test_public_addresses_and_names_are_not() -> None:
    assert not is_private_address("1.1.1.1") and not is_private_address("2606:4700:4700::1111")
    for host in ("example.com", "8.8.8.8", "1.example.com"):
        assert not is_obviously_private(host)


def test_a_name_that_leads_inside_is_refused_before_reading(monkeypatch) -> None:
    from fastapi.testclient import TestClient

    from app import main, platforms

    async def never(*args, **kwargs):
        raise AssertionError("it was read")

    monkeypatch.setattr(main, "resolve", never)
    monkeypatch.setattr(main.settings, "block_private_media_hosts", True)
    monkeypatch.setattr(
        platforms.socket, "getaddrinfo",
        lambda *a, **k: [(2, 1, 6, "", ("93.184.216.34", 0)), (2, 1, 6, "", ("10.0.0.5", 0))],
    )
    answer = TestClient(main.app).post("/api/resolve", json={"url": "https://a.example/x"})
    assert answer.status_code == 400 and answer.json()["error"] == "UNSUPPORTED_URL"
