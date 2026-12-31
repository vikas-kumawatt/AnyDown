"""FastAPI application: routes, CORS, rate limiting, error shape.

Deliberately no ``from __future__ import annotations`` here. slowapi wraps each
route function, and FastAPI resolves string annotations against the *wrapper's*
module globals — where the app's own models aren't defined. The result is a
pydantic body model being silently misread as a query parameter.
"""

import asyncio
import html
import logging
import os
import secrets
import shutil
import subprocess
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

import anyio
import yt_dlp
from fastapi import FastAPI, Query, Request
from fastapi.exceptions import RequestValidationError
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import HTMLResponse, JSONResponse, Response, StreamingResponse
from slowapi import Limiter
from slowapi.errors import RateLimitExceeded

from . import __version__
from .config import get_settings
from .errors import AppError, ErrorCode
from . import resolvers
from .extractor import (
    DownloadPlan,
    build_plans,
    build_plans_from_direct,
    pick_fallback_plan,
    resolve,
    warm_up,
)
from .logs import set_up_logging
from .platforms import MAX_URL_LENGTH, host_of, is_private_host, validate_source_url
from .url_normalizer import normalize
from .schemas import (
    ErrorResponse,
    FormatOption,
    HealthResponse,
    PrepareRequest,
    PrepareResponse,
    ResolveRequest,
    ResolveResponse,
)
from .streaming import (
    DownloadSlot,
    build_filename,
    check_sources,
    content_disposition,
    open_stream,
)

settings = get_settings()

set_up_logging(settings.log_level)
logger = logging.getLogger("app")

# slowapi needs a limit string at decoration time. An empty APP_RATE_LIMITS
# means "effectively unlimited" (useful for local dev) rather than no decorator.
_RATE_LIMIT = ";".join(settings.rate_limit_list) or "10000/minute"

MEDIA_TYPES = {
    "mp4": "video/mp4",
    "mkv": "video/x-matroska",
    "webm": "video/webm",
    "m4a": "audio/mp4",
    "mp3": "audio/mpeg",
    "opus": "audio/ogg",
    "jpg": "image/jpeg",
    "png": "image/png",
}


def client_key(request: Request) -> str:
    """Rate-limit key: the caller's address as our own proxy saw it.

    Each proxy adds the address it was called from to the end of
    X-Forwarded-For. Whatever comes before those is the caller's own say-so, and
    reading it let anyone reset the limit by sending a different header.
    """
    hops = settings.trusted_proxies
    if hops > 0:
        # A header sent twice is one list, in order.
        forwarded = ",".join(request.headers.getlist("x-forwarded-for"))
        addresses = [part.strip() for part in forwarded.split(",") if part.strip()]
        if addresses:
            return addresses[-hops] if len(addresses) >= hops else addresses[0]
    return request.client.host if request.client else "unknown"


# headers_enabled stays off: slowapi can only inject X-RateLimit-* when the
# endpoint takes a `response: Response` parameter, which would force every route
# to return a raw Response instead of a model. Not worth it for headers nothing
# in this app reads.
limiter = Limiter(key_func=client_key, headers_enabled=False)


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncIterator[None]:
    logger.info(
        "starting v%s yt-dlp=%s ffmpeg=%s",
        __version__,
        yt_dlp.version.__version__,
        ffmpeg_version() or "missing",
    )
    # In the background, so the health check answers while it runs.
    warming = asyncio.create_task(_warm_up())
    yield
    warming.cancel()


async def _warm_up() -> None:
    try:
        await anyio.to_thread.run_sync(warm_up)
    except Exception:  # noqa: BLE001 - an optimisation must never stop startup
        logger.warning("yt-dlp warm-up failed", exc_info=True)


app = FastAPI(
    title="All-in-One Video Downloader",
    version=__version__,
    description="Personal-use media resolver. Public content only.",
    lifespan=lifespan,
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
)

app.state.limiter = limiter

# --------------------------------------------------------------------------
# Optional shared secret (PRD section 9 upgrade path; off unless APP_APP_KEY set)
# --------------------------------------------------------------------------


class AppKeyGuard:
    """Plain ASGI, not ``@app.middleware``: that one ends a download that broke off
    as if it were complete. And the path comes from the request line, because
    ``request.url`` is put together with the caller's Host header.
    """

    def __init__(self, app) -> None:
        self.app = app

    async def __call__(self, scope, receive, send) -> None:
        if scope["type"] == "http" and self.refuses(scope):
            response = error_response(
                ErrorCode.UNAUTHORIZED, "Missing or invalid app key.", 401
            )
            await response(scope, receive, send)
            return
        await self.app(scope, receive, send)

    @staticmethod
    def refuses(scope) -> bool:
        expected = settings.shared_secret
        path = scope["path"]
        if not expected or not path.startswith("/api/"):
            return False
        if path == "/api/health" or scope["method"] == "OPTIONS":
            return False
        request = Request(scope)
        provided = request.headers.get("x-app-key") or request.query_params.get("k") or ""
        return not secrets.compare_digest(provided.encode(), expected.encode())


app.add_middleware(AppKeyGuard)

