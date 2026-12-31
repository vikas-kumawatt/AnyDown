"""The one way out: a small local proxy that only connects to public addresses.

Links and the pages behind them come from strangers, and three different programs
fetch them: this app, yt-dlp and ffmpeg. Checking an address before handing it over
isn't enough. It can redirect somewhere else, a playlist can name other addresses,
and a name can resolve differently the second time. So all three connect through
here, and the address checked is the one that's connected to.

It listens on 127.0.0.1, in a thread of its own, and never sees inside https.
"""

from __future__ import annotations

import asyncio
import logging
import socket
import threading
from urllib.parse import urlsplit

from .platforms import is_private_address

logger = logging.getLogger(__name__)

_CONNECT_TIMEOUT = 15
_HEAD_LIMIT = 64 * 1024
_CHUNK = 256 * 1024
# About one connection only. The rest of the head goes to the host unchanged.
_OWN_HEADERS = (b"proxy-", b"connection:", b"keep-alive:")

_lock = threading.Lock()
_url: str | None = None


class Refused(Exception):
    pass


def url() -> str:
    """The proxy's address, starting it the first time."""
    global _url
    with _lock:
        if _url is None:
            _url = f"http://127.0.0.1:{_start()}"
        return _url


def _start() -> int:
    ready = threading.Event()
    port: list[int] = []

    async def serve() -> None:
        server = await asyncio.start_server(_handle, "127.0.0.1", 0, limit=_HEAD_LIMIT)
        port.append(server.sockets[0].getsockname()[1])
        ready.set()
        await server.serve_forever()

    threading.Thread(target=lambda: asyncio.run(serve()), name="gate", daemon=True).start()
    if not ready.wait(10):
        raise RuntimeError("the gate didn't start")
    return port[0]


async def _open(host: str, port: int) -> tuple[asyncio.StreamReader, asyncio.StreamWriter]:
    """Connect to ``host``, unless any of its addresses isn't public."""
    loop = asyncio.get_running_loop()
    found = await loop.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    addresses = list(dict.fromkeys(info[4][0] for info in found))
    if not addresses or any(is_private_address(address) for address in addresses):
        raise Refused(host)
    failure: Exception = OSError("no address")
    for address in addresses:
        try:
            return await asyncio.wait_for(
                asyncio.open_connection(address, port), _CONNECT_TIMEOUT
            )
        except (OSError, asyncio.TimeoutError) as exc:
            failure = exc
    raise failure


async def _handle(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
    upstream = None
    try:
        head = await reader.readuntil(b"\r\n\r\n")
        line, *headers = head[:-4].split(b"\r\n")
        method, target, version = line.split(b" ")
        tunnel = method == b"CONNECT"
        parts = urlsplit(("//" if tunnel else "") + target.decode("ascii"))
        if not parts.hostname or not (tunnel or parts.scheme == "http"):
            raise ValueError(target)
        source, upstream = await _open(parts.hostname, parts.port or (443 if tunnel else 80))
        if tunnel:
            writer.write(b"HTTP/1.1 200 Connection established\r\n\r\n")
        else:
            # One request per connection, or the next could be for another host.
            path = parts.path or "/"
            if parts.query:
                path += "?" + parts.query
            kept = [h for h in headers if not h.lower().startswith(_OWN_HEADERS)]
            first = b" ".join((method, path.encode("ascii"), version))
            upstream.write(b"\r\n".join([first, *kept, b"Connection: close", b"", b""]))
        # Until either end is done. A caller only stops sending when it leaves.
        both = [
            asyncio.create_task(_pump(reader, upstream)),
            asyncio.create_task(_pump(source, writer)),
        ]
        try:
            await asyncio.wait(both, return_when=asyncio.FIRST_COMPLETED)
        finally:
            for one in both:
                one.cancel()
    except Refused as exc:
        logger.error("refused a non-public host host=%s", exc)
        _answer(writer, b"403 Forbidden")
    except (ValueError, UnicodeError, asyncio.LimitOverrunError):
        _answer(writer, b"400 Bad Request")
    except asyncio.IncompleteReadError:
        pass
    except (OSError, asyncio.TimeoutError) as exc:
        logger.info("couldn't connect: %r", exc)
        _answer(writer, b"502 Bad Gateway")
    finally:
        for end in (upstream, writer):
            if end is not None:
                end.close()


def _answer(writer: asyncio.StreamWriter, status: bytes) -> None:
    writer.write(
        b"HTTP/1.1 " + status + b"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    )


async def _pump(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
    try:
        while data := await reader.read(_CHUNK):
            writer.write(data)
            await writer.drain()
        if writer.can_write_eof():
            writer.write_eof()
    except OSError:
        # Cut, not ended: whoever's reading mustn't take it for the end.
        writer.transport.abort()
