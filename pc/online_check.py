"""Prueba con internet real (solo informativa en GitHub Actions: las redes suelen bloquear esos servidores)."""
import sys
import tempfile
import threading
from pathlib import Path

import core
import musica

LINKS = sys.argv[1:] or ["https://www.youtube.com/watch?v=jNQXAC9IVRw", "https://vimeo.com/76979871"]
print("yt-dlp", core.ytdlp_version(), "| ffmpeg", core.ffmpeg_path(), "| deno", core.deno_path())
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

for q, dur in [("A Flock Of Seagulls - I Ran (So Far Away)", 238), ("Bee Gees - Night Fever", 209)]:
    d = Path(tempfile.mkdtemp())
    try:
        cands = musica.soundcloud_search(q)
        for x in cands:
            print("   candidato:", x["title"], "|", x["channel"], "|", x["duration"], "|", x["url"],
                  "| palabras", round(musica._word_match(q, x), 2))
        c = musica.soundcloud_pick(q, cands, dur)
        print("SOUNDCLOUD", q, "->", c and (c["title"], c["channel"], c["duration"], c["url"]))
        if c:
            files = core.download(c["url"], "audio", lambda t, p: None, threading.Event(), browser="ninguno", dest=d)
            print("SOUNDCLOUD OK", [f"{f.name} ({f.stat().st_size // 1024} KB)" for f in files])
    except Exception as e:
        print("SOUNDCLOUD FALLA", q, str(e).replace("\n", " ")[:300])
