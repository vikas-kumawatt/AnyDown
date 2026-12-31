"""Asking how a download would go, and what the size limit changes."""

from __future__ import annotations

import http.server
import threading

import pytest
from fastapi.testclient import TestClient

from app import main, streaming
from app.extractor import build_plans, pick_fallback_plan

URL = "https://www.youtube.com/watch?v=abc123"


@pytest.fixture
def ask(monkeypatch, youtube_info):
    """Media comes from a local host. A path in ``gone`` answers 403."""
    gone: set[str] = set()

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(403 if self.path in gone else 200)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def log_message(self, *args):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    for fmt in youtube_info["formats"]:
        fmt["url"] = f"http://127.0.0.1:{server.server_address[1]}/{fmt['format_id']}"

    async def resolve(url, *, use_cache=True):
        return youtube_info

    monkeypatch.setattr(main, "resolve", resolve)
    client = TestClient(main.app)

    def run(format_id: str):
        return client.post("/api/prepare", json={"url": URL, "formatId": format_id})

    run.gone = gone
    run.client = client
    yield run
    server.shutdown()
    server.server_close()


def test_a_good_choice_is_confirmed(ask) -> None:
    answer = ask("m-137+140")
    assert answer.status_code == 200, answer.text
    assert answer.json() == {
        "formatId": "m-137+140", "label": "1080p MP4", "ext": "mp4", "lowered": False,
    }


def test_best_is_held_to_the_size_limit_and_says_so(ask, monkeypatch) -> None:
    # "Best" is 1440p, 153 MB with sound. 1080p is 63 MB.
    monkeypatch.setattr(main.settings, "max_merge_bytes", 100_000_000)
    assert ask("best").json() == {
        "formatId": "m-137+140", "label": "1080p MP4", "ext": "mp4", "lowered": True,
    }


def test_an_expired_address_is_an_error_here(ask) -> None:
    ask.gone.add("/140")
    assert ask("m-137+140").json()["error"] == "UPSTREAM_ERROR"
    assert ask("p-18").status_code == 200


def test_busy_is_an_error_here(ask, monkeypatch) -> None:
    class Full:
        def locked(self):
            return True

    monkeypatch.setattr(streaming, "_download_slots", Full())
    answer = ask("p-18")
    assert answer.status_code == 503 and answer.json()["error"] == "BUSY"


def test_an_unknown_choice_is_an_error_here(ask) -> None:
    assert ask("nope").status_code == 409


def test_a_person_opening_a_failed_download_gets_a_page(ask) -> None:
    params = {"url": URL, "formatId": "<b>"}
    page = ask.client.get("/api/download", params=params, headers={"Accept": "text/html,*/*"})
    assert page.status_code == 409 and page.headers["content-type"].startswith("text/html")
    assert "no longer available" in page.text
    assert ask.client.get("/api/download", params=params).json()["error"] == "INVALID_REQUEST"


def test_a_playlist_is_held_to_the_limit_too(hls_info) -> None:
    hls_info["formats"] += [
        {**hls_info["formats"][0], "format_id": "hls-240", "height": 240, "tbr": 200.0}
    ]
    plans = build_plans(hls_info)
    chosen, lowered = main._apply_size_guard(plans["p-hls-720"], plans)
    assert not lowered and chosen.height == 720
    main.settings.max_merge_bytes, before = 2_000_000, main.settings.max_merge_bytes
    try:
        chosen, lowered = main._apply_size_guard(plans["best"], plans)
    finally:
        main.settings.max_merge_bytes = before
    assert lowered and chosen.height == 240


def test_a_merge_of_unknown_size_is_no_fallback(youtube_info) -> None:
    for fmt in youtube_info["formats"]:
        if fmt["format_id"] == "137":
            del fmt["filesize"], fmt["tbr"]
    chosen = pick_fallback_plan(build_plans(youtube_info), 100_000_000)
    assert chosen is not None and chosen.id == "p-18"
