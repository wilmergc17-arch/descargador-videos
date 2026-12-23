"""Conexión con Claude: servidor MCP (por stdio) para que la app de escritorio de Claude use "Descargar Video".

Claude puede buscar canciones o videos en YouTube, descargarlos en MP3 o video, leer un Excel de la PC
y bajar listas completas. Se instala en Claude desde el botón "Conectar con Claude" del programa
(escribe la configuración de Claude Desktop) y se ejecuta como DescargarVideo-Claude.exe.

Protocolo: JSON-RPC 2.0, un mensaje por línea en stdin/stdout. Solo stdout lleva protocolo;
todo lo demás va a stderr.
"""

from __future__ import annotations

import glob
import json
import os
import shutil
import sys
import threading
import time
import traceback
from pathlib import Path
from typing import Optional

import core
import musica

SERVER_NAME = "descargar-video"
SUPPORTED_VERSIONS = ["2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"]

INSTRUCTIONS = (
    "Herramientas del programa Descargar Video instalado en la PC del usuario (Windows). Sirve para buscar "
    "canciones o videos en YouTube y guardarlos en la carpeta Descargas\\Descargar Video, en MP3 (solo audio) "
    "o en video MP4. También descarga enlaces de TikTok, Instagram, Facebook, X, Ok.ru y muchas otras redes. "
    "Para varias canciones usa descargar_lista (trabaja en segundo plano) y luego estado_descargas. "
    "Si el usuario tiene un Excel en su PC, pide la ruta y usa leer_excel."
)

FORMATOS = {"mp3": "audio", "audio": "audio", "video": "compatible", "mp4": "compatible",
            "max": "max", "1080": "1080", "720": "720", "480": "480"}

TOOLS = [
    {
        "name": "buscar_en_youtube",
        "title": "Buscar en YouTube",
        "description": "Busca una canción o video en YouTube y devuelve los mejores resultados (título, canal, "
                       "duración y enlace). El primero es el que el programa elegiría (prefiere la versión original).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "consulta": {"type": "string", "description": "Qué buscar, por ejemplo 'Juan Gabriel - Querida'."},
                "cantidad": {"type": "integer", "minimum": 1, "maximum": 15, "default": 5},
            },
            "required": ["consulta"],
        },
        "annotations": {"readOnlyHint": True, "openWorldHint": True},
    },
    {
        "name": "descargar",
        "title": "Descargar una canción o video",
        "description": "Descarga un enlace (YouTube, TikTok, Instagram, Facebook, X, etc.) o, si se escribe el nombre "
                       "de una canción, la busca en YouTube y baja el mejor resultado. Se guarda en la PC del usuario.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "enlace_o_cancion": {"type": "string", "description": "Enlace del video o nombre de la canción."},
                "formato": {"type": "string", "enum": ["mp3", "video", "max", "1080", "720", "480"], "default": "mp3",
                            "description": "mp3 = solo audio; video = MP4 compatible; o una calidad máxima."},
                "carpeta": {"type": "string", "description": "Subcarpeta opcional dentro de Descargas\\Descargar Video."},
            },
            "required": ["enlace_o_cancion"],
        },
        "annotations": {"readOnlyHint": False, "destructiveHint": False, "openWorldHint": True},
    },
    {
        "name": "descargar_lista",
        "title": "Descargar una lista de canciones",
        "description": "Busca y descarga varias canciones (nombres o enlaces) en segundo plano. Responde de inmediato; "
                       "usa estado_descargas para ver el avance.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "canciones": {"type": "array", "items": {"type": "string"}, "minItems": 1,
                              "description": "Cada elemento: 'Artista - Canción' o un enlace."},
                "formato": {"type": "string", "enum": ["mp3", "video", "max", "1080", "720", "480"], "default": "mp3"},
                "carpeta": {"type": "string", "description": "Nombre de la subcarpeta, por ejemplo 'Fiesta'."},
            },
            "required": ["canciones"],
        },
        "annotations": {"readOnlyHint": False, "destructiveHint": False, "openWorldHint": True},
    },
    {
        "name": "leer_excel",
        "title": "Leer un Excel de canciones",
        "description": "Lee un archivo Excel (.xlsx), CSV o TXT de la PC del usuario y devuelve las canciones que "
                       "encontró (usa las columnas Canción/Título y Artista si existen). No descarga nada.",
        "inputSchema": {
            "type": "object",
            "properties": {"ruta": {"type": "string", "description": "Ruta completa, p. ej. C:\\Users\\...\\lista.xlsx"}},
            "required": ["ruta"],
        },
        "annotations": {"readOnlyHint": True},
    },
    {
        "name": "estado_descargas",
        "title": "Estado de las descargas",
        "description": "Muestra qué se está descargando, qué terminó (con el nombre del archivo) y qué falló.",
        "inputSchema": {"type": "object", "properties": {}},
        "annotations": {"readOnlyHint": True},
    },
    {
        "name": "abrir_carpeta",
        "title": "Abrir la carpeta de descargas",
        "description": "Abre en la PC del usuario la carpeta donde se guardan las descargas.",
        "inputSchema": {
            "type": "object",
            "properties": {"carpeta": {"type": "string", "description": "Subcarpeta opcional."}},
        },
        "annotations": {"readOnlyHint": True},
    },
]


