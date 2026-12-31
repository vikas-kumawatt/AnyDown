"""Mirrors the Kotlin ThreadsParserTest and TeraboxParserTest.

Parsing only — no network. The fetching half is a few lines of httpx; the
parsing is where the risk lives, because it reads markup we don't control.
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from app.extractor import build_plans_from_direct
from app.resolvers import terabox, threads
from app.resolvers import DirectMedia, DirectResult


def page(body: str) -> str:
    return (
        "<html><head>\n"
        '<meta property="og:title" content="Tanisha (@tanisha.xoco) on Threads" />\n'
        '<meta property="og:image" content="https://scontent.cdninstagram.com/v/thumb.jpg" />\n'
        f"</head><body><script>{body}</script></body></html>"
    )


# --- Threads -------------------------------------------------------------


def test_threads_pulls_videos_best_first() -> None:
    html = page(
        r"""{"video_versions":[
          {"type":101,"width":720,"height":1280,"url":"https:\/\/scontent.cdninstagram.com\/v\/hi.mp4?oe=1"},
          {"type":102,"width":480,"height":852,"url":"https:\/\/scontent.cdninstagram.com\/v\/lo.mp4?oe=2"}
        ]}"""
    )
    result = threads.parse(html)
    assert result is not None
    assert result.title == "Tanisha"
    assert result.uploader == "tanisha.xoco"
    assert len(result.media) == 2
    assert result.media[0].height == 1280
    assert result.media[0].label == "1280p MP4"
    # Escaped slashes in the embedded JSON must be resolved.
    assert result.media[0].url.startswith("https://scontent.cdninstagram.com/v/hi.mp4")
    assert result.media[1].height == 852
    assert all(m.kind == "progressive" for m in result.media)


def test_threads_falls_back_to_scanning_for_cdn_mp4s() -> None:
    """Meta reshapes these payloads; an unknown shape must still yield media."""
    html = page(
        r"""{"some_new_shape":{"playable":"https:\/\/scontent.cdninstagram.com\/v\/clip.mp4?x=1"}}"""
    )
    result = threads.parse(html)
    assert result is not None
    assert len(result.media) == 1
    assert result.media[0].label == "Original quality (MP4)"


def test_threads_does_not_mistake_an_off_cdn_mp4_for_the_video() -> None:
    result = threads.parse(page('{"tracking":"https://example.com/analytics/beacon.mp4"}'))
    assert result is not None
    assert all(m.kind != "progressive" for m in result.media)
    assert all("example.com" not in m.url for m in result.media)


def test_threads_returns_none_when_nothing_is_on_a_media_cdn() -> None:
    html = (
        "<html><head>"
        '<meta property="og:image" content="https://example.com/logo.png" />'
        '</head><body><script>{"x":"https://example.com/a.mp4"}</script></body></html>'
    )
    assert threads.parse(html) is None


def test_threads_offers_images_when_there_is_no_video() -> None:
    html = page(
        r"""{"image_versions2":{"candidates":[
          {"width":1080,"height":1350,"url":"https:\/\/scontent.cdninstagram.com\/v\/big.jpg"},
          {"width":640,"height":800,"url":"https:\/\/scontent.cdninstagram.com\/v\/mid.jpg"},
          {"width":320,"height":400,"url":"https:\/\/scontent.cdninstagram.com\/v\/small.jpg"},
          {"width":150,"height":190,"url":"https:\/\/scontent.cdninstagram.com\/v\/tiny.jpg"}
        ]}}"""
    )
    result = threads.parse(html)
    assert result is not None
    # Capped at three; the same picture at ten sizes isn't a choice.
    assert len(result.media) == 3
    assert all(m.kind == "image" for m in result.media)
    assert result.media[0].label == "Image 1350px (JPG)"


def test_threads_prefers_video_over_images() -> None:
    html = page(
        r"""{"video_versions":[{"height":720,"url":"https:\/\/scontent.cdninstagram.com\/v\/a.mp4"}],
         "image_versions2":{"candidates":[{"height":720,"url":"https:\/\/scontent.cdninstagram.com\/v\/a.jpg"}]}}"""
    )
    result = threads.parse(html)
    assert result is not None
    assert len(result.media) == 1
    assert result.media[0].kind == "progressive"


def test_threads_deduplicates_the_same_video() -> None:
    html = page(
        r"""{"video_versions":[
          {"height":720,"url":"https:\/\/scontent.cdninstagram.com\/v\/a.mp4?token=1"},
          {"height":720,"url":"https:\/\/scontent.cdninstagram.com\/v\/a.mp4?token=2"}
        ]}"""
    )
    result = threads.parse(html)
    assert result is not None and len(result.media) == 1


def test_threads_carries_required_headers() -> None:
    html = page(
        '{"video_versions":[{"height":720,'
        '"url":"https://scontent.cdninstagram.com/v/a.mp4"}]}'
    )
    result = threads.parse(html)
    assert result is not None
    assert "User-Agent" in result.media[0].headers
    assert "Referer" in result.media[0].headers


def test_threads_takes_only_the_linked_post_from_a_page_with_several() -> None:
    """The same page the Android tests read."""
    html = (Path(__file__).parents[2] / "testdata" / "threads_several_posts.html").read_text()

    def names(code: str | None) -> list[str]:
        result = threads.parse(html, code)
        return [m.url.rsplit("/", 1)[1].split("?")[0] for m in result.media] if result else []

    assert names("MINE_-1") == ["mine.mp4"]
    assert names("QUOTED1") == ["quoted.mp4"]
    assert names("ALBUM1") == ["part1.mp4", "part2.mp4"]
    assert names("PHOTO1") == ["photo.jpg"]
    for missing in ("TEXT1", "ELSEWHERE"):
        with pytest.raises(threads.PostNotFound):
            names(missing)
    # The same data as text inside more JSON.
    posts = [
        json.dumps({"code": c, "video_versions": [{"url": f"https://a.fbcdn.net/{c}.mp4"}]})
        for c in "AB"
    ]
    nested = threads.parse(f"<script>{json.dumps({'s': posts[0], 't': posts[1]})}</script>", "B")
    assert nested is not None and [m.url for m in nested.media] == ["https://a.fbcdn.net/B.mp4"]
    # Nothing to tell posts apart by: as before.
    plain = page('{"video_versions":[{"url":"https://scontent.cdninstagram.com/v/a.mp4"}]}')
    result = threads.parse(plain, "MINE_-1")
    assert result is not None and len(result.media) == 1


def test_threads_finds_the_code_in_a_link() -> None:
    assert threads.post_code("https://www.threads.net/@some.one/post/C8x_-1a/?x=1") == "C8x_-1a"
    assert threads.post_code("https://www.threads.com/t/C8x") == "C8x"
    assert threads.post_code("https://www.threads.com/share/abc/") is None


def test_threads_handles_only_its_own_hosts() -> None:
    for url in (
        "https://www.threads.net/@u/post/1",
        "https://threads.com/@u/post/1",
        "https://www.threads.com/share/abc/",
    ):
        assert threads.handles(url), url
    for url in ("https://instagram.com/p/1", "https://notthreads.net/x", "not a url"):
        assert not threads.handles(url), url


# --- TeraBox -------------------------------------------------------------


def test_terabox_recognises_the_domains_it_rotates_through() -> None:
    for url in (
        "https://terabox.com/s/1abc",
        "https://www.terabox.com/s/1abc",
        "https://1024terabox.com/s/1abc",
        "https://www.4funbox.com/s/1abc",
        "https://nephobox.com/s/1abc",
        "https://terasharelink.com/s/1abc",
        "https://freeterabox.com/s/1abc",
    ):
        assert terabox.handles(url), url

    for url in (
        "https://youtube.com/watch?v=1",
        "https://notterabox.com/s/1abc",
        "https://terabox.com.evil.net/s/1abc",
        "not a url",
    ):
        assert not terabox.handles(url), url


def test_terabox_extracts_the_share_id() -> None:
    """The /s/ form carries a leading "1" the API doesn't want."""
    assert terabox.extract_surl("https://terabox.com/s/1AbCdEf") == "AbCdEf"
    assert terabox.extract_surl("https://terabox.com/s/1AbCdEf?x=1") == "AbCdEf"
    assert terabox.extract_surl(
        "https://terabox.com/wap/share/filelist?surl=AbCdEf"
    ) == "AbCdEf"
    assert terabox.extract_surl("https://terabox.com/main?category=all") is None


