"""Tests for Kotlin->Python metadata payload handling and YouTube yt-dlp opts."""

import sys
from unittest.mock import patch

import ghostify_dl


class _FakeJavaEntry:
    def __init__(self, key, value):
        self._key = key
        self._value = value

    def getKey(self):
        return self._key

    def getValue(self):
        return self._value


class _FakeJavaIterator:
    def __init__(self, entries):
        self._entries = entries
        self._index = 0

    def hasNext(self):
        return self._index < len(self._entries)

    def next(self):
        entry = self._entries[self._index]
        self._index += 1
        return entry


class _FakeJavaEntrySet:
    def __init__(self, entries):
        self._entries = entries

    def iterator(self):
        return _FakeJavaIterator(self._entries)


class _FakeJavaMap:
    """Mimics Chaquopy's Java Map proxy (entrySet/iterator, not a Python dict)."""

    def __init__(self, entries):
        self._entries = [_FakeJavaEntry(k, v) for k, v in entries.items()]

    def entrySet(self):
        return _FakeJavaEntrySet(self._entries)


class _FakeJavaList:
    """Mimics Chaquopy's Java List proxy (toArray only, not a Python list)."""

    def __init__(self, values):
        self._values = list(values)

    def toArray(self):
        return tuple(self._values)


class TestBuildSongFromMeta:
    def test_plain_python_dict(self):
        meta = {
            "name": "Test Song",
            "artists": ["Artist A", "Artist B"],
            "album": "Album",
            "duration_sec": 123.4,
            "image_url": "https://example.com/cover.jpg",
        }
        song = ghostify_dl._build_song_from_meta(
            meta, "https://www.youtube.com/watch?v=abc123"
        )
        assert song is not None
        assert song.name == "Test Song"
        assert song.artists == ["Artist A", "Artist B"]
        assert song.album_name == "Album"
        assert song.duration == 123
        assert song.cover_url == "https://example.com/cover.jpg"
        assert song.url == "https://www.youtube.com/watch?v=abc123"

    def test_chaquopy_java_map_and_list_proxies(self):
        meta = _FakeJavaMap(
            {
                "name": "YouTube Track",
                "artists": _FakeJavaList(["TheFatRat"]),
                "album": "",
                "duration_sec": 158.0,
                "image_url": None,
            }
        )
        url = "https://www.youtube.com/watch?v=RZAq-_gz_W8"
        song = ghostify_dl._build_song_from_meta(meta, url)
        assert song is not None
        assert song.name == "YouTube Track"
        assert song.artists == ["TheFatRat"]
        assert song.album_name == ""
        assert song.duration == 158
        assert song.cover_url is None
        assert song.url == url

    def test_none_or_invalid_meta_returns_none(self):
        assert ghostify_dl._build_song_from_meta(None, "https://example.com") is None
        assert ghostify_dl._build_song_from_meta({}, "https://example.com") is None
        assert (
            ghostify_dl._build_song_from_meta(
                {"name": "No Artists", "artists": []}, "https://example.com"
            )
            is None
        )


class TestJsRuntimeConfiguration:
    def teardown_method(self):
        ghostify_dl.configure_js_runtime(None)

    def test_configure_js_runtime_accepts_executable(self):
        result = ghostify_dl.configure_js_runtime(sys.executable)
        assert result["configured"] is True
        assert ghostify_dl._js_runtime_ytdlp_options() == {
            "js_runtimes": {"quickjs": {"path": sys.executable}}
        }

    def test_ytdlp_args_get_js_runtime_flag(self):
        ghostify_dl.configure_js_runtime(sys.executable)
        args = ghostify_dl._js_runtime_ytdlp_args("--format bestaudio/best")
        assert args.startswith("--format bestaudio/best")
        assert f"--js-runtimes quickjs:{sys.executable}" in args
        # Idempotent: an explicit flag is never duplicated.
        assert ghostify_dl._js_runtime_ytdlp_args(args) == args

    def test_missing_runtime_is_ignored(self):
        result = ghostify_dl.configure_js_runtime("/definitely/not/a/qjs")
        assert result["configured"] is False
        assert ghostify_dl._js_runtime_ytdlp_options() == {}
        assert (
            ghostify_dl._js_runtime_ytdlp_args("--format bestaudio/best")
            == "--format bestaudio/best"
        )


class TestYoutubeExtractorOptions:
    def test_fetch_youtube_does_not_pin_player_client(self):
        captured = {}

        class _FakeYoutubeDL:
            def __init__(self, opts):
                captured.update(opts)

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def extract_info(self, url, download=False):
                return {
                    "title": "Playlist",
                    "uploader": "Owner",
                    "entries": [
                        {
                            "id": "abc123",
                            "title": "Track",
                            "uploader": "Artist",
                            "duration": 10,
                        }
                    ],
                }

        with patch("yt_dlp.YoutubeDL", _FakeYoutubeDL):
            result = ghostify_dl._fetch_youtube_impl(
                "https://www.youtube.com/playlist?list=PLtest"
            )

        assert "extractor_args" not in captured
        assert result["tracks"][0]["spotify_id"] == "abc123"

    def test_fetch_youtube_skips_unavailable_placeholders(self):
        class _FakeYoutubeDL:
            def __init__(self, opts):
                pass

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def extract_info(self, url, download=False):
                return {
                    "title": "Playlist",
                    "uploader": "Owner",
                    "entries": [
                        {
                            "id": "good",
                            "title": "Available Track",
                            "uploader": "Artist",
                            "duration": 180,
                        },
                        {"id": "missing", "title": None, "uploader": None, "duration": 0},
                        {
                            "id": "deleted",
                            "title": "[Deleted video]",
                            "uploader": None,
                            "duration": None,
                        },
                        {
                            "id": "private",
                            "title": "Private video",
                            "uploader": "Unknown Artist",
                            "duration": 0,
                        },
                    ],
                }

        with patch("yt_dlp.YoutubeDL", _FakeYoutubeDL):
            result = ghostify_dl._fetch_youtube_impl(
                "https://www.youtube.com/playlist?list=PLtest"
            )

        assert [t["spotify_id"] for t in result["tracks"]] == ["good"]
        assert result["track_count"] == 1

    def test_fetch_youtube_passes_configured_js_runtime(self):
        captured = {}

        class _FakeYoutubeDL:
            def __init__(self, opts):
                captured.update(opts)

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def extract_info(self, url, download=False):
                return {
                    "title": "Playlist",
                    "uploader": "Owner",
                    "entries": [{"id": "abc123", "title": "Track"}],
                }

        try:
            ghostify_dl.configure_js_runtime(sys.executable)
            with patch("yt_dlp.YoutubeDL", _FakeYoutubeDL):
                ghostify_dl._fetch_youtube_impl(
                    "https://www.youtube.com/playlist?list=PLtest"
                )
        finally:
            ghostify_dl.configure_js_runtime(None)

        assert captured["js_runtimes"] == {
            "quickjs": {"path": sys.executable}
        }