def log(*a):
    print(*a, file=sys.stderr, flush=True)


# ---------------------------------------------------------------- cola de descargas

class Job:
    def __init__(self, text: str, quality: str, folder: Optional[str]):
        self.text = text
        self.quality = quality
        self.folder = folder
        self.status = "en cola"
        self.title = ""
        self.files: list[Path] = []
        self.error = ""
        self.done = threading.Event()
        self.created = time.time()

    def describe(self) -> dict:
        d = {"pedido": self.text, "estado": self.status}
        if self.title:
            d["video"] = self.title
        if self.files:
            d["archivos"] = [str(f) for f in self.files]
        if self.error:
            d["error"] = self.error
        return d


class Downloader:
    def __init__(self):
        self.jobs: list[Job] = []
        self.lock = threading.Lock()
        self.wake = threading.Condition(self.lock)
        threading.Thread(target=self._loop, daemon=True).start()
        threading.Thread(target=core.update_ytdlp, daemon=True).start()

    def add(self, text, quality, folder=None) -> Job:
        job = Job(text, quality, folder)
        with self.wake:
            self.jobs.append(job)
            self.wake.notify()
        return job

    def _next(self) -> Job:
        with self.wake:
            while True:
                job = next((j for j in self.jobs if j.status == "en cola"), None)
                if job:
                    job.status = "empezando"
                    return job
                self.wake.wait()

    def _loop(self):
        while True:
            job = self._next()
            try:
                self._run(job)
            except Exception as e:
                job.status = "falló"
                job.error = str(e).replace("\n", " ")[:400]
            finally:
                job.done.set()

    def _run(self, job: Job):
        url = core.extract_url(job.text)
        if not url:
            job.status = "buscando en YouTube"
            url, best = musica.search_to_url(job.text)
            job.title = f"{best['title']} · {best.get('channel', '')} ({musica.fmt_duration(best.get('duration'))})"
        dest = core.downloads_dir()
        if job.folder:
            dest = dest / core.safe_name(job.folder, "Lista")
            dest.mkdir(parents=True, exist_ok=True)

        def prog(text, pct):
            job.status = f"{text.lower()} {pct:.0f}%" if pct >= 0 else text.lower()

        job.files = core.download(url, job.quality, prog, threading.Event(),
                                  browser=core.load_config().get("navegador") or None, dest=dest)
        job.status = "terminado"

    def summary(self) -> dict:
        with self.lock:
            jobs = list(self.jobs)
        count = lambda s: sum(1 for j in jobs if j.status == s)
        return {
            "carpeta": str(core.downloads_dir()),
            "terminadas": count("terminado"),
            "fallidas": count("falló"),
            "pendientes": sum(1 for j in jobs if j.status not in ("terminado", "falló")),
            "descargas": [j.describe() for j in jobs[-60:]],
        }


_downloader: Optional[Downloader] = None


def downloader() -> Downloader:
    global _downloader
    if _downloader is None:
        _downloader = Downloader()
    return _downloader


def _quality(args) -> str:
    return FORMATOS.get(str(args.get("formato") or "mp3").lower(), "audio")


# ---------------------------------------------------------------- herramientas

def tool_buscar(args):
    q = str(args.get("consulta") or "").strip()
    if not q:
        raise ValueError("Falta 'consulta'.")
    n = max(1, min(int(args.get("cantidad") or 5), 15))
    cands = musica.youtube_search(q, max(n, 6))
    best = musica.pick_best(q, cands)
    if best:
        cands.remove(best)
        cands.insert(0, best)
    return [{"titulo": c["title"], "canal": c["channel"], "duracion": musica.fmt_duration(c.get("duration")),
             "enlace": c["url"]} for c in cands[:n]]


