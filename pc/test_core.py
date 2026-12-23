"""Pruebas sin internet de la lógica de enlaces y del orden de métodos."""

import json
import threading
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import mock

import core


class Links(unittest.TestCase):
    def test_extract(self):
        self.assertEqual(core.extract_url("Mira este video https://vt.tiktok.com/ZSabc/ ."),
                         "https://vt.tiktok.com/ZSabc/")
        self.assertIsNone(core.extract_url("sin enlace"))

    def test_social(self):
        self.assertTrue(core.is_social_link("https://www.tt.site/t/ZT123/"))
        self.assertTrue(core.is_social_link("https://youtu.be/abc"))
        self.assertTrue(core.is_social_link("https://m.facebook.com/watch?v=1"))
        self.assertFalse(core.is_social_link("https://google.com/search?q=x"))
        self.assertFalse(core.is_social_link("notatiktok.com"))

    def test_normalize_tiktok(self):
        self.assertEqual(core.normalize("https://m.tiktok.com/v/7300000000000000000.html?x=1"),
                         "https://www.tiktok.com/@i/video/7300000000000000000")
        self.assertEqual(core.normalize("https://www.tiktok.com/@ana/photo/7300000000000000001?lang=es"),
                         "https://www.tiktok.com/@ana/photo/7300000000000000001")

    def test_needs_resolving(self):
        self.assertTrue(core._needs_resolving("https://www.tt.site/t/ZT123/"))
        self.assertTrue(core._needs_resolving("https://www.tiktok.com/t/ZT123/"))
        self.assertFalse(core._needs_resolving("https://www.tiktok.com/@a/video/7300000000000000000"))
        self.assertFalse(core._needs_resolving("https://www.youtube.com/watch?v=x"))

    def test_app_link(self):
        self.assertEqual(core.app_link_to_web("snssdk1233://aweme/detail/7300000000000000000?x"),
                         "https://www.tiktok.com/@i/video/7300000000000000000")

    def test_x_okru(self):
        self.assertTrue(core.is_x("https://x.com/user/status/123456"))
        self.assertFalse(core.is_x("https://x.com/user"))
        self.assertTrue(core.is_okru("https://ok.ru/video/123456"))
        self.assertTrue(core.is_okru("https://m.ok.ru/video/123456"))
        self.assertFalse(core.is_okru("https://ok.ru/group/1"))

    def test_tiktok_id_from_error(self):
        self.assertEqual(core.tiktok_from_ytdlp_error("ERROR: [TikTok] 7300000000000000000: login"),
                         "https://www.tiktok.com/@i/video/7300000000000000000")

    def test_cobalt_parse(self):
        text = json.dumps([
            {"api": "a.example", "online": {"api": True}, "score": 50},
            {"api": "b.example", "online": {"api": True}, "score": 90},
            {"api": "c.example", "online": {"api": False}, "score": 99},
            {"api": "d.example", "online": True, "turnstile": True, "score": 99},
        ])
        self.assertEqual(core._cobalt_parse(text), ["https://b.example/", "https://a.example/"])

    def test_quality_args(self):
        self.assertIn("-x", core._quality_args("audio"))
        self.assertIn("res:720,vcodec:h264,acodec:m4a", core._quality_args("720"))