def test_terabox_finds_jstoken_in_each_form() -> None:
    token = "A1B2C3D4E5F6A7B8C9D0E1F2A3B4C5D6E7F8A9B0"
    for html in (
        f'<script>var x = {{"jsToken":"{token}"}};</script>',
        f"<script>fn%28%22{token}%22%29</script>",
        f'<script>fn("{token}")</script>',
        f"window.locals = {{jsToken: '{token}'}}",
    ):
        assert terabox.extract_js_token(html) == token, html
    assert terabox.extract_js_token("<html>no token here</html>") is None


def test_terabox_parses_the_file_list() -> None:
    body = """
    {"errno":0,"shareid":123,"uk":456,"list":[
      {"fs_id":9,"isdir":0,"server_filename":"Holiday clip.mp4","size":"48211234",
       "thumbs":{"url1":"https://thumb/s.jpg","url3":"https://thumb/l.jpg"},
       "dlink":"https://d.terabox.com/file/abc?fid=9"}
    ]}
    """
    result = terabox.parse_share_info(body)
    assert result is not None
    assert result.title == "Holiday clip.mp4"
    # Largest thumbnail wins.
    assert result.thumbnail == "https://thumb/l.jpg"
    assert len(result.media) == 1

    media = result.media[0]
    assert media.url == "https://d.terabox.com/file/abc?fid=9"
    assert media.ext == "mp4"
    # Size arrives as a quoted string, not a number.
    assert media.size_bytes == 48_211_234
    assert media.kind == "progressive"
    assert media.headers["Referer"] == "https://www.terabox.com/"


