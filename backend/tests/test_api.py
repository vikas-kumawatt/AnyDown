"""API contract tests. yt-dlp is stubbed — no network is touched."""

from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from app import extractor
from app.errors import AppError, ErrorCode
from app.main import app

YT_URL = "https://www.youtube.com/watch?v=abc123"


@pytest.fixture
def client() -> TestClient:
    return TestClient(app)


@pytest.fixture
def stub_resolve(monkeypatch, youtube_info: dict):
    calls: list[str] = []

    async def fake_resolve(url: str, *, use_cache: bool = True) -> dict:
        calls.append(url)
        return youtube_info

    monkeypatch.setattr("app.main.resolve", fake_resolve)
    return calls


def test_health_says_which_commit_is_running(client: TestClient, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("APP_COMMIT", raising=False)
    assert client.get("/api/health").json()["commit"] is None
    monkeypatch.setenv("APP_COMMIT", "5177f12")
    assert client.get("/api/health").json()["commit"] == "5177f12"


def test_health_reports_engine_versions(client: TestClient) -> None:
    body = client.get("/api/health").json()
    assert body["status"] == "ok"
    assert body["ytdlp_version"]


def test_resolve_returns_expected_shape(client: TestClient, stub_resolve) -> None:
    response = client.post("/api/resolve", json={"url": YT_URL})
    assert response.status_code == 200

    body = response.json()
    assert body["platform"] == "youtube"
    assert body["title"] == "Example / Video: <test>"
    assert body["duration"] == 212
    assert body["uploader"] == "Example Channel"
    assert body["formats"]

    labels = [f["label"] for f in body["formats"]]
    assert "1080p MP4" in labels
    assert any(label.startswith("Audio only") for label in labels)

    # Internal stream URLs and headers must never leak to the client.
    assert "cdn.example.com" not in response.text
    assert "http_headers" not in response.text


def test_resolve_rejects_private_addresses(client: TestClient) -> None:
    """The gate now guards the network, not the platform list."""
    response = client.post(
        "/api/resolve", json={"url": "http://169.254.169.254/latest/meta-data/"}
    )
    assert response.status_code == 400
    assert response.json()["error"] == ErrorCode.UNSUPPORTED_URL.value


def test_resolve_rejects_missing_url(client: TestClient) -> None:
    response = client.post("/api/resolve", json={})
    assert response.status_code == 422
    assert response.json()["error"] == ErrorCode.INVALID_REQUEST.value


def test_resolve_surfaces_private_content(client: TestClient, monkeypatch) -> None:
    async def fake_resolve(url: str, *, use_cache: bool = True) -> dict:
        raise AppError(
            ErrorCode.PRIVATE_CONTENT, "Not public.", status_code=404
        )

    monkeypatch.setattr("app.main.resolve", fake_resolve)
    response = client.post(
        "/api/resolve", json={"url": "https://www.instagram.com/reel/x/"}
    )
    assert response.status_code == 404
    assert response.json()["error"] == ErrorCode.PRIVATE_CONTENT.value


def test_resolve_reports_no_formats(client: TestClient, monkeypatch) -> None:
    async def fake_resolve(url: str, *, use_cache: bool = True) -> dict:
        return {"title": "empty", "formats": []}

    monkeypatch.setattr("app.main.resolve", fake_resolve)
    response = client.post("/api/resolve", json={"url": YT_URL})
    assert response.status_code == 422
    assert response.json()["error"] == ErrorCode.NO_FORMATS.value


def test_download_rejects_unknown_format_id(
    client: TestClient, stub_resolve
) -> None:
    response = client.get(
        "/api/download", params={"url": YT_URL, "formatId": "m-999+999"}
    )
    assert response.status_code == 409
    assert response.json()["error"] == ErrorCode.INVALID_REQUEST.value
    # It retries without the cache before giving up.
    assert len(stub_resolve) == 2


def test_download_rejects_private_addresses(client: TestClient) -> None:
    response = client.get(
        "/api/download", params={"url": "http://127.0.0.1/v", "formatId": "p-18"}
    )
    assert response.status_code == 400
    assert response.json()["error"] == ErrorCode.UNSUPPORTED_URL.value


def test_download_requires_format_id(client: TestClient) -> None:
    response = client.get("/api/download", params={"url": YT_URL})
    assert response.status_code == 422


def test_download_streams_progressive_format(
    client: TestClient, stub_resolve, monkeypatch
) -> None:
    async def fake_open_stream(plan):
        assert plan.needs_ffmpeg is False

        async def chunks():
            yield b"video-bytes"

        return 11, chunks()

    monkeypatch.setattr("app.main.open_stream", fake_open_stream)

    response = client.get("/api/download", params={"url": YT_URL, "formatId": "p-18"})
    assert response.status_code == 200
    assert response.content == b"video-bytes"
    assert response.headers["content-length"] == "11"
    assert response.headers["content-type"] == "video/mp4"
    assert "attachment;" in response.headers["content-disposition"]
    assert "Example _ Video_ _test.mp4" in response.headers["content-disposition"]
    assert response.headers["cache-control"] == "no-store"
    assert "x-fallback-applied" not in response.headers


def test_oversized_merge_falls_back_to_progressive(
    client: TestClient, stub_resolve, monkeypatch
) -> None:
    from app import main

    monkeypatch.setattr(main.settings, "max_merge_bytes", 20_000_000)

    seen = {}

    async def fake_open_stream(plan):
        seen["plan"] = plan

        async def chunks():
            yield b"x"

        return 1, chunks()

    monkeypatch.setattr("app.main.open_stream", fake_open_stream)

    merge_id = "m-137+140"  # 1080p avc1 + m4a, ~63 MB in the fixture

    response = client.get(
        "/api/download", params={"url": YT_URL, "formatId": merge_id}
    )
    assert response.status_code == 200
    assert seen["plan"].kind == "progressive"
    assert response.headers["x-fallback-applied"] == seen["plan"].label


def test_concurrency_cap_returns_busy(
    client: TestClient, stub_resolve, monkeypatch
) -> None:
    from app import streaming

    monkeypatch.setattr(streaming, "_download_slots", _AlwaysLocked())

    response = client.get("/api/download", params={"url": YT_URL, "formatId": "p-18"})
    assert response.status_code == 503
    assert response.json()["error"] == ErrorCode.BUSY.value


class _AlwaysLocked:
    def locked(self) -> bool:
        return True

    async def acquire(self) -> None:  # pragma: no cover - never reached
        raise AssertionError("should not acquire")

    def release(self) -> None:  # pragma: no cover
        raise AssertionError("should not release")


def test_cors_allows_configured_origin_only(client: TestClient) -> None:
    allowed = client.options(
        "/api/resolve",
        headers={
            "Origin": "http://testserver",
            "Access-Control-Request-Method": "POST",
        },
    )
    assert allowed.headers.get("access-control-allow-origin") == "http://testserver"

    blocked = client.options(
        "/api/resolve",
        headers={
            "Origin": "https://someone-else.example",
            "Access-Control-Request-Method": "POST",
        },
    )
    assert "access-control-allow-origin" not in blocked.headers


def test_openapi_and_docs_are_disabled(client: TestClient) -> None:
    assert client.get("/docs").status_code == 404
    assert client.get("/openapi.json").status_code == 404


def test_warm_up_runs_offline() -> None:
    """Startup warm-up must never need the network, or a cold start could hang."""
    extractor.warm_up()


def test_rejected_app_key_still_carries_cors_headers(
    client: TestClient, monkeypatch
) -> None:
    """Without CORS headers the browser hides the 401 as a network failure.

    The site then said "Couldn't reach the server" for what was really a
    wrong app key, which is the one error a person can actually fix.
    """
    from app import main

    monkeypatch.setattr(main.settings, "app_key", "right-key")
    response = client.post(
        "/api/resolve",
        json={"url": YT_URL},
        headers={"Origin": "http://testserver", "X-App-Key": "wrong-key"},
    )

    assert response.status_code == 401
    assert response.json()["error"] == "UNAUTHORIZED"
    assert response.headers.get("access-control-allow-origin") == "http://testserver"


def test_extraction_errors_carry_ytdlps_own_words(
    client: TestClient, monkeypatch
) -> None:
    """The friendly line can be wrong; "Show details" must show the real one."""
    from yt_dlp.utils import DownloadError

    raw = "ERROR: [youtube] abc123: Sign in to confirm you’re not a bot."

    def blocked(url: str) -> dict:
        raise DownloadError(raw)

    monkeypatch.setattr(extractor, "_extract_sync", blocked)
    response = client.post("/api/resolve", json={"url": YT_URL})

    body = response.json()
    assert body["error"] == "BLOCKED"
    assert body["detail"] == raw


# --------------------------------------------------------------------------
# Rate limiting
# --------------------------------------------------------------------------


def _key(monkeypatch, *forwarded: str, proxies: int = 1) -> str:
    from starlette.requests import Request

    from app.main import client_key, settings

    monkeypatch.setattr(settings, "trusted_proxies", proxies)
    return client_key(Request({
        "type": "http",
        "client": ("10.0.0.9", 1234),
        "headers": [(b"x-forwarded-for", value.encode()) for value in forwarded],
    }))


def test_a_made_up_forwarded_address_does_not_reset_the_limit(monkeypatch) -> None:
    assert _key(monkeypatch, "203.0.113.7") == "203.0.113.7"
    assert _key(monkeypatch, "1.1.1.1, 203.0.113.7") == "203.0.113.7"
    assert _key(monkeypatch, "1.1.1.1", "203.0.113.7") == "203.0.113.7"


def test_more_or_no_proxies_can_be_set(monkeypatch) -> None:
    assert _key(monkeypatch, "1.1.1.1, 203.0.113.7, 10.0.0.2", proxies=2) == "203.0.113.7"
    assert _key(monkeypatch, "1.1.1.1", proxies=0) == "10.0.0.9"
    assert _key(monkeypatch) == "10.0.0.9"


def test_the_app_key_check_cant_be_talked_around(client: TestClient, monkeypatch) -> None:
    """The Host header used to be able to change which path the check saw."""
    from app import main

    monkeypatch.setattr(main.settings, "app_key", "k3y")
    for host in ("api.example", "api.example/x?", "api.example/api/health?"):
        answer = client.post("/api/resolve", json={"url": YT_URL}, headers={"Host": host})
        assert answer.status_code == 401, host
    assert client.get("/api/health").status_code == 200
    assert client.post("/api/resolve", json={}, headers={"X-App-Key": "k3y"}).status_code == 422


@pytest.mark.parametrize(
    ("ext", "kind", "expected"),
    [
        ("webm", "audio", "audio/webm"),
        ("webm", "merge", "video/webm"),
        ("mp4", "audio", "audio/mp4"),
        ("m4a", "audio", "audio/mp4"),
        ("jpg", "image", "image/jpeg"),
        ("xyz", "audio", "application/octet-stream"),
    ],
)
def test_sound_isnt_called_a_video(ext: str, kind: str, expected: str) -> None:
    from types import SimpleNamespace

    from app.main import _media_type

    assert _media_type(SimpleNamespace(ext=ext, kind=kind)) == expected
