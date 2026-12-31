"""Zero-disk streaming: source -> (optional ffmpeg) -> HTTP response.

Nothing is written to disk and nothing is buffered to completion. Two paths:

* **Direct** — a single progressive/audio stream over http(s) is proxied byte
  for byte with httpx. Upstream ``Content-Length`` is forwarded, so the phone's
  download manager shows a real progress bar.
* **ffmpeg** — needed for merged video+audio and for playlist protocols
  (HLS/DASH). ffmpeg is given the stream URLs *as inputs* and writes to
  ``pipe:1``; output is fragmented MP4 (or Matroska for VP9/Opus) so it is
  valid from the first byte and needs no seek-back to finalise.

  Note on PRD section 7.2: a single ffmpeg process cannot read two separate
  streams from one stdin, so piping both streams in is not possible. Passing the
  two URLs as inputs achieves the same goal — ffmpeg streams them itself and
  still never touches disk.
"""

from __future__ import annotations

import asyncio
import logging
import os
import re
import shutil
import unicodedata
from collections import deque
from collections.abc import AsyncIterator
from dataclasses import replace
from urllib.parse import quote, urlsplit

import anyio
import httpx

from .config import get_settings
from .errors import AppError, ErrorCode
from .extractor import DownloadPlan, MediaSource
from .platforms import is_private_host

logger = logging.getLogger(__name__)

# Caps simultaneous downloads so one client can't exhaust a free-tier instance.
_download_slots = asyncio.Semaphore(get_settings().max_concurrent_downloads)

_UNSAFE_FILENAME = re.compile(r"[^\w \-.\[\]()&'!,]+", re.UNICODE)
# What ffmpeg says, before carrying on regardless, when an input it fetches itself
# stops before its end.
_CUT_SHORT = re.compile(r"partial file|Input/output error", re.I)
# A playlist's pieces aren't asked for again. For a single file "ends prematurely"
# means nothing: ffmpeg says it, reconnects and goes on.
_PIECE_LOST = re.compile(
    r"Stream ends prematurely|Failed to open segment|partial file|Input/output error", re.I
)
_FIRST_CHUNK_TIMEOUT = 45  # ffmpeg cold start + upstream connect


# --------------------------------------------------------------------------
# Concurrency
# --------------------------------------------------------------------------


class StreamInterrupted(Exception):
    """A download that had already started can't be finished.

    The status and headers are long gone by then, so this is let through to the
    server, which drops the connection without ending the response. The browser
    then reports a failed download. Ending it normally would leave a cut-off
    video looking like a finished one.
    """


def _busy() -> AppError:
    return AppError(
        ErrorCode.BUSY,
        "The server is busy with other downloads. Try again in a moment.",
        status_code=503,
    )


def _no_ffmpeg() -> AppError:
    return AppError(
        ErrorCode.UPSTREAM_ERROR,
        "ffmpeg isn't installed on the server, so merged formats are "
        "unavailable. Pick a single-stream quality instead.",
        status_code=503,
    )


class DownloadSlot:
    """Fail-fast concurrency guard. Raises BUSY instead of queueing forever."""

    def __init__(self) -> None:
        self._acquired = False

    async def acquire(self) -> None:
        # No await between the check and the acquire, so on a single event loop
        # this cannot race.
        if _download_slots.locked():
            raise _busy()
        await _download_slots.acquire()
        self._acquired = True

    def release(self) -> None:
        if self._acquired:
            self._acquired = False
            _download_slots.release()


# --------------------------------------------------------------------------
# Filenames
# --------------------------------------------------------------------------


def build_filename(title: str | None, ext: str) -> str:
    base = (title or "download").strip()
    base = unicodedata.normalize("NFKC", base)
    base = _UNSAFE_FILENAME.sub("_", base).strip("._ ")
    base = re.sub(r"\s+", " ", base) or "download"
    return f"{base[:120]}.{ext}"


def content_disposition(filename: str) -> str:
    """RFC 6266 header with an ASCII fallback for older mobile browsers."""
    ascii_name = filename.encode("ascii", "ignore").decode("ascii") or "download"
    ascii_name = ascii_name.replace('"', "")
    return (
        f'attachment; filename="{ascii_name}"; '
        f"filename*=UTF-8''{quote(filename, safe='')}"
    )


# --------------------------------------------------------------------------
# Shared guards
# --------------------------------------------------------------------------


def _assert_public(source: MediaSource) -> None:
    """Reject media URLs pointing at private address space (SSRF defence)."""
    if get_settings().proxy or not get_settings().block_private_media_hosts:
        return  # the operator's proxy looks names up itself
    host = urlsplit(source.url).hostname or ""
    if is_private_host(host):
        logger.error("blocked non-public media host host=%s", host)
        raise AppError(
            ErrorCode.UPSTREAM_ERROR,
            "The platform returned a media address that can't be fetched.",
            status_code=502,
        )