def tool_descargar(args):
    text = str(args.get("enlace_o_cancion") or "").strip()
    if not text:
        raise ValueError("Falta 'enlace_o_cancion'.")
    job = downloader().add(text, _quality(args), args.get("carpeta"))
    if job.done.wait(timeout=150):
        return job.describe()
    d = job.describe()
    d["nota"] = "Sigue descargando en segundo plano; consulta estado_descargas en un momento."
    return d


def tool_lista(args):
    songs = [str(s).strip() for s in args.get("canciones") or [] if str(s).strip()]
    if not songs:
        raise ValueError("La lista está vacía.")
    folder = args.get("carpeta") or ("Lista " + time.strftime("%Y-%m-%d"))
    q = _quality(args)
    for s in songs:
        downloader().add(s, q, folder)
    return {"agregadas": len(songs), "formato": "MP3" if q == "audio" else "video",
            "carpeta": str(core.downloads_dir() / core.safe_name(folder, "Lista")),
            "nota": "Se descargan una por una en segundo plano. Usa estado_descargas para ver el avance."}


def tool_leer_excel(args):
    path = Path(os.path.expandvars(os.path.expanduser(str(args.get("ruta") or "").strip().strip('"'))))
    if not path.exists():
        raise ValueError(f"No existe el archivo: {path}")
    items = musica.read_file(path)
    return {"archivo": str(path), "canciones": [it.url or it.query for it in items], "total": len(items)}


def tool_estado(args):
    return downloader().summary()


def tool_abrir(args):
    d = core.downloads_dir()
    if args.get("carpeta"):
        d = d / core.safe_name(args["carpeta"], "Lista")
    core.open_path(d if d.exists() else core.downloads_dir())
    return {"abierta": str(d)}


HANDLERS = {
    "buscar_en_youtube": tool_buscar,
    "descargar": tool_descargar,
    "descargar_lista": tool_lista,
    "leer_excel": tool_leer_excel,
    "estado_descargas": tool_estado,
    "abrir_carpeta": tool_abrir,
}


# ---------------------------------------------------------------- JSON-RPC

def _version() -> str:
    v = "dev"
    try:
        from version import VERSION as v  # generado al compilar
    except Exception:
        pass
    return v


def handle(msg: dict) -> Optional[dict]:
    """Responde un mensaje. Devuelve None para notificaciones."""
    method = msg.get("method")
    mid = msg.get("id")
    params = msg.get("params") or {}
    if mid is None:  # notificación (initialized, cancelled...)
        return None

    def ok(result):
        return {"jsonrpc": "2.0", "id": mid, "result": result}

    def err(code, message):
        return {"jsonrpc": "2.0", "id": mid, "error": {"code": code, "message": message}}

    if method == "initialize":
        asked = params.get("protocolVersion")
        return ok({
            "protocolVersion": asked if asked in SUPPORTED_VERSIONS else SUPPORTED_VERSIONS[0],
            "capabilities": {"tools": {"listChanged": False}},
            "serverInfo": {"name": SERVER_NAME, "title": "Descargar Video", "version": _version()},
            "instructions": INSTRUCTIONS,
        })
    if method == "ping":
        return ok({})
    if method == "tools/list":
        return ok({"tools": TOOLS})
    if method == "tools/call":
        name = params.get("name")
        fn = HANDLERS.get(name)
        if not fn:
            return err(-32602, f"Herramienta desconocida: {name}")
        try:
            data = fn(params.get("arguments") or {})
            text = json.dumps(data, ensure_ascii=False, indent=1)
            return ok({"content": [{"type": "text", "text": text}], "isError": False})
        except Exception as e:
            log(traceback.format_exc())
            msg_ = core.friendly_error(str(e)) if not isinstance(e, ValueError) else str(e)
            return ok({"content": [{"type": "text", "text": msg_}], "isError": True})
    if method in ("resources/list", "prompts/list"):
        return ok({method.split("/")[0]: []})
    return err(-32601, f"Método no soportado: {method}")


