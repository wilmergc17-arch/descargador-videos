"""Listas de canciones: leer un Excel (o CSV / texto), buscar cada canción en YouTube y elegir el mejor resultado."""

from __future__ import annotations

import csv
import io
import json
import re
import unicodedata
from dataclasses import dataclass, field
from pathlib import Path
from typing import List, Optional

import core

# ---------------------------------------------------------------- leer la lista

SONG_WORDS = ("cancion", "canciones", "tema", "temas", "titulo", "nombre", "song", "songs", "title", "track", "pista",
              "busqueda", "busquedas", "buscar", "consulta", "query", "search")
ARTIST_WORDS = ("artista", "artistas", "interprete", "cantante", "grupo", "banda", "autor", "artist", "band", "singer")
LINK_WORDS = ("enlace", "link", "url", "video", "youtube")


@dataclass
class Item:
    """Una fila de la lista: lo que se busca y lo que se encontró."""
    query: str
    url: Optional[str] = None          # enlace directo (si la fila ya traía uno) o el elegido en YouTube
    title: str = ""                    # título del video elegido
    channel: str = ""
    duration: Optional[float] = None
    candidates: List[dict] = field(default_factory=list)
    status: str = "Pendiente"
    file: Optional[Path] = None


def _plain(text: str) -> str:
    text = unicodedata.normalize("NFKD", str(text or "")).encode("ascii", "ignore").decode()
    return re.sub(r"[^a-z0-9]+", " ", text.lower()).strip()


def _cell(v) -> str:
    if v is None:
        return ""
    if isinstance(v, float) and v.is_integer():
        v = int(v)
    # Excel exportado desde otras apps deja comillas sobrantes (""Earth - "Let's Groove): no sirven para buscar.
    return re.sub(r"\s+", " ", str(v).replace('"', " ")).strip()


def _header_kind(cell: str) -> Optional[str]:
    words = set(_plain(cell).split())
    if words & set(LINK_WORDS) and not words & set(SONG_WORDS):
        return "link"
    if words & set(ARTIST_WORDS):
        return "artist"
    if words & set(SONG_WORDS):
        return "song"
    return None


def items_from_rows(rows: List[List]) -> List[Item]:
    """Convierte filas de una hoja en búsquedas.

    - Si hay encabezados (Canción / Título / Nombre, Artista / Cantante, Enlace) se usan esas columnas.
    - Si no, se unen las celdas de texto de cada fila (los números sueltos, como el puesto 1, 2, 3, se ignoran).
    - Si una celda trae un enlace, se descarga ese enlace directamente.
    """
    rows = [[_cell(c) for c in r] for r in rows]
    rows = [r for r in rows if any(r)]
    if not rows:
        return []
    cols = {}
    for i, c in enumerate(rows[0]):
        kind = _header_kind(c) if c and not core.extract_url(c) else None
        if kind and kind not in cols:
            cols[kind] = i
    has_header = "song" in cols or "artist" in cols
    body = rows[1:] if has_header else rows
    items: List[Item] = []
    seen = set()
    for r in body:
        link = next((core.extract_url(c) for c in r if core.extract_url(c)), None)
        if has_header:
            get = lambda k: r[cols[k]] if k in cols and cols[k] < len(r) else ""
            parts = [get("artist"), get("song")]
            query = " - ".join(p for p in parts if p)
        else:
            texts = [c for c in r if c and not core.extract_url(c) and not re.fullmatch(r"[\d.,#°º)\-\s]+", c)]
            query = " - ".join(texts[:3])
        query = query.strip(" -")
        if not query and not link:
            continue
        key = (link or _plain(query))
        if key in seen:
            continue
        seen.add(key)
        it = Item(query=query or link)
        if link:
            it.url = link
            it.title = query or link
            it.status = "Enlace directo"
        items.append(it)
    return items


def items_from_text(text: str) -> List[Item]:
    """Una canción por línea (lo que se pega a mano). Acepta columnas separadas por tabulador (copiado de Excel)."""
    rows = [line.split("\t") for line in text.splitlines()]
    return items_from_rows(rows)