async def _assert_public_async(*sources: MediaSource | None) -> None:
    for source in sources:
        if source is not None:
            await anyio.to_thread.run_sync(_assert_public, source)


# --------------------------------------------------------------------------
# Direct passthrough
# --------------------------------------------------------------------------


def _client() -> httpx.AsyncClient:
    settings = get_settings()
    return httpx.AsyncClient(
        # Between chunks, not in total: a long download is fine, a silent one
        # would hold its slot for good.
        timeout=httpx.Timeout(settings.upstream_timeout, read=settings.stall_timeout),
        follow_redirects=True,
        limits=httpx.Limits(max_connections=4),
        proxy=settings.way_out,
        # Not whatever proxy the environment names: that would go around the gate.
        trust_env=False,
    )


async def open_direct_stream(
    source: MediaSource,
) -> tuple[int | None, AsyncIterator[bytes]]:
    """Open an upstream stream and return (content_length, chunk iterator).

    A source with a ``chunk_size`` is fetched as consecutive Range requests no
    larger than that, the way yt-dlp itself downloads it. YouTube serves a
    single whole-file request at roughly playback speed, so a long video took
    about as long to download as to watch.
    """
    settings = get_settings()
    client = _client()
    try:
        response = await _send(client, source, 0)
    except BaseException:
        await client.aclose()
        raise

    total = _total_length(response)

    async def iterator() -> AsyncIterator[bytes]:
        current = response
        offset = 0
        try:
            while True:
                began_at = offset
                async for chunk in current.aiter_bytes(settings.chunk_size):
                    offset += len(chunk)
                    yield chunk
                await current.aclose()
                # 200 means the host ignored the Range and sent everything.
                if current.status_code != 206 or total is None or offset >= total:
                    break
                if offset == began_at:
                    raise StreamInterrupted(f"the source sent nothing at {offset}")
                current = await _send(client, source, offset)
                if current.status_code != 206:
                    # A full body now would restart from byte 0 mid-file.
                    raise StreamInterrupted(f"the source stopped honouring Range at {offset}")
                if _range_start(current) not in (None, offset):
                    raise StreamInterrupted(f"the source sent the wrong part at {offset}")
            if total is not None and offset != total:
                raise StreamInterrupted(f"got {offset} of {total} bytes")
        except (httpx.HTTPError, AppError) as exc:
            logger.warning("upstream stream interrupted: %r", exc)
            raise StreamInterrupted("the source failed partway") from exc
        finally:
            await current.aclose()
            await client.aclose()

    return total, iterator()


async def _open_parts(source: MediaSource) -> AsyncIterator[bytes]:
    """A DASH stream's pieces, one after the other."""
    async with _client() as client:
        for url in source.parts:
            response = await _send_again(client, replace(source, url=url, chunk_size=None))
            try:
                async for chunk in response.aiter_bytes(get_settings().chunk_size):
                    yield chunk
            except httpx.HTTPError as exc:
                raise StreamInterrupted("a piece failed partway") from exc
            finally:
                await response.aclose()


async def _send_again(client: httpx.AsyncClient, source: MediaSource) -> httpx.Response:
    """Hundreds of requests, so one that's refused is asked for twice more."""
    for wait in (0.5, 2):
        try:
            return await _send(client, source, 0)
        except AppError:
            await asyncio.sleep(wait)
    return await _send(client, source, 0)


async def _send(
    client: httpx.AsyncClient, source: MediaSource, offset: int
) -> httpx.Response:
    """Request the source from ``offset``, one chunk's worth when it's chunked."""
    headers = dict(source.headers)
    if source.chunk_size:
        headers["Range"] = f"bytes={offset}-{offset + source.chunk_size - 1}"
    request = client.build_request("GET", source.url, headers=headers)
    try:
        response = await client.send(request, stream=True)
    except httpx.HTTPError as exc:
        logger.warning("upstream connect failed: %s", exc)
        raise AppError(
            ErrorCode.UPSTREAM_ERROR,
            "Couldn't reach the media host. Fetch the link again.",
            status_code=502,
        ) from exc

    if response.status_code >= 400:
        status = response.status_code
        await response.aclose()
        logger.warning("upstream rejected request status=%s", status)
        raise AppError(
            ErrorCode.UPSTREAM_ERROR,
            "The media link expired or was rejected. Fetch the link again.",
            status_code=502,
        )
    return response


def _range_start(response: httpx.Response) -> int | None:
    """Where a 206 says its bytes begin, if it says."""
    match = re.match(r"\s*bytes\s+(\d+)-", response.headers.get("content-range", ""))
    return int(match[1]) if match else None