def test_terabox_skips_folders() -> None:
    body = """
    {"errno":0,"list":[
      {"fs_id":1,"isdir":1,"server_filename":"My folder"},
      {"fs_id":2,"isdir":0,"server_filename":"clip.mp4","size":100,
       "dlink":"https://d.terabox.com/file/x"}
    ]}
    """
    result = terabox.parse_share_info(body)
    assert result is not None
    assert len(result.media) == 1
    assert result.media[0].label == "clip.mp4"


def test_terabox_classifies_images_by_extension() -> None:
    body = (
        '{"list":[{"isdir":0,"server_filename":"photo.JPG","size":900,'
        '"dlink":"https://d.terabox.com/file/p"}]}'
    )
    result = terabox.parse_share_info(body)
    assert result is not None
    assert result.media[0].ext == "jpg"
    assert result.media[0].kind == "image"


def test_terabox_returns_none_when_nothing_is_downloadable() -> None:
    """An expired token or private share returns a body with no dlink."""
    assert terabox.parse_share_info('{"errno":2,"list":[]}') is None
    assert terabox.parse_share_info('{"errno":-9,"show_msg":"expired"}') is None
    assert terabox.parse_share_info(
        '{"list":[{"isdir":0,"server_filename":"x.mp4","size":1}]}'
    ) is None
    assert terabox.parse_share_info("not json at all") is None


def test_terabox_builds_its_two_endpoints() -> None:
    assert "surl=abc" in terabox.share_page_url("abc")
    info = terabox.share_info_url("abc", "TOKEN")
    assert "shorturl=abc" in info
    assert "jsToken=TOKEN" in info
    assert "root=1" in info


# --- plans from direct media --------------------------------------------