def serve(stdin=None, stdout=None):
    real = stdout is None
    stdin = stdin or sys.stdin
    out = stdout or sys.stdout
    if real:
        sys.stdout = sys.stderr  # nada que no sea protocolo puede salir por stdout
    wlock = threading.Lock()

    def send(resp):
        if resp is None:
            return
        line = json.dumps(resp, ensure_ascii=False)
        with wlock:
            out.write(line + "\n")
            out.flush()

    def work(msg):
        try:
            send(handle(msg))
        except Exception as e:
            log(traceback.format_exc())
            if msg.get("id") is not None:
                send({"jsonrpc": "2.0", "id": msg["id"], "error": {"code": -32603, "message": str(e)}})

    for line in stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except ValueError:
            send({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "JSON inválido"}})
            continue
        for m in (msg if isinstance(msg, list) else [msg]):
            if not isinstance(m, dict):
                continue
            # Las descargas pueden tardar: cada pedido en su propio hilo para no bloquear los demás.
            if m.get("method") == "tools/call":
                threading.Thread(target=work, args=(m,), daemon=True).start()
            else:
                work(m)


# ---------------------------------------------------------------- instalar en Claude Desktop

def server_exe() -> Path:
    return core.app_dir() / ("DescargarVideo-Claude.exe" if core.IS_WINDOWS else "DescargarVideo-Claude")


def claude_config_paths() -> list[Path]:
    """Dónde lee Claude Desktop su configuración. El instalador nuevo (MSIX) usa una carpeta virtual en Packages."""
    paths = []
    appdata = os.environ.get("APPDATA")
    local = os.environ.get("LOCALAPPDATA")
    if local:
        for pkg in sorted(glob.glob(os.path.join(local, "Packages", "Claude_*"))):
            paths.append(Path(pkg) / "LocalCache" / "Roaming" / "Claude" / "claude_desktop_config.json")
    if appdata:
        paths.append(Path(appdata) / "Claude" / "claude_desktop_config.json")
    if not core.IS_WINDOWS:
        paths.append(Path.home() / ".config" / "Claude" / "claude_desktop_config.json")
    return paths


def install_in_claude(exe: Optional[Path] = None, paths: Optional[list[Path]] = None) -> list[Path]:
    """Agrega (o actualiza) "descargar-video" en mcpServers de cada configuración de Claude Desktop."""
    exe = Path(exe or server_exe())
    paths = paths if paths is not None else claude_config_paths()
    targets = [p for p in paths if p.parent.exists()] or paths[-1:]
    written = []
    for p in targets:
        p.parent.mkdir(parents=True, exist_ok=True)
        cfg = {}
        if p.exists() and p.read_text("utf-8-sig").strip():
            try:
                cfg = json.loads(p.read_text("utf-8-sig"))
            except ValueError as e:
                raise IOError(f"La configuración de Claude tiene un error y no la toqué: {p}\n{e}")
            shutil.copy2(p, p.with_suffix(".json.bak"))
        servers = cfg.setdefault("mcpServers", {})
        servers[SERVER_NAME] = {"command": str(exe), "args": []}
        p.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), "utf-8")
        written.append(p)
    return written


def self_test() -> int:
    """Prueba rápida al compilar: responde initialize y tools/list."""
    import io
    reqs = [
        {"jsonrpc": "2.0", "id": 1, "method": "initialize",
         "params": {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}}},
        {"jsonrpc": "2.0", "method": "notifications/initialized"},
        {"jsonrpc": "2.0", "id": 2, "method": "tools/list"},
    ]
    out = io.StringIO()
    serve(io.StringIO("\n".join(json.dumps(r) for r in reqs) + "\n"), out)
    res = [json.loads(l) for l in out.getvalue().splitlines()]
    ok = (len(res) == 2 and res[0]["result"]["protocolVersion"] == "2025-06-18"
          and len(res[1]["result"]["tools"]) == len(TOOLS))
    log("MCP OK" if ok else f"MCP FALLA: {res}")
    return 0 if ok else 1


def main():
    for name in ("stdin", "stdout", "stderr"):  # Claude manda UTF-8; en Windows el valor por defecto es cp1252
        try:
            getattr(sys, name).reconfigure(encoding="utf-8", errors="replace", newline="\n" if name != "stdin" else None)
        except Exception:
            pass
    if "--selftest" in sys.argv:
        sys.exit(self_test())
    if "--instalar" in sys.argv:
        for p in install_in_claude():
            log(f"Configurado: {p}")
        return
    serve()


if __name__ == "__main__":
    main()
