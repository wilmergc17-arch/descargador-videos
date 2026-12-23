"""Pruebas sin internet: lectura de Excel, elección del mejor video y conexión con Claude (MCP)."""

import io
import json
import threading
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import mock

import claude_mcp
import core
import musica


class ReadList(unittest.TestCase):
    def test_header_columns(self):
        rows = [["#", "Canción", "Artista", "Notas"],
                [1, "Querida", "Juan Gabriel", "boda"],
                [2, "Despacito", "Luis Fonsi", None],
                [None, None, None, None]]
        items = musica.items_from_rows(rows)
        self.assertEqual([i.query for i in items], ["Juan Gabriel - Querida", "Luis Fonsi - Despacito"])

    def test_no_header_skips_numbers_and_dupes(self):
        rows = [["1", "Querida - Juan Gabriel"], ["2.", "Despacito", "Luis Fonsi"], ["3", "querida - juan gabriel"]]
        items = musica.items_from_rows(rows)
        self.assertEqual([i.query for i in items], ["Querida - Juan Gabriel", "Despacito - Luis Fonsi"])

    def test_links_are_used_directly(self):
        items = musica.items_from_rows([["Título", "Enlace"], ["Mi video", "https://youtu.be/abc123"]])
        self.assertEqual(items[0].url, "https://youtu.be/abc123")
        self.assertEqual(items[0].status, "Enlace directo")

    def test_text_and_tabs(self):
        items = musica.items_from_text("Querida\tJuan Gabriel\n\nLa Bamba\n")
        self.assertEqual([i.query for i in items], ["Querida - Juan Gabriel", "La Bamba"])

    def test_xlsx_and_results(self):
        import openpyxl
        with TemporaryDirectory() as d:
            p = Path(d) / "lista.xlsx"
            wb = openpyxl.Workbook()
            ws = wb.active
            ws.append(["Nombre de la canción", "Cantante"])
            ws.append(["Amor Eterno", "Rocío Dúrcal"])
            ws.append(["Bésame Mucho", "Luis Miguel"])
            wb.save(p)
            items = musica.read_file(p)
            self.assertEqual([i.query for i in items], ["Rocío Dúrcal - Amor Eterno", "Luis Miguel - Bésame Mucho"])
            items[0].title, items[0].url, items[0].duration = "Amor Eterno (Oficial)", "https://youtu.be/x", 330
            out = musica.save_results(items, Path(d) / "res.xlsx")
            ws2 = openpyxl.load_workbook(out).active
            self.assertEqual(ws2["B2"].value, "Amor Eterno (Oficial)")
            self.assertEqual(ws2["D2"].value, "5:30")

    def test_csv_semicolon(self):
        with TemporaryDirectory() as d:
            p = Path(d) / "l.csv"
            p.write_text("Canción;Artista\nCielito Lindo;Pedro Infante\n", "cp1252")
            self.assertEqual([i.query for i in musica.read_file(p)], ["Pedro Infante - Cielito Lindo"])

    def test_old_xls_message(self):
        with TemporaryDirectory() as d:
            p = Path(d) / "viejo.xls"
            p.write_bytes(b"x")
            with self.assertRaises(IOError) as cm:
                musica.read_file(p)
            self.assertIn(".xlsx", str(cm.exception))


class Pick(unittest.TestCase):
    CANDS = [
        {"title": "Querida - Karaoke", "channel": "Karaoke MX", "duration": 250, "url": "k"},
        {"title": "Juan Gabriel - Querida (En Vivo Bellas Artes)", "channel": "Juan Gabriel", "duration": 420, "url": "l"},
        {"title": "Querida", "channel": "Juan Gabriel - Topic", "duration": 290, "url": "t"},
        {"title": "Juan Gabriel mix 2 horas", "channel": "Mixes", "duration": 7200, "url": "m"},
    ]

    def test_prefers_original(self):
        self.assertEqual(musica.pick_best("Juan Gabriel - Querida", [dict(c) for c in self.CANDS])["url"], "t")

    def test_respects_live_if_asked(self):
        best = musica.pick_best("Juan Gabriel Querida en vivo Bellas Artes", [dict(c) for c in self.CANDS])
        self.assertEqual(best["url"], "l")

    def test_search_parses_ytdlp(self):
        out = json.dumps({"entries": [
            {"id": "aaa", "ie_key": "Youtube", "title": "Despacito", "channel": "Luis Fonsi", "duration": 282.0},
            {"id": "pl", "ie_key": "YoutubeTab", "title": "Una lista"}]})
        fake = mock.Mock(returncode=0, stdout=out, stderr="")
        with mock.patch.object(core, "_run", return_value=fake) as run:
            res = musica.youtube_search("despacito", 3)
        self.assertIn("ytsearch3:despacito", run.call_args[0][0])
        self.assertEqual(res, [{"id": "aaa", "url": "https://www.youtube.com/watch?v=aaa", "title": "Despacito",
                                "channel": "Luis Fonsi", "duration": 282.0}])