def test_direct_media_becomes_streamable_plans() -> None:
    """A direct URL is just a progressive source, so streaming needs no new path."""
    body = """
    {"list":[
      {"isdir":0,"server_filename":"one.mp4","size":10,"dlink":"https://d/1"},
      {"isdir":0,"server_filename":"two.jpg","size":20,"dlink":"https://d/2"}
    ]}
    """
    result = terabox.parse_share_info(body)
    assert result is not None

    plans = build_plans_from_direct(result)
    assert len(plans) == 2

    first, second = plans.values()
    assert first.kind == "progressive"
    assert first.needs_ffmpeg is False
    assert first.video is not None
    assert first.video.url == "https://d/1"
    assert first.video.headers["Referer"] == "https://www.terabox.com/"
    assert first.filesize == 10

    assert second.kind == "image"


def test_a_choice_still_means_the_same_video_after_a_post_is_edited() -> None:
    def ids(*urls: str) -> list[str]:
        media = tuple(
            DirectMedia(url=url, label="v", ext="mp4", height=None, size_bytes=None, kind="video")
            for url in urls
        )
        return list(build_plans_from_direct(DirectResult(title="t", thumbnail=None, media=media)))

    one, two = ids("https://a.example/v/one.mp4?sig=1", "https://a.example/v/two.mp4?sig=1")
    assert ids("https://b.example/v/two.mp4?sig=2", "https://b.example/v/new.mp4")[0] == two
    # The same address twice is two choices still, and nothing else takes a gone one's id.
    assert len(set(ids("https://a.example/v/one.mp4", "https://a.example/v/one.mp4"))) == 2
    assert one not in ids("https://b.example/v/two.mp4", "https://b.example/v/new.mp4")


# --- caching ------------------------------------------------------------


async def test_resolved_posts_are_cached_for_the_download(monkeypatch) -> None:
    """/api/download re-resolves; it must not scrape the page a second time."""
    from app import resolvers

    calls: list[str] = []
    result = threads.parse(page('"video_versions":[{"url":"https://scontent.cdninstagram.com/v.mp4"}]'))
    assert result is not None

    def fake_resolve_sync(url: str):
        calls.append(url)
        return result

    monkeypatch.setattr(resolvers, "_resolve_sync", fake_resolve_sync)

    url = "https://www.threads.net/@a/post/xyz"
    assert await resolvers.resolve(url) is result
    assert await resolvers.resolve(url) is result
    assert calls == [url]


async def test_a_failed_resolve_is_retried(monkeypatch) -> None:
    from app import resolvers

    calls: list[str] = []

    def fake_resolve_sync(url: str) -> None:
        calls.append(url)

    monkeypatch.setattr(resolvers, "_resolve_sync", fake_resolve_sync)

    url = "https://www.threads.net/@a/post/xyz"
    await resolvers.resolve(url)
    await resolvers.resolve(url)
    assert len(calls) == 2


@pytest.mark.parametrize("url", [
    "file:///etc/passwd?.mp4",
    "ftp://scontent.cdninstagram.com/v/a.mp4",
    "https://evil.com/cdninstagram.com/a.mp4",
    "https://scontent.cdninstagram.com.evil.com/a.mp4",
    "https://evilfbcdn.net/a.mp4",
    "https://scontent.cdninstagram.com@evil.com/a.mp4",
])
def test_threads_takes_nothing_that_is_not_on_the_media_cdn(url) -> None:
    for html in (
        '<script>{"video_versions":[{"height":720,"url":"%s"}]}</script>',
        '<script>{"candidates":[{"height":720,"url":"%s"}]}</script>',
        '<meta property="og:image" content="%s" />',
    ):
        assert threads.parse(html % url) is None


async def test_asking_afresh_skips_what_was_kept(monkeypatch) -> None:
    from app import resolvers

    asked = []

    def read_page(url: str) -> DirectResult:
        asked.append(url)
        return DirectResult(title=f"read {len(asked)}", thumbnail=None, media=[])

    monkeypatch.setattr(resolvers, "_resolve_sync", read_page)
    url = "https://www.threads.net/@a/post/1"
    assert (await resolvers.resolve(url)).title == "read 1"
    assert (await resolvers.resolve(url)).title == "read 1"
    assert (await resolvers.resolve(url, use_cache=False)).title == "read 2"
    assert (await resolvers.resolve(url)).title == "read 2"