def read_file(path: Path) -> List[Item]:
    path = Path(path)
    ext = path.suffix.lower()
    if ext in (".xlsx", ".xlsm", ".xltx", ".xltm"):
        try:
            import openpyxl
        except ImportError as e:  # pragma: no cover - siempre va incluido en el programa
            raise IOError("Falta el lector de Excel (openpyxl).") from e
        wb = openpyxl.load_workbook(path, read_only=True, data_only=True)
        try:
            items: List[Item] = []
            for ws in wb.worksheets:
                items += items_from_rows([list(r) for r in ws.iter_rows(values_only=True)])
                if items:  # normalmente la lista está en la primera hoja con datos
                    break
            return items
        finally:
            wb.close()
    if ext == ".xls":
        raise IOError("Ese Excel es del formato antiguo (.xls). Ábrelo en Excel y usa "
                      "\"Guardar como\" → \"Libro de Excel (.xlsx)\", o guárdalo como CSV.")
    raw = path.read_bytes()
    for enc in ("utf-8-sig", "cp1252", "latin-1"):
        try:
            text = raw.decode(enc)
            break
        except UnicodeDecodeError:
            continue
    if ext in (".csv", ".tsv"):
        sample = text[:4096]
        try:
            dialect = csv.Sniffer().sniff(sample, delimiters=",;\t|")
        except csv.Error:
            dialect = csv.excel
        delim = ";" if dialect is csv.excel and ";" in sample and "," not in sample else None
        reader = csv.reader(io.StringIO(text), dialect, **({"delimiter": delim} if delim else {}))
        return items_from_rows(list(reader))
    return items_from_text(text)


def save_results(items: List[Item], path: Path) -> Path:
    """Guarda la lista con lo encontrado (para revisar o volver a usar)."""
    import openpyxl
    from openpyxl.styles import Font

    wb = openpyxl.Workbook()
    ws = wb.active
    ws.title = "Canciones"
    ws.append(["Búsqueda", "Encontrado en YouTube", "Canal", "Duración", "Enlace", "Estado", "Archivo"])
    for c in ws[1]:
        c.font = Font(bold=True)
    for it in items:
        ws.append([it.query, it.title, it.channel, fmt_duration(it.duration), it.url or "", it.status,
                   it.file.name if it.file else ""])
    for col, width in zip("ABCDEFG", (40, 50, 25, 10, 45, 18, 45)):
        ws.column_dimensions[col].width = width
    wb.save(path)
    return Path(path)


# ---------------------------------------------------------------- búsqueda en YouTube

BAD_WORDS = ("karaoke", "cover", "en vivo", "live", "remix", "sped up", "slowed", "reverb", "8d", "nightcore",
             "instrumental", "tutorial", "reaccion", "reaction", "letra", "lyrics", "lyric", "1 hour", "1 hora",
             "acustico", "acoustic", "mix", "bass boosted", "parodia", "como tocar")
GOOD_WORDS = ("official", "oficial", "audio", "video oficial", "official video", "official audio", "topic")


def score(query: str, c: dict) -> float:
    """Puntaje para preferir la versión original: título parecido, canal oficial, duración de canción normal."""
    q = _plain(query)
    title = _plain(c.get("title", ""))
    channel = _plain(c.get("channel") or c.get("uploader") or "")
    qwords = [w for w in q.split() if len(w) > 1]
    s = 0.0
    if qwords:
        hay = set(title.split()) | set(channel.split())
        s += 10 * sum(w in hay for w in qwords) / len(qwords)
    for w in BAD_WORDS:
        if f" {w} " in f" {title} " and f" {w} " not in f" {q} ":
            s -= 4
    for w in GOOD_WORDS:
        if f" {w} " in f" {title} " or f" {w} " in f" {channel} ":
            s += 1.5
    if channel.endswith(" topic") or channel.endswith("vevo"):
        s += 2
    d = c.get("duration")
    if d:
        if 90 <= d <= 600:
            s += 2
        elif d > 1200 or d < 45:
            s -= 5
    return s - 0.3 * c.get("_rank", 0)


def pick_best(query: str, candidates: List[dict]) -> Optional[dict]:
    if not candidates:
        return None
    for i, c in enumerate(candidates):
        c["_rank"] = i
    return max(candidates, key=lambda c: score(query, c))