def _total_length(response: httpx.Response) -> int | None:
    """Full size of the resource: from Content-Range on a 206, else Content-Length."""
    if response.status_code == 206:
        raw = response.headers.get("content-range", "").rpartition("/")[2]
    else:
        raw = response.headers.get("content-length") or ""
    return int(raw) if raw.isdigit() else None


# --------------------------------------------------------------------------
# ffmpeg mux
# --------------------------------------------------------------------------


def _input_args(source: MediaSource, pipe_fd: int | None = None) -> list[str]:
    if pipe_fd is not None:
        return ["-i", f"pipe:{pipe_fd}"]
    args: list[str] = []
    if source.protocol in ("http", "https"):
        args += ["-reconnect", "1", "-reconnect_streamed", "1",
                 "-reconnect_delay_max", "5"]
    if source.headers:
        header_blob = "".join(f"{k}: {v}\r\n" for k, v in source.headers.items())
        args += ["-headers", header_blob]
    args += ["-i", source.url]
    return args


def _fed_by_us(source: MediaSource) -> bool:
    """Whether ffmpeg gets this input through a pipe instead of its address."""
    return bool(source.parts or (source.chunk_size and source.protocol in ("http", "https")))


def _has_playlist(inputs: list[MediaSource]) -> bool:
    return any(s.protocol not in ("http", "https") and not s.parts for s in inputs)


def build_ffmpeg_args(
    plan: DownloadPlan, pipe_fds: dict[int, int] | None = None
) -> list[str]:
    """``pipe_fds`` maps an input's index to the fd it's fed through instead."""
    settings = get_settings()
    inputs = [source for source in (plan.video, plan.audio) if source is not None]
    # A piece missing from a playlist is only worth a warning to ffmpeg.
    level = "warning" if _has_playlist(inputs) else "error"
    args = [settings.ffmpeg_path, "-hide_banner", "-loglevel", level, "-nostdin"]

    if not inputs:
        raise AppError(ErrorCode.EXTRACTION_FAILED, "No stream to download.", 500)

    for index, source in enumerate(inputs):
        args += _input_args(source, (pipe_fds or {}).get(index))

    if plan.video is not None and plan.audio is not None:
        args += ["-map", "0:v:0", "-map", "1:a:0"]
    else:
        args += ["-map", "0"]

    # Stream copy only: no re-encode, so CPU stays near zero and output starts
    # essentially immediately.
    args += ["-c", "copy"]

    container = plan.container or "mp4"
    if container == "mp4":
        args += ["-movflags", "frag_keyframe+empty_moov+default_base_moof"]
    args += ["-f", container, "pipe:1"]
    return args


def _ffmpeg_env() -> dict[str, str]:
    """ffmpeg sends http and https alike through ``http_proxy``."""
    env = {k: v for k, v in os.environ.items() if k.lower() not in ("http_proxy", "no_proxy")}
    proxy = get_settings().way_out
    if proxy:
        env["http_proxy"] = proxy
    return env


