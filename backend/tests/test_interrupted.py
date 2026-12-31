"""Downloads that go wrong partway, over a real server and a real connection.

By then the browser has been told "200, here comes a video", so the only way left
to say it failed is to drop the connection without ending the response. In-process
test clients don't show that, hence uvicorn.
"""

from __future__ import annotations

import http.server
import shutil
import socket
import socketserver
import subprocess
import threading
import time
from collections.abc import Callable

import httpx
import pytest
import uvicorn

from app import streaming
from app.config import get_settings
from app.extractor import DownloadPlan, MediaSource
from app.main import app

needs_ffmpeg = pytest.mark.skipif(
    not (shutil.which("ffmpeg") and shutil.which("ffprobe")),
    reason="ffmpeg/ffprobe not installed",
)
BODY = bytes(range(256)) * 40
PART = 1000


@pytest.fixture(scope="module")
def api():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
    server = uvicorn.Server(uvicorn.Config(app, port=port, log_level="critical"))
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    deadline = time.time() + 20
    while not server.started:
        assert time.time() < deadline, "server didn't start"
        time.sleep(0.02)
    yield f"http://127.0.0.1:{port}"
    server.should_exit = True
    thread.join(10)


@pytest.fixture
def host():
    """Starts a media host that answers with the given function."""
    servers = []

    def start(answer: Callable[[http.server.BaseHTTPRequestHandler, int], None]) -> str:
        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                spec = self.headers.get("Range")
                answer(self, int(spec[6:].split("-")[0]) if spec else 0)

            def log_message(self, *args):
                pass

        server = socketserver.ThreadingTCPServer(("127.0.0.1", 0), Handler)
        server.daemon_threads = True
        threading.Thread(target=server.serve_forever, daemon=True).start()
        servers.append(server)
        return f"http://127.0.0.1:{server.server_address[1]}"

    yield start
    for server in servers:
        server.shutdown()
        server.server_close()


def send(request, body: bytes, *, status=200, length=None, content_range=None):
    request.send_response(status)
    if content_range:
        request.send_header("Content-Range", content_range)
    request.send_header("Content-Length", str(len(body) if length is None else length))
    request.end_headers()
    request.wfile.write(body)
    if length is not None and length != len(body):
        request.close_connection = True


def direct(url: str, chunk_size=None) -> DownloadPlan:
    return DownloadPlan(
        id="d", kind="progressive", label="t", ext="mp4", height=240, filesize=None,
        video=MediaSource(url, "mp4", "https", {}, chunk_size), audio=None,
        needs_ffmpeg=False, container="mp4",
    )


@pytest.fixture
def download(api, monkeypatch):
    def run(plan: DownloadPlan) -> bytes:
        async def plans_for(url, *, use_cache=True):
            return {"title": "t"}, {plan.id: plan}

        monkeypatch.setattr("app.main._plans_for", plans_for)
        response = httpx.get(
            f"{api}/api/download",
            params={"url": "https://example.com/v", "formatId": plan.id},
            timeout=30,
        )
        assert response.status_code == 200, response.text
        return response.content

    yield run
    deadline = time.time() + 5
    while streaming._download_slots._value != get_settings().max_concurrent_downloads:
        assert time.time() < deadline, "a download slot was never given back"
        time.sleep(0.02)


def fails(download, plan) -> None:
    with pytest.raises(httpx.RemoteProtocolError):
        download(plan)


def test_a_good_download_ends_normally(host, download):
    def answer(request, start):
        part = BODY[start : start + PART]
        send(request, part, status=206,
             content_range=f"bytes {start}-{start + len(part) - 1}/{len(BODY)}")

    assert download(direct(host(answer), PART)) == BODY


def test_a_source_that_drops_partway_fails_the_download(host, download):
    base = host(lambda request, start: send(request, BODY[:5000], length=len(BODY)))
    fails(download, direct(base))


def test_a_source_that_goes_silent_is_given_up(host, download, monkeypatch):
    monkeypatch.setattr(get_settings(), "stall_timeout", 0.5)

    def answer(request, start):
        request.send_response(200)
        request.end_headers()  # no length: nothing but the silence gives it away
        request.wfile.write(BODY)
        request.wfile.flush()
        time.sleep(5)
        request.close_connection = True

    began = time.time()
    fails(download, direct(host(answer)))
    assert time.time() - began < 4


def test_an_empty_part_ends_the_download_instead_of_looping(host, download):
    asked = []

    def answer(request, start):
        asked.append(start)
        part = BODY[start : start + PART] if start == 0 else b""
        send(request, part, status=206, content_range=f"bytes {start}-{start + 9}/{len(BODY)}")

    fails(download, direct(host(answer), PART))
    assert len(asked) < 5