# Registered after the guard so it wraps it: the last middleware added runs
# first. The other way round, the guard's 401 left without CORS headers, and
# the browser reported a wrong app key as "couldn't reach the server".
app.add_middleware(
    CORSMiddleware,
    allow_origins=settings.cors_origin_list,
    allow_credentials=False,
    allow_methods=["GET", "POST", "OPTIONS"],
    allow_headers=["Content-Type", "X-App-Key"],
    expose_headers=["Content-Disposition", "X-Fallback-Applied"],
    max_age=600,
)


# --------------------------------------------------------------------------
# Error handling — one JSON shape everywhere
# --------------------------------------------------------------------------


def error_response(
    code: ErrorCode, message: str, status_code: int, detail: str | None = None
) -> JSONResponse:
    return JSONResponse(
        status_code=status_code,
        content=ErrorResponse(error=str(code), message=message, detail=detail).model_dump(),
    )


@app.exception_handler(AppError)
async def handle_app_error(request: Request, exc: AppError) -> Response:
    # A download is opened by the browser, so a person is looking at the answer.
    if request.scope["path"] == "/api/download" and "text/html" in request.headers.get(
        "accept", ""
    ):
        return HTMLResponse(
            '<!doctype html><meta name="viewport" content="width=device-width">'
            "<title>AnyDown</title>"
            '<body style="font:17px/1.5 system-ui;margin:3em auto;max-width:28em;padding:0 1em">'
            f"<h1>The download didn't start</h1><p>{html.escape(exc.message)}</p>"
            "<p>Go back to try again.</p>",
            status_code=exc.status_code,
        )
    return error_response(exc.code, exc.message, exc.status_code, exc.detail)


@app.exception_handler(RateLimitExceeded)
async def handle_rate_limit(request: Request, exc: RateLimitExceeded) -> JSONResponse:
    return error_response(
        ErrorCode.RATE_LIMITED,
        "Too many requests. Wait a minute and try again.",
        429,
    )


@app.exception_handler(RequestValidationError)
async def handle_validation(
    request: Request, exc: RequestValidationError
) -> JSONResponse:
    return error_response(
        ErrorCode.INVALID_REQUEST, "The request body was malformed.", 422
    )


@app.exception_handler(Exception)
async def handle_unexpected(request: Request, exc: Exception) -> JSONResponse:
    logger.exception("unhandled error path=%s", request.url.path)
    return error_response(
        ErrorCode.EXTRACTION_FAILED, "Something went wrong on the server.", 500
    )


# --------------------------------------------------------------------------
# Routes
# --------------------------------------------------------------------------


async def _assert_public_link(url: str) -> None:
    """Say so plainly here, before gate.py would refuse it halfway through a read."""
    if settings.proxy or not settings.block_private_media_hosts:
        return  # the operator's proxy looks names up itself
    if await anyio.to_thread.run_sync(is_private_host, host_of(url) or ""):
        raise AppError(
            ErrorCode.UNSUPPORTED_URL,
            "That address isn't reachable from the public internet.",
        )


async def _plan_for(url: str, format_id: str) -> tuple[dict, DownloadPlan, bool]:
    """What to send for this choice: ``(metadata, plan, whether it was lowered)``."""
    info, plans = await _plans_for(url)
    plan = plans.get(format_id)

    if plan is None:
        # The cached metadata may predate a platform-side format change.
        info, plans = await _plans_for(url, use_cache=False)
        plan = plans.get(format_id)

    if plan is None:
        raise AppError(
            ErrorCode.INVALID_REQUEST,
            "That format is no longer available. Fetch the link again.",
            status_code=409,
        )
    return info, *_apply_size_guard(plan, plans)


async def _plans_for(url: str, *, use_cache: bool = True):
    """Resolve a URL to plans, trying custom resolvers before yt-dlp.

    Returns ``(metadata, plans)``. Sites yt-dlp has no extractor for — Threads,
    TeraBox — are handled by hand first; a resolver returning nothing falls
    through, so this can only ever help.
    """
    normalized = normalize(url.strip())
    await _assert_public_link(normalized)

    if resolvers.handles(normalized):
        direct = await resolvers.resolve(normalized, use_cache=use_cache)
        if direct is not None:
            return (
                {
                    "title": direct.title,
                    "thumbnail": direct.thumbnail,
                    "duration": direct.duration,
                    "uploader": direct.uploader,
                },
                build_plans_from_direct(direct),
            )
        logger.info("custom resolver found nothing; falling back to yt-dlp")

    info = await resolve(normalized, use_cache=use_cache)
    return info, build_plans(info)