async def open_ffmpeg_stream(plan: DownloadPlan) -> tuple[None, AsyncIterator[bytes]]:
    """Start ffmpeg and return (None, chunk iterator).

    The first chunk is read here so a failing pipeline surfaces as a JSON error
    instead of a zero-byte "successful" download.
    """
    settings = get_settings()

    # ffmpeg can only fetch a URL as one request, which a throttling host (see
    # open_direct_stream) slows to playback speed. Those inputs are fetched here
    # in ranges and handed to ffmpeg through a pipe instead. So are DASH pieces.
    inputs = [source for source in (plan.video, plan.audio) if source is not None]
    pipes = {
        index: os.pipe()
        for index, source in enumerate(inputs)
        if _fed_by_us(source)
    }
    args = build_ffmpeg_args(plan, {index: read for index, (read, _) in pipes.items()})

    try:
        process = await asyncio.create_subprocess_exec(
            *args,
            stdin=asyncio.subprocess.DEVNULL,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            limit=settings.chunk_size * 4,
            pass_fds=[read for read, _ in pipes.values()],
            env=_ffmpeg_env(),
        )
    except FileNotFoundError as exc:
        for read, write in pipes.values():
            os.close(read)
            os.close(write)
        raise _no_ffmpeg() from exc

    feeders: list[asyncio.Task[None]] = []
    for index, (read, write) in pipes.items():
        os.close(read)  # ffmpeg holds its own copy now
        feeders.append(asyncio.create_task(_feed_pipe(inputs[index], write)))

    stderr_tail: deque[str] = deque(maxlen=20)
    cut_short: list[str] = []
    lost = _PIECE_LOST if _has_playlist(inputs) else _CUT_SHORT

    async def drain_stderr() -> None:
        assert process.stderr is not None
        async for line in process.stderr:
            text = line.decode("utf-8", "replace").rstrip()
            if text:
                stderr_tail.append(text)
                if not cut_short and lost.search(text):
                    cut_short.append(text)

    stderr_task = asyncio.create_task(drain_stderr())

    async def terminate() -> None:
        stderr_task.cancel()
        for feeder in feeders:
            feeder.cancel()
        if process.returncode is None:
            process.kill()
        try:
            await process.wait()
        except ProcessLookupError:
            pass

    assert process.stdout is not None
    try:
        first_chunk = await asyncio.wait_for(
            process.stdout.read(settings.chunk_size), _FIRST_CHUNK_TIMEOUT
        )
    except asyncio.TimeoutError as exc:
        await terminate()
        raise AppError(
            ErrorCode.UPSTREAM_ERROR,
            "The media host was too slow to respond. Try a lower quality.",
            status_code=504,
        ) from exc

    if not first_chunk:
        await process.wait()
        await terminate()
        detail = " | ".join(stderr_tail)
        logger.error("ffmpeg produced no output rc=%s stderr=%s",
                     process.returncode, detail)
        raise AppError(
            ErrorCode.UPSTREAM_ERROR,
            "Couldn't build this format. Try a different quality.",
            status_code=502,
        )

    async def iterator() -> AsyncIterator[bytes]:
        try:
            yield first_chunk
            while True:
                try:
                    chunk = await asyncio.wait_for(
                        process.stdout.read(settings.chunk_size), settings.stall_timeout
                    )
                except asyncio.TimeoutError as exc:
                    logger.warning("ffmpeg went quiet: %s", " | ".join(stderr_tail))
                    raise StreamInterrupted("the source stopped sending") from exc
                if not chunk:
                    break
                yield chunk
            await process.wait()
            await stderr_task
            if process.returncode != 0:
                logger.warning(
                    "ffmpeg exited rc=%s stderr=%s",
                    process.returncode,
                    " | ".join(stderr_tail),
                )
                raise StreamInterrupted("ffmpeg failed partway")
            # ffmpeg takes an input that stops short for one that has ended, and
            # exits happily with half a video.
            for feeder in feeders:
                if feeder.done() and not feeder.cancelled() and feeder.exception():
                    raise StreamInterrupted("an input failed partway") from feeder.exception()
            if cut_short:
                logger.warning("ffmpeg input cut short: %s", cut_short[0])
                raise StreamInterrupted("an input ended early")
        finally:
            # Covers normal completion and client disconnect (GeneratorExit /
            # CancelledError), so no orphaned ffmpeg process is left behind.
            await terminate()

    return None, iterator()


async def _feed_pipe(source: MediaSource, write_fd: int) -> None:
    """Stream ``source`` into a pipe ffmpeg reads as one of its inputs.

    Closing the pipe is ffmpeg's end-of-input, so it's closed however this
    ends. ffmpeg can't tell a failure from the end, so one is raised here as well,
    for open_ffmpeg_stream to find.
    """
    loop = asyncio.get_running_loop()
    transport, protocol = await loop.connect_write_pipe(
        asyncio.streams.FlowControlMixin, os.fdopen(write_fd, "wb", buffering=0)
    )
    writer = asyncio.StreamWriter(transport, protocol, None, loop)
    chunks = None
    try:
        if source.parts:
            chunks = _open_parts(source)
        else:
            _, chunks = await open_direct_stream(source)
        async for chunk in chunks:
            writer.write(chunk)
            await writer.drain()
    except ConnectionError as exc:
        # ffmpeg exited and closed its end. Its exit code says whether that's bad.
        logger.warning("ffmpeg input feed stopped: %s", exc)
    finally:
        if chunks is not None:
            await chunks.aclose()
        writer.close()


# --------------------------------------------------------------------------
# Entry point
# --------------------------------------------------------------------------


async def check_sources(plan: DownloadPlan) -> None:
    """Raise what a download would run into right away, without starting one."""
    if _download_slots.locked():
        raise _busy()
    if plan.needs_ffmpeg and shutil.which(get_settings().ffmpeg_path) is None:
        raise _no_ffmpeg()
    sources = [source for source in (plan.video, plan.audio) if source is not None]
    await _assert_public_async(*sources)
    async with _client() as client:
        for source in sources:
            response = await _send(client, source, 0)
            await response.aclose()


async def open_stream(plan: DownloadPlan) -> tuple[int | None, AsyncIterator[bytes]]:
    await _assert_public_async(plan.video, plan.audio)
    if plan.needs_ffmpeg:
        return await open_ffmpeg_stream(plan)
    source = plan.video or plan.audio
    assert source is not None
    return await open_direct_stream(source)
