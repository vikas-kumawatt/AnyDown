"""Request/response models for the public API (PRD section 8)."""

from __future__ import annotations

from pydantic import BaseModel, Field

from .platforms import MAX_URL_LENGTH


class ResolveRequest(BaseModel):
    url: str = Field(min_length=1, max_length=MAX_URL_LENGTH)


class FormatOption(BaseModel):
    id: str
    label: str
    ext: str
    filesize_approx: int | None = None
    kind: str  # "progressive" | "merge" | "audio"


class ResolveResponse(BaseModel):
    platform: str
    title: str
    thumbnail: str | None = None
    duration: int | None = None
    uploader: str | None = None
    formats: list[FormatOption]


class PrepareRequest(BaseModel):
    url: str = Field(min_length=1, max_length=MAX_URL_LENGTH)
    formatId: str = Field(min_length=1, max_length=128)  # noqa: N815 - public API


class PrepareResponse(BaseModel):
    """What /api/download will send, if it's asked for ``formatId`` now."""

    formatId: str  # noqa: N815 - public API
    label: str
    ext: str
    # True when what was asked for is over the size limit, and this is instead.
    lowered: bool


class HealthResponse(BaseModel):
    status: str
    version: str
    ytdlp_version: str
    ffmpeg: str | None
    # Which commit it was built from, if the build said.
    commit: str | None = None


class ErrorResponse(BaseModel):
    error: str
    message: str
    # The underlying error verbatim, when there is one (e.g. yt-dlp's text).
    detail: str | None = None
