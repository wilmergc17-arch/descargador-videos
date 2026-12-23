"""Prueba con internet real (solo informativa en GitHub Actions: las redes suelen bloquear esos servidores)."""
import sys
import tempfile
import threading
from pathlib import Path

import core
import musica

LINKS = sys.argv[1:] or ["https://www.youtube.com/watch?v=jNQXAC9IVRw", "https://vimeo.com/76979871"]
print("yt-dlp", core.ytdlp_version(), "| ffmpeg", core.ffmpeg_path())
for q in ["Juan Gabriel - Querida", "Luis Fonsi Despacito"]:
    try:
        cands = musica.youtube_search(q, 6)
        best = musica.pick_best(q, cands)
        print("BUSQUEDA OK", q, "->", best and (best["title"], best["channel"], best["duration"]), f"({len(cands)} resultados)")
    except Exception as e:
        print("BUSQUEDA FALLA", q, str(e)[:300])
for link, quality in [(l, "720") for l in LINKS] + [(LINKS[0], "audio")]:
    d = Path(tempfile.mkdtemp())
    try:
        files = core.download(link, quality, lambda t, p: None, threading.Event(), dest=d)
        print("OK  ", link, quality, [f"{f.name} ({f.stat().st_size // 1024} KB)" for f in files])
    except Exception as e:
        print("FALLA", link, quality, str(e).replace("\n", " ")[:300])
    print(core.last_report())
    print("-" * 60)