class Order(unittest.TestCase):
    """yt-dlp falla -> se usa el respaldo; TikTok usa primero su API."""

    def setUp(self):
        core._dead_until.clear()

    def run_download(self, url, fake):
        with TemporaryDirectory() as d, mock.patch.object(core, "resolve", lambda u: u), \
                mock.patch.object(core, "data_dir", lambda: Path(d)), \
                mock.patch.object(core, "ytdlp_version", lambda: "test"):
            calls = []
            patches = [mock.patch.object(core, n, (lambda _n, _fn: (lambda *a, **k: (calls.append(_n), _fn(*a, **k))[1]))(n, f))
                       for n, f in fake.items()]
            for p in patches:
                p.start()
            try:
                files = core.download(url, "compatible", lambda t, p: None, threading.Event(), dest=Path(d))
                return calls, [f.name for f in files]
            finally:
                for p in patches:
                    p.stop()

    @staticmethod
    def writes(name):
        def f(*a, **k):
            out = next(x for x in a if isinstance(x, Path))
            (out / name).write_bytes(b"x" * 2000)
        return f

    @staticmethod
    def fails(*a, **k):
        raise IOError("falló")

    def test_tiktok_first(self):
        calls, files = self.run_download("https://www.tiktok.com/@a/video/7300000000000000000",
                                         {"tiktok_download": self.writes("t.mp4"), "run_ytdlp": self.fails})
        self.assertEqual(calls, ["tiktok_download"])
        self.assertEqual(files, ["t.mp4"])

    def test_fallback_to_cobalt(self):
        calls, files = self.run_download("https://www.instagram.com/reel/abc/",
                                         {"run_ytdlp": self.fails, "cobalt_download": self.writes("c.mp4")})
        self.assertEqual(calls, ["run_ytdlp", "cobalt_download"])
        self.assertEqual(files, ["c.mp4"])

    def test_all_fail(self):
        with self.assertRaises(IOError):
            self.run_download("https://www.instagram.com/reel/abc/",
                              {"run_ytdlp": self.fails, "cobalt_download": self.fails})

    def yt_run(self, ytdlp, browser=None, piped=None, invidious=None, url="https://www.youtube.com/watch?v=abcdefghijk"):
        seen = []

        def wrap(url, quality, out, *a, browser=None, extra=None, **k):
            seen.append(browser or ("alt" if extra else "normal"))
            return ytdlp(out, browser, extra)

        fake = {"run_ytdlp": wrap, "cobalt_download": lambda *a, **k: (seen.append("cobalt"), self.fails())}
        fake["piped_download"] = piped or (lambda *a, **k: (seen.append("piped"), self.fails()))
        fake["invidious_download"] = invidious or (lambda *a, **k: (seen.append("invidious"), self.fails()))
        with mock.patch.object(core, "piped_instances", lambda: ["https://p.example"]), \
                mock.patch.object(core, "invidious_instances", lambda: ["https://i.example"]):
            calls, files = self.run_download_b(url, fake, browser)
        return seen, files

    def run_download_b(self, url, fake, browser):
        orig = core.download
        with mock.patch.object(core, "download", lambda *a, **k: orig(*a, browser=browser, **k)):
            return self.run_download(url, fake)

    BOT = "ERROR: [youtube] abc: Sign in to confirm you're not a bot"

    def test_youtube_order_auto(self):
        def ytdlp(out, browser, extra):
            if browser == "edge":
                (out / "s.mp3").write_bytes(b"x" * 2000)
                return
            raise core.YtDlpError(self.BOT)

        seen, files = self.yt_run(ytdlp)
        self.assertEqual(seen, ["normal", "alt", "piped", "invidious", "cobalt", "firefox", "edge"])
        self.assertEqual(files, ["s.mp3"])

    def test_dead_pages_are_skipped_for_next_song(self):
        def ytdlp(out, browser, extra):
            raise core.YtDlpError(self.BOT)

        with self.assertRaises(IOError):
            self.yt_run(ytdlp)
        self.assertEqual(set(core._dead_until), {"Piped", "Invidious", "cobalt"})

    def test_alternative_page_saves_the_day(self):
        def piped(*a, **k):
            out = next(x for x in a if isinstance(x, Path))
            (out / "p.m4a").write_bytes(b"x" * 2000)

        seen, files = self.yt_run(lambda o, b, e: (_ for _ in ()).throw(core.YtDlpError(self.BOT)), piped=piped)
        self.assertEqual(seen, ["normal", "alt"])
        self.assertEqual(files, ["p.m4a"])

    def test_fixed_browser_order(self):
        def ok_at_cobalt(*a, **k):
            out = next(x for x in a if isinstance(x, Path))
            (out / "c.mp4").write_bytes(b"x" * 2000)

        seen = []

        def wrap(url, quality, out, *a, browser=None, extra=None, **k):
            seen.append(browser or ("alt" if extra else "normal"))
            raise core.YtDlpError(self.BOT)

        with mock.patch.object(core, "piped_instances", lambda: []), \
                mock.patch.object(core, "invidious_instances", lambda: []):
            self.run_download_b("https://youtu.be/abcdefghijk",
                                {"run_ytdlp": wrap, "cobalt_download": ok_at_cobalt}, "chrome")
        self.assertEqual(seen, ["normal", "chrome", "alt"])

    def test_no_browser_tries_without_bot_block(self):
        def ytdlp(out, browser, extra):
            raise core.YtDlpError("ERROR: Video unavailable")

        with self.assertRaises(IOError):
            self.yt_run(ytdlp)

    def test_ninguno(self):
        seen = []

        def wrap(url, quality, out, *a, browser=None, extra=None, **k):
            seen.append(browser or ("alt" if extra else "normal"))
            raise core.YtDlpError(self.BOT)

        with mock.patch.object(core, "piped_instances", lambda: []), \
                mock.patch.object(core, "invidious_instances", lambda: []), self.assertRaises(IOError):
            self.run_download_b("https://youtu.be/abcdefghijk",
                                {"run_ytdlp": wrap, "cobalt_download": self.fails}, "ninguno")
        self.assertEqual(seen, ["normal", "alt"])

    def test_youtube_id(self):
        for u in ("https://www.youtube.com/watch?v=abcdefghijk&t=1", "https://youtu.be/abcdefghijk",
                  "https://youtube.com/shorts/abcdefghijk", "https://music.youtube.com/watch?v=abcdefghijk"):
            self.assertEqual(core.youtube_id(u), "abcdefghijk")
        self.assertIsNone(core.youtube_id("https://vimeo.com/1"))

    def test_pick_streams(self):
        audios = [{"url": "a1", "ext": "webm", "bitrate": 160}, {"url": "a2", "ext": "m4a", "bitrate": 128}]
        prog = [{"url": "p360", "ext": "mp4", "height": 360}]
        vonly = [{"url": "v1080", "ext": "mp4", "height": 1080}, {"url": "v2160", "ext": "mp4", "height": 2160}]
        self.assertEqual(core._pick_streams("audio", audios, prog, vonly), ([("a2", "m4a")], False))
        with mock.patch.object(core, "ffmpeg_path", lambda: "ffmpeg"):
            self.assertEqual(core._pick_streams("compatible", audios, prog, vonly)[0][0], ("v1080", "mp4"))
            self.assertEqual(core._pick_streams("max", audios, prog, vonly)[0][0], ("v2160", "mp4"))
        with mock.patch.object(core, "ffmpeg_path", lambda: None):
            self.assertEqual(core._pick_streams("720", audios, prog, vonly), ([("p360", "mp4")], False))

    def test_bot_hint(self):
        self.assertIn("robot", core.friendly_error("ERROR: [youtube] x: Sign in to confirm you're not a bot"))


if __name__ == "__main__":
    unittest.main()
