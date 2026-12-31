"""What ends up in the logs: enough to tell what broke, not who watched what."""

import logging
import re

# Everything after the host: paths name the video, and queries can hold keys
# that open it.
_ADDRESS = re.compile(r"(\w+://)(?:[^\s/@\"']*@)?([^\s/?#\"'<>]+)[^\s\"'<>]*")


class HostsOnly(logging.Formatter):
    """Cuts addresses down to the host, in tracebacks and other libraries' words too."""

    def format(self, record: logging.LogRecord) -> str:
        return _ADDRESS.sub(r"\1\2", super().format(record))


def set_up_logging(level: str) -> None:
    handler = logging.StreamHandler()
    handler.setFormatter(HostsOnly("%(asctime)s %(levelname)s %(name)s %(message)s"))
    logging.basicConfig(level=level.upper(), handlers=[handler])
    # One line for each request, address and all.
    for name in ("httpx", "httpcore"):
        logging.getLogger(name).setLevel(logging.WARNING)