def youtube_search(query: str, count: int = 5, cancel=None) -> List[dict]:
    """Busca en YouTube con yt-dlp (sin cuenta ni clave). Devuelve [{id, url, title, channel, duration}]."""
    cmd = core.ytdlp_cmd() + ["--flat-playlist", "--dump-single-json", "--no-warnings", "--encoding", "utf-8",
                              "--extractor-args", "youtube:lang=es"] + core.js_args() + [f"ytsearch{count}:{query}"]
    r = core._run(cmd, timeout=90)
    if r.returncode != 0 or not r.stdout.strip():
        err = [l for l in (r.stderr or "").splitlines() if l.startswith("ERROR")]
        raise IOError((err[-1] if err else r.stderr.strip()[-300:]) or "la búsqueda no respondió")
    data = json.loads(r.stdout)
    out = []
    for e in data.get("entries") or []:
        vid = e.get("id")
        if not vid or e.get("ie_key") not in (None, "Youtube"):
            continue
        out.append({
            "id": vid,
            "url": f"https://www.youtube.com/watch?v={vid}",
            "title": e.get("title") or "",
            "channel": e.get("channel") or e.get("uploader") or "",
            "duration": e.get("duration"),
        })
    return out


def find(item: Item, count: int = 6) -> Item:
    """Busca la canción y deja elegido el mejor resultado (los demás quedan como alternativas)."""
    cands = youtube_search(item.query, count)
    item.candidates = cands
    best = pick_best(item.query, cands)
    if not best:
        item.status = "Sin resultados"
        return item
    choose(item, best)
    item.status = "Encontrada"
    return item


def choose(item: Item, c: dict) -> None:
    item.url = c["url"]
    item.title = c.get("title", "")
    item.channel = c.get("channel", "")
    item.duration = c.get("duration")


def search_to_url(text: str) -> tuple[str, dict]:
    """Para escribir el nombre de una canción en vez de un enlace: devuelve el mejor video."""
    best = pick_best(text, youtube_search(text, 6))
    if not best:
        raise IOError(f"No encontré nada en YouTube para \"{text}\".")
    return best["url"], best


def _word_match(query: str, c: dict) -> float:
    qwords = [w for w in _plain(query).split() if len(w) > 1]
    hay = set(_plain(c.get("title", "")).split()) | set(_plain(c.get("channel", "")).split())
    return sum(w in hay for w in qwords) / len(qwords) if qwords else 0


def soundcloud_search(query: str, count: int = 4) -> List[dict]:
    """Busca en SoundCloud con yt-dlp (no pide "no soy un robot" como YouTube)."""
    cmd = core.ytdlp_cmd() + ["--skip-download", "--dump-json", "--no-warnings", "--ignore-errors",
                              "--encoding", "utf-8", f"scsearch{count}:{query}"]
    r = core._run(cmd, timeout=120)
    out = []
    for line in (r.stdout or "").splitlines():
        line = line.strip()
        if not line.startswith("{"):
            continue
        try:
            e = json.loads(line)
        except ValueError:
            continue
        url = e.get("webpage_url") or e.get("original_url") or e.get("url")
        if not url:
            continue
        out.append({"id": str(e.get("id") or ""), "url": url, "title": e.get("title") or "",
                    "channel": e.get("uploader") or "", "duration": e.get("duration"), "source": "SoundCloud"})
    if not out and r.returncode != 0:
        err = [l for l in (r.stderr or "").splitlines() if l.startswith("ERROR")]
        raise IOError((err[-1] if err else "SoundCloud no respondió")[:200])
    return out


def soundcloud_pick(query: str, candidates: List[dict], duration: Optional[float] = None) -> Optional[dict]:
    """La misma canción en SoundCloud: nombre parecido, no un adelanto de 30 s y duración parecida a la de YouTube."""
    ok = []
    for c in candidates:
        d = c.get("duration") or 0
        if d and d < 60:  # adelantos de canciones de pago
            continue
        if duration and d and abs(d - duration) > max(30, 0.2 * duration):
            continue
        if _word_match(query, c) < 0.6:
            continue
        ok.append(c)
    return pick_best(query, ok)


def soundcloud_find(item: Item) -> Optional[dict]:
    return soundcloud_pick(item.query, soundcloud_search(item.query), item.duration)


def fmt_duration(d: Optional[float]) -> str:
    if not d:
        return ""
    d = int(d)
    return f"{d // 3600}:{d % 3600 // 60:02d}:{d % 60:02d}" if d >= 3600 else f"{d // 60}:{d % 60:02d}"