class Mcp(unittest.TestCase):
    def rpc(self, method, params=None, mid=1):
        return claude_mcp.handle({"jsonrpc": "2.0", "id": mid, "method": method, "params": params or {}})

    def test_handshake_and_tools(self):
        r = self.rpc("initialize", {"protocolVersion": "2025-11-25", "capabilities": {}})["result"]
        self.assertEqual(r["protocolVersion"], "2025-11-25")
        self.assertIn("tools", r["capabilities"])
        r = self.rpc("initialize", {"protocolVersion": "2099-01-01"})["result"]
        self.assertIn(r["protocolVersion"], claude_mcp.SUPPORTED_VERSIONS)
        names = [t["name"] for t in self.rpc("tools/list")["result"]["tools"]]
        self.assertEqual(names, list(claude_mcp.HANDLERS))
        self.assertIsNone(claude_mcp.handle({"jsonrpc": "2.0", "method": "notifications/initialized"}))
        self.assertEqual(self.rpc("server/discover")["error"]["code"], -32601)

    def test_selftest(self):
        self.assertEqual(claude_mcp.self_test(), 0)

    def test_buscar_tool(self):
        cands = [dict(c) for c in Pick.CANDS]
        with mock.patch.object(musica, "youtube_search", return_value=cands):
            r = self.rpc("tools/call", {"name": "buscar_en_youtube",
                                        "arguments": {"consulta": "Juan Gabriel - Querida", "cantidad": 2}})["result"]
        data = json.loads(r["content"][0]["text"])
        self.assertFalse(r["isError"])
        self.assertEqual(data[0]["enlace"], "t")
        self.assertEqual(len(data), 2)

    def test_descargar_by_name(self):
        with TemporaryDirectory() as d, \
                mock.patch.object(core, "downloads_dir", return_value=Path(d)), \
                mock.patch.object(musica, "youtube_search", return_value=[dict(c) for c in Pick.CANDS]), \
                mock.patch.object(core, "update_ytdlp", return_value=""), \
                mock.patch.object(core, "download", return_value=[Path(d) / "Querida.mp3"]) as dl:
            claude_mcp._downloader = None
            r = self.rpc("tools/call", {"name": "descargar",
                                        "arguments": {"enlace_o_cancion": "Juan Gabriel - Querida", "formato": "mp3"}})
            data = json.loads(r["result"]["content"][0]["text"])
            self.assertEqual(data["estado"], "terminado")
            self.assertEqual(dl.call_args[0][0], "t")
            self.assertEqual(dl.call_args[0][1], "audio")
            r = self.rpc("tools/call", {"name": "estado_descargas", "arguments": {}})
            self.assertEqual(json.loads(r["result"]["content"][0]["text"])["terminadas"], 1)
        claude_mcp._downloader = None

    def test_errors_are_tool_errors(self):
        r = self.rpc("tools/call", {"name": "leer_excel", "arguments": {"ruta": "C:/no/existe.xlsx"}})["result"]
        self.assertTrue(r["isError"])
        self.assertIn("No existe", r["content"][0]["text"])

    def test_install_keeps_other_servers(self):
        with TemporaryDirectory() as d:
            msix = Path(d) / "Packages" / "Claude_x" / "LocalCache" / "Roaming" / "Claude" / "claude_desktop_config.json"
            msix.parent.mkdir(parents=True)
            msix.write_text(json.dumps({"mcpServers": {"otro": {"command": "x"}}, "theme": "dark"}), "utf-8")
            roaming = Path(d) / "Roaming" / "Claude" / "claude_desktop_config.json"  # carpeta no existe
            written = claude_mcp.install_in_claude(Path("C:/App/DescargarVideo-Claude.exe"), [msix, roaming])
            self.assertEqual(written, [msix])
            cfg = json.loads(msix.read_text("utf-8"))
            self.assertEqual(set(cfg["mcpServers"]), {"otro", "descargar-video"})
            self.assertEqual(cfg["theme"], "dark")
            self.assertTrue(msix.with_suffix(".json.bak").exists())
            # Si Claude todavía no creó ninguna carpeta, se usa la última (la de siempre).
            written = claude_mcp.install_in_claude(Path("C:/A.exe"), [Path(d) / "no" / "a.json", roaming])
            self.assertEqual(written, [roaming])

    def test_serve_runs_calls_in_threads(self):
        started = threading.Event()

        def slow(args):
            started.set()
            return {"ok": True}

        reqs = [{"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {"name": "x", "arguments": {}}},
                {"jsonrpc": "2.0", "id": 8, "method": "ping"}]
        out = io.StringIO()
        with mock.patch.dict(claude_mcp.HANDLERS, {"x": slow}):
            claude_mcp.serve(io.StringIO("\n".join(json.dumps(r) for r in reqs) + "\n"), out)
            started.wait(5)
            for _ in range(50):
                if len(out.getvalue().splitlines()) == 2:
                    break
                threading.Event().wait(0.05)
        ids = sorted(json.loads(l)["id"] for l in out.getvalue().splitlines())
        self.assertEqual(ids, [7, 8])


class Fixes(unittest.TestCase):
    def test_busqueda_header_and_quotes(self):
        items = musica.items_from_rows([["Búsqueda"], ['""Earth - "Let\'s Groove'], ['""Evelyn """"Champagne"""" King"" - "Love Come Down']])
        self.assertEqual([i.query for i in items], ["Earth - Let's Groove", "Evelyn Champagne King - Love Come Down"])

    def test_soundcloud_pick(self):
        c = [{"url": "a", "title": "I Ran (preview)", "channel": "A Flock Of Seagulls", "duration": 30},
             {"url": "b", "title": "I Ran (So Far Away)", "channel": "A Flock Of Seagulls", "duration": 236},
             {"url": "c", "title": "I Ran extended mix", "channel": "dj", "duration": 600},
             {"url": "d", "title": "Otra cosa", "channel": "x", "duration": 230}]
        self.assertEqual(musica.soundcloud_pick("A Flock of Seagulls - I Ran", c, 238)["url"], "b")
        self.assertIsNone(musica.soundcloud_pick("A Flock of Seagulls - I Ran", c[:1] + c[3:], 238))


if __name__ == "__main__":
    unittest.main()