def test_the_wrong_part_is_never_added_to_the_file(host, download):
    base = host(lambda request, start: send(
        request, BODY[:PART], status=206, content_range=f"bytes 0-{PART - 1}/{len(BODY)}",
    ))
    fails(download, direct(base, PART))


# --------------------------------------------------------------------------
# Through ffmpeg
# --------------------------------------------------------------------------


@pytest.fixture(scope="module")
def media(tmp_path_factory):
    folder = tmp_path_factory.mktemp("media")

    def ffmpeg(*args):
        subprocess.run(["ffmpeg", "-y", "-v", "error", *args], check=True, cwd=folder, timeout=90)

    ffmpeg("-f", "lavfi", "-i", "testsrc=size=640x360:rate=30:duration=20", "-c:v", "libx264",
           "-g", "30", "-pix_fmt", "yuv420p", "-movflags", "+faststart", "v.mp4")
    ffmpeg("-f", "lavfi", "-i", "sine=duration=20", "-c:a", "aac", "-movflags", "+faststart", "a.m4a")
    ffmpeg("-i", "v.mp4", "-c", "copy", "-hls_time", "2", "-hls_playlist_type", "vod", "h.m3u8")
    return folder


def merged(base: str, chunk_size=None) -> DownloadPlan:
    return DownloadPlan(
        id="m", kind="merge", label="t", ext="mp4", height=360, filesize=None,
        video=MediaSource(f"{base}/v.mp4", "mp4", "https", {}, chunk_size),
        audio=MediaSource(f"{base}/a.m4a", "m4a", "https", {}),
        needs_ffmpeg=True, container="mp4",
    )


def playlist(base: str) -> DownloadPlan:
    return DownloadPlan(
        id="h", kind="progressive", label="t", ext="mp4", height=360, filesize=None,
        video=MediaSource(f"{base}/h.m3u8", "mp4", "m3u8_native", {}), audio=None,
        needs_ffmpeg=True, container="mp4",
    )


def serving(media, *, cut=None, times=10**6, limit=None, missing=None):
    """Serves [media], with [cut] breaking off a third of the way, [times] times."""
    left = [times]

    def answer(request, start):
        name = request.path[1:]
        if name == missing:
            request.send_error(404)
            return
        data = (media / name).read_bytes()
        end = min(len(data), start + (limit or len(data)))
        body, broken = data[start:end], False
        if name == cut and left[0] and end > len(data) // 3:
            left[0] -= 1
            body, broken = data[start : max(start, len(data) // 3)], True
        ranged = "Range" in request.headers
        send(request, body, status=206 if ranged else 200,
             length=end - start if broken else None,
             content_range=f"bytes {start}-{end - 1}/{len(data)}" if ranged else None)

    return answer


def frames(body: bytes, tmp_path) -> int:
    path = tmp_path / "out.mp4"
    path.write_bytes(body)
    out = subprocess.run(
        ["ffprobe", "-v", "error", "-count_packets", "-select_streams", "v",
         "-show_entries", "stream=nb_read_packets", "-of", "csv=p=0", str(path)],
        capture_output=True, text=True, check=True, timeout=30,
    )
    return int(out.stdout.strip().rstrip(","))


@needs_ffmpeg
@pytest.mark.parametrize("make", [merged, playlist])
def test_good_sources_go_through(host, media, download, tmp_path, make):
    assert frames(download(make(host(serving(media)))), tmp_path) == 600


@needs_ffmpeg
def test_a_drop_ffmpeg_recovers_from_is_not_a_failure(host, media, download, tmp_path):
    base = host(serving(media, cut="v.mp4", times=1))
    assert frames(download(merged(base)), tmp_path) == 600


@needs_ffmpeg
def test_an_input_ffmpeg_loses_fails_the_download(host, media, download):
    fails(download, merged(host(serving(media, cut="v.mp4"))))


@needs_ffmpeg
def test_an_input_fed_through_a_pipe_failing_fails_the_download(host, media, download):
    fails(download, merged(host(serving(media, cut="v.mp4", limit=30_000)), 30_000))


@needs_ffmpeg
@pytest.mark.parametrize("fault", [{"cut": "h4.ts"}, {"missing": "h4.ts"}])
def test_a_playlist_with_a_piece_lost_fails_the_download(host, media, download, fault):
    fails(download, playlist(host(serving(media, **fault))))


@needs_ffmpeg
def test_ffmpeg_going_quiet_is_given_up(host, media, download, monkeypatch):
    monkeypatch.setattr(get_settings(), "stall_timeout", 1)
    good = serving(media)

    def answer(request, start):
        if request.path == "/h6.ts":
            time.sleep(8)
        good(request, start)

    began = time.time()
    fails(download, playlist(host(answer)))
    assert time.time() - began < 6