@app.post("/api/resolve", response_model=ResolveResponse)
@limiter.limit(_RATE_LIMIT)
async def api_resolve(request: Request, payload: ResolveRequest) -> ResolveResponse:
    platform = validate_source_url(payload.url)
    info, plans = await _plans_for(payload.url)

    if not plans:
        raise AppError(
            ErrorCode.NO_FORMATS,
            "No downloadable media was found at that link.",
            status_code=422,
        )

    duration = info.get("duration")
    return ResolveResponse(
        # None when we don't recognise the site — it still works, just unlabelled.
        platform=platform.id if platform else "other",
        title=str(info.get("title") or "Untitled"),
        thumbnail=info.get("thumbnail"),
        duration=int(duration) if isinstance(duration, (int, float)) else None,
        uploader=info.get("uploader") or info.get("channel"),
        formats=[
            FormatOption(
                id=plan.id,
                label=plan.label,
                ext=plan.ext,
                filesize_approx=plan.filesize,
                kind=plan.kind,
            )
            for plan in plans.values()
        ],
    )


@app.post("/api/prepare", response_model=PrepareResponse)
@limiter.limit(_RATE_LIMIT)
async def api_prepare(request: Request, payload: PrepareRequest) -> PrepareResponse:
    """Find out how a download would go, while the page can still show it.

    The download itself is a plain navigation, so whatever goes wrong there is out
    of the page's sight.
    """
    validate_source_url(payload.url)
    _, plan, lowered = await _plan_for(payload.url.strip(), payload.formatId)
    await check_sources(plan)
    return PrepareResponse(formatId=plan.id, label=plan.label, ext=plan.ext, lowered=lowered)


@app.get("/api/download")
@limiter.limit(_RATE_LIMIT)
async def api_download(
    request: Request,
    url: str = Query(min_length=1, max_length=MAX_URL_LENGTH),
    formatId: str = Query(min_length=1, max_length=128),  # noqa: N803 - public API
) -> StreamingResponse:
    """Stream the selected format straight through to the client.

    This is a GET (the PRD sketched a POST) because only a plain GET navigation
    hands the file to the browser's own download manager. A POST would force the
    SPA to buffer the whole response into a Blob first — exactly the double-hop
    the PRD rules out in section 8.
    """
    validate_source_url(url)
    info, plan, fell_back = await _plan_for(url.strip(), formatId)

    slot = DownloadSlot()
    await slot.acquire()
    try:
        content_length, chunks = await open_stream(plan)
    except BaseException:
        slot.release()
        raise

    filename = build_filename(info.get("title"), plan.ext)
    headers = {
        "Content-Disposition": content_disposition(filename),
        "Cache-Control": "no-store",
        "X-Accel-Buffering": "no",  # tell any intermediate proxy not to buffer
    }
    if content_length is not None:
        headers["Content-Length"] = str(content_length)
    if fell_back:
        headers["X-Fallback-Applied"] = plan.label

    logger.info(
        "download plan=%s kind=%s ffmpeg=%s size=%s",
        plan.id, plan.kind, plan.needs_ffmpeg, plan.filesize,
    )

    async def guarded() -> AsyncIterator[bytes]:
        try:
            async for chunk in chunks:
                yield chunk
        finally:
            slot.release()

    return StreamingResponse(
        guarded(),
        media_type=_media_type(plan),
        headers=headers,
    )


@app.get("/api/health", response_model=HealthResponse)
async def api_health() -> HealthResponse:
    return HealthResponse(
        status="ok",
        version=__version__,
        ytdlp_version=yt_dlp.version.__version__,
        ffmpeg=ffmpeg_version(),
        commit=os.environ.get("APP_COMMIT") or None,
    )


# --------------------------------------------------------------------------
# Helpers
# --------------------------------------------------------------------------


def _media_type(plan: DownloadPlan) -> str:
    kind = MEDIA_TYPES.get(plan.ext, "application/octet-stream")
    # MP4 and WebM hold either.
    return kind.replace("video/", "audio/") if plan.kind == "audio" else kind


def _apply_size_guard(
    plan: DownloadPlan, plans: dict[str, DownloadPlan]
) -> tuple[DownloadPlan, bool]:
    """Swap an oversized download that needs ffmpeg for the best one that fits.

    Guards free-tier bandwidth and request-timeout limits, not memory: the
    pipeline is a true stream, so RAM use is bounded by the chunk size.
    """
    if not plan.needs_ffmpeg or not plan.filesize:
        return plan, False
    if plan.filesize <= settings.max_merge_bytes:
        return plan, False

    fallback = pick_fallback_plan(plans, settings.max_merge_bytes)
    if fallback is None or fallback.id == plan.id:
        return plan, False

    logger.info(
        "size guard: %s (%s bytes) -> %s", plan.id, plan.filesize, fallback.id
    )
    return fallback, True


_ffmpeg_version: str | None = None
_ffmpeg_checked = False


def ffmpeg_version() -> str | None:
    """First line of `ffmpeg -version`, cached. None when ffmpeg is absent."""
    global _ffmpeg_version, _ffmpeg_checked
    if _ffmpeg_checked:
        return _ffmpeg_version
    _ffmpeg_checked = True

    binary = shutil.which(settings.ffmpeg_path)
    if binary is None:
        return None
    try:
        result = subprocess.run(  # noqa: S603 - fixed argv, no shell
            [binary, "-version"],
            capture_output=True,
            text=True,
            timeout=5,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if result.returncode != 0:
        return None
    _ffmpeg_version = result.stdout.splitlines()[0].strip() if result.stdout else None
    return _ffmpeg_version
