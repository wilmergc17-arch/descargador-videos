"""Ventana "Lista de canciones": importar un Excel, buscar cada canción en YouTube y bajarlas en MP3 (o video)."""

from __future__ import annotations

import queue
import threading
import time
import tkinter as tk
import random
import webbrowser
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from tkinter import filedialog, messagebox, ttk

import customtkinter as ctk

import core
import musica
import tema
from navegador_ui import browser_choice

SEARCH_THREADS = 3


class ListWindow:
    """Sección "Lista" de la ventana principal."""

    def __init__(self, app, parent, items=None, name="Lista"):
        self.app = app
        self.root = app.root
        self.items: list[musica.Item] = []
        self.name = name
        self.events: "queue.Queue[tuple]" = queue.Queue()
        self.cancel = threading.Event()
        self.busy = False
        self.frame = f = parent
        self.win = parent.winfo_toplevel()  # para los diálogos

        # ---- barra de acciones
        top = ctk.CTkFrame(f, fg_color="transparent")
        top.pack(fill="x")
        tema.primary(top, "📂  Importar Excel", self.import_file, height=38, size=13, width=160).pack(side="left")
        tema.secondary(top, "Pegar lista", self.paste_list, width=110).pack(side="left", padx=(8, 0))
        tema.secondary(top, "Agregar canción", self.add_one, width=140).pack(side="left", padx=(8, 0))
        tema.ghost(top, "Vaciar", self.clear).pack(side="right")
        tema.ghost(top, "Guardar resultados", self.save).pack(side="right", padx=4)
        self.auto = tk.BooleanVar(value=app.cfg.get("lista_auto_buscar", True))
        tema.switch(top, "Buscar al importar", self.auto).pack(side="right", padx=8)

        # ---- tabla
        card = tema.card(f)
        card.pack(fill="both", expand=True, pady=12)
        tf = ctk.CTkFrame(card, fg_color="transparent")
        tf.pack(fill="both", expand=True, padx=10, pady=10)
        cols = ("n", "query", "found", "dur", "status")
        self.tree = ttk.Treeview(tf, columns=cols, show="headings", selectmode="extended", style="DV.Treeview")
        for c, text, w, st in (("n", "#", 44, False), ("query", "Canción buscada", 240, True),
                               ("found", "Encontrado", 340, True), ("dur", "Duración", 92, False),
                               ("status", "Estado", 150, False)):
            self.tree.heading(c, text=text, anchor="w" if st else "center")
            self.tree.column(c, width=w, stretch=st, anchor="w" if st else "center")
        sb = tema.scrollbar(tf, self.tree.yview)
        self.tree.configure(yscrollcommand=sb.set)
        self.tree.pack(side="left", fill="both", expand=True)
        sb.pack(side="right", fill="y")
        tema.tree_tags(self.tree)
        self.tree.bind("<Double-Button-1>", lambda e: self.change_result())
        self.tree.bind("<Delete>", lambda e: self.remove())
        self.tree.bind("<Button-3>", self._menu)
        self.empty = tema.label(tf, "Importa un Excel o pega una lista con una canción por fila.\n"
                                    "Si tiene columnas \"Canción\" y \"Artista\" se usan las dos. Cada canción se busca "
                                    "sola en YouTube;\ndoble clic en una fila para cambiar el video elegido.",
                                size=13, secondary=True, justify="center")
        self.empty.place(relx=0.5, rely=0.5, anchor="center")

        self.menu = tema.menu(self.win)
        self.menu.add_command(label="Cambiar video elegido…", command=self.change_result)
        self.menu.add_command(label="Editar búsqueda…", command=self.edit_query)
        self.menu.add_command(label="Abrir en YouTube", command=self.open_youtube)
        self.menu.add_separator()
        self.menu.add_command(label="Quitar de la lista", command=self.remove)

        # ---- barra inferior
        bottom = tema.card(f)
        bottom.pack(fill="x")
        bi = ctk.CTkFrame(bottom, fg_color="transparent")
        bi.pack(fill="x", padx=16, pady=14)
        row = ctk.CTkFrame(bi, fg_color="transparent")
        row.pack(fill="x")
        col = ctk.CTkFrame(row, fg_color="transparent")
        col.pack(side="left")
        tema.label(col, "Formato", size=12, secondary=True).pack(anchor="w")
        self.q_keys = ["audio"] + [k for k in core.QUALITIES if k != "audio"]
        q = app.cfg.get("lista_calidad", "audio")
        self.quality = tema.Choice(col, self.q_keys, core.QUALITIES.get, q if q in self.q_keys else "audio", width=210)
        self.quality.pack(anchor="w", pady=(2, 0))
        col = ctk.CTkFrame(row, fg_color="transparent")
        col.pack(side="left", padx=12)
        tema.label(col, "Navegador", size=12, secondary=True).pack(anchor="w")
        self.browser = browser_choice(col, width=250)
        self.browser.pack(anchor="w", pady=(2, 0))
        self.dl_btn = tema.primary(row, "⬇   Descargar todo", self.download_all, width=200)
        self.dl_btn.pack(side="right", anchor="s")
        self.search_btn = tema.secondary(row, "🔎  Buscar en YouTube", self.search_all, height=46, width=180)
        self.search_btn.pack(side="right", anchor="s", padx=8)

        srow = ctk.CTkFrame(bi, fg_color="transparent")
        srow.pack(fill="x", pady=(12, 0))
        self.status = tema.label(srow, "Importa un Excel para empezar.", size=12, wraplength=700)
        self.status.pack(side="left", fill="x", expand=True)
        tema.ghost(srow, "📂  Abrir carpeta", self.open_folder).pack(side="right")
        self.cancel_btn = tema.ghost(srow, "Cancelar", self.cancel.set, state="disabled")
        self.cancel_btn.pack(side="right", padx=4)
        self.bar = tema.progress(bi)
        self.bar.pack(fill="x", pady=(8, 0))

        self.frame.after(100, self._poll)
        if items:
            self.add_items(items, name)

    # ------------------------------------------------------------ lista

    def dest(self) -> Path:
        d = core.downloads_dir() / core.safe_name(self.name, "Lista")
        d.mkdir(parents=True, exist_ok=True)
        return d

    def add_items(self, items, name=None, search=None):
        if name and not self.items:
            self.name = name
        known = {(it.url or musica._plain(it.query)) for it in self.items}
        new = [it for it in items if (it.url or musica._plain(it.query)) not in known]
        self.items += new
        self._refresh()
        self._set_status(f"{len(new)} canciones agregadas ({len(self.items)} en total). "
                         f"Se guardarán en Descargas\\{core.APP_NAME}\\{core.safe_name(self.name, 'Lista')}.", None)
        if new and (self.auto.get() if search is None else search):
            self.search_all()

    def _row(self, i, it):
        tag = ("ok" if it.status.startswith("Descargada") else
               "bad" if it.status.startswith(("Sin", "Error", "Falló")) else
               "work" if it.status.endswith("…") or "%" in it.status else "")
        found = it.title + (f"  ·  {it.channel}" if it.channel else "")
        return (i + 1, it.query, found, musica.fmt_duration(it.duration), it.status), (tag,)

    def _refresh(self):
        self.tree.delete(*self.tree.get_children())
        for i, it in enumerate(self.items):
            values, tags = self._row(i, it)
            self.tree.insert("", "end", iid=str(i), values=values, tags=tags)
        if self.items:
            self.empty.place_forget()
        else:
            self.empty.place(relx=0.5, rely=0.5, anchor="center")

    def _update(self, i):
        if 0 <= i < len(self.items) and self.tree.exists(str(i)):
            values, tags = self._row(i, self.items[i])
            self.tree.item(str(i), values=values, tags=tags)

    def _selected(self) -> list[int]:
        return [int(s) for s in self.tree.selection()]

    def _menu(self, e):
        row = self.tree.identify_row(e.y)
        if row:
            if row not in self.tree.selection():
                self.tree.selection_set(row)
            self.menu.tk_popup(e.x_root, e.y_root)

    # ------------------------------------------------------------ botones

    def import_file(self):
        path = filedialog.askopenfilename(parent=self.win, title="Elige el Excel con las canciones", filetypes=[
            ("Excel o CSV", "*.xlsx *.xlsm *.xls *.csv *.txt"), ("Todos los archivos", "*.*")])
        if not path:
            return
        try:
            items = musica.read_file(Path(path))
        except Exception as e:
            messagebox.showerror("No se pudo leer el archivo", str(e), parent=self.win)
            return
        if not items:
            messagebox.showwarning("Lista vacía", "No encontré nombres de canciones en ese archivo.", parent=self.win)
            return
        self.add_items(items, Path(path).stem)

    def paste_list(self):
        dlg = tema.dialog(self.win, "Pegar lista", 560, 440)
        body = ctk.CTkFrame(dlg, fg_color="transparent")
        body.pack(fill="both", expand=True, padx=18, pady=16)
        tema.label(body, "Una canción por línea (también puedes copiar las celdas desde Excel). "
                         "Ejemplo: Juan Gabriel - Querida", size=12, secondary=True, wraplength=520).pack(anchor="w")
        txt = tema.textbox(body, wrap="none")
        txt.pack(fill="both", expand=True, pady=10)
        try:
            clip = self.root.clipboard_get()
            if "\n" in clip.strip():
                txt.insert("1.0", clip)
        except tk.TclError:
            pass

        def ok():
            items = musica.items_from_text(txt.get("1.0", "end"))
            dlg.destroy()
            if items:
                self.add_items(items, "Lista " + time.strftime("%Y-%m-%d"))

        row = ctk.CTkFrame(body, fg_color="transparent")
        row.pack(fill="x")
        tema.primary(row, "Agregar", ok, height=36, size=13, width=110).pack(side="right")
        tema.secondary(row, "Cancelar", dlg.destroy, width=100).pack(side="right", padx=8)
        dlg.after(300, txt.focus_set)

    def add_one(self):
        q = tema.ask_text(self.win, "Agregar canción", "Nombre de la canción (y artista):")
        if q and q.strip():
            self.add_items(musica.items_from_text(q.strip()), "Lista " + time.strftime("%Y-%m-%d"), search=True)

    def save(self):
        if not self.items:
            return
        path = filedialog.asksaveasfilename(parent=self.win, defaultextension=".xlsx",
                                            initialfile=f"{core.safe_name(self.name, 'Lista')} - resultados.xlsx",
                                            filetypes=[("Excel", "*.xlsx")])
        if path:
            try:
                musica.save_results(self.items, Path(path))
                self._set_status(f"Resultados guardados en {path}", None)
            except Exception as e:
                messagebox.showerror("No se pudo guardar", str(e), parent=self.win)

    def clear(self):
        if self.busy:
            return
        self.items = []
        self.name = "Lista"
        self._refresh()
        self._set_status("Lista vacía.", None)

    def remove(self):
        if self.busy:
            return
        for i in sorted(self._selected(), reverse=True):
            del self.items[i]
        self._refresh()

    def edit_query(self):
        sel = self._selected()
        if not sel or self.busy:
            return
        it = self.items[sel[0]]
        q = tema.ask_text(self.win, "Editar búsqueda", "Buscar en YouTube:", it.query)
        if q and q.strip():
            it.query, it.url, it.title, it.channel, it.duration = q.strip(), None, "", "", None
            it.status, it.candidates = "Pendiente", []
            self._update(sel[0])
            self._start(self._search_job, [sel[0]])

    def open_youtube(self):
        for i in self._selected():
            if self.items[i].url:
                webbrowser.open(self.items[i].url)

    def change_result(self):
        sel = self._selected()
        if not sel:
            return
        idx = sel[0]
        it = self.items[idx]
        if not it.candidates:
            if not self.busy:
                self._start(self._search_job, [idx])
            return
        dlg = tema.dialog(self.win, "Elegir video", 680, 380)
        body = ctk.CTkFrame(dlg, fg_color="transparent")
        body.pack(fill="both", expand=True, padx=18, pady=16)
        tema.label(body, f"Resultados para: {it.query}", size=14, bold=True).pack(anchor="w")
        choice = tk.IntVar(value=next((n for n, c in enumerate(it.candidates) if c["url"] == it.url), 0))
        lst = ctk.CTkScrollableFrame(body, fg_color=tema.FIELD, corner_radius=tema.RADIUS)
        lst.pack(fill="both", expand=True, pady=10)
        for n, c in enumerate(it.candidates):
            ctk.CTkRadioButton(lst, text=f"{c['title']}  ·  {c.get('channel', '')}  ({musica.fmt_duration(c.get('duration'))})",
                               variable=choice, value=n, font=tema.font(13), text_color=tema.TEXT,
                               fg_color=tema.ACCENT, hover_color=tema.ACCENT_HOVER).pack(anchor="w", padx=8, pady=5)

        def pick():
            musica.choose(it, it.candidates[choice.get()])
            it.status = "Elegida a mano"
            self._update(idx)
            dlg.destroy()

        def listen():
            webbrowser.open(it.candidates[choice.get()]["url"])

        row = ctk.CTkFrame(body, fg_color="transparent")
        row.pack(fill="x")
        tema.primary(row, "Usar este", pick, height=36, size=13, width=120).pack(side="right")
        tema.secondary(row, "Ver en YouTube", listen, width=140).pack(side="right", padx=8)

    def search_all(self):
        todo = [i for i, it in enumerate(self.items) if not it.url and not it.status.startswith("Sin")]
        if not todo:
            self._set_status("Todas las canciones ya tienen video elegido.", None)
            return
        self._start(self._search_job, todo)

    def download_all(self):
        sel = self._selected()
        idx = sel if len(sel) > 1 else list(range(len(self.items)))
        todo = [i for i in idx if not self.items[i].status.startswith("Descargada")]
        if not todo:
            self._set_status("No hay nada pendiente por descargar.", None)
            return
        cfg = core.load_config()
        cfg["lista_calidad"] = self.q_keys[self.quality.current()]
        cfg["lista_auto_buscar"] = bool(self.auto.get())
        core.save_config(cfg)
        self._start(self._download_job, todo, self.q_keys[self.quality.current()])

    def open_folder(self):
        core.open_path(self.dest() if self.items else core.downloads_dir())

    def close(self):
        self.cancel.set()

    # ------------------------------------------------------------ trabajo en segundo plano

    def _start(self, job, *args):
        if self.busy:
            self._set_status("Espera a que termine lo que está en curso (o toca Cancelar).", None)
            return
        self.busy = True
        self.cancel.clear()
        for b in (self.search_btn, self.dl_btn):
            b.configure(state="disabled")
        self.cancel_btn.configure(state="normal", text_color=tema.ACCENT)
        threading.Thread(target=self._run, args=(job, args), daemon=True).start()

    def _run(self, job, args):
        try:
            job(*args)
        except core.Cancelled:
            self.events.put(("status", "Cancelado.", None))
        except Exception as e:
            self.events.put(("status", f"Error: {e}", None))
        finally:
            self.events.put(("idle",))

    def _search_one(self, i):
        if self.cancel.is_set():
            return
        it = self.items[i]
        it.status = "Buscando…"
        self.events.put(("row", i))
        try:
            musica.find(it)
        except Exception as e:
            it.status = "Error al buscar"
            it.title = str(e)[:120]
        self.events.put(("row", i))

    def _search_job(self, idx):
        total = len(idx)
        done = [0]

        def one(i):
            self._search_one(i)
            done[0] += 1
            self.events.put(("status", f"Buscando en YouTube… {done[0]} de {total}", done[0] * 100 / total))

        self.events.put(("status", f"Buscando {total} canciones en YouTube…", 0))
        with ThreadPoolExecutor(SEARCH_THREADS) as pool:
            list(pool.map(one, idx))
        if self.cancel.is_set():
            raise core.Cancelled()
        found = sum(1 for i in idx if self.items[i].url)
        self.events.put(("status", f"Listo: {found} de {total} encontradas. Revisa la lista y toca \"Descargar todo\".",
                         None))

    def _download_job(self, idx, quality):
        missing = [i for i in idx if not self.items[i].url and not self.items[i].status.startswith("Sin")]
        if missing:
            self._search_job(missing)
        dest = self.dest()
        todo = [i for i in idx if self.items[i].url or quality == "audio"]
        audio = quality == "audio"
        ok = fail = from_sc = 0
        self.blocked_streak = 0
        self.sc_first = False  # YouTube bloqueó seguido: en MP3 se va directo a SoundCloud
        for n, i in enumerate(todo):
            if self.cancel.is_set():
                raise core.Cancelled()
            it = self.items[i]

            def prog(text, pct, it=it, i=i, n=n):
                it.status = f"{pct:.0f}%" if pct >= 0 else (text[:18] + "…")
                self.events.put(("row", i))
                overall = (n * 100 + (pct if pct >= 0 else 0)) / len(todo)
                extra = "" if pct >= 0 else f"  ·  {text}"
                mode = "  [YouTube bloqueado: usando SoundCloud]" if self.sc_first else ""
                self.events.put(("status", f"Descargando {n + 1} de {len(todo)}: {it.title or it.query}{extra}{mode}",
                                 overall))

            try:
                files, source = self._download_one(it, i, quality, prog, dest, n)
                it.file = files[0]
                it.status = "Descargada" + (f" ({source})" if source != "YouTube" else "")
                ok += 1
                from_sc += source == "SoundCloud"
            except core.Cancelled:
                it.status = "Cancelada"
                self.events.put(("row", i))
                raise
            except Exception as e:
                it.status = "Falló"
                it.title = (it.title + "  ✖ " if it.title else "") + str(e).splitlines()[-1][:100]
                fail += 1
            self.events.put(("row", i))
        msg = f"Terminado: {ok} descargadas"
        if from_sc:
            msg += f" ({from_sc} desde SoundCloud porque YouTube estaba bloqueando)"
        if fail:
            msg += f", {fail} fallaron (vuelve a tocar Descargar todo más tarde para reintentar solo esas)"
        self.events.put(("status", msg + f". Carpeta: Descargas\\{core.APP_NAME}\\{dest.name}", 100 if not fail else None))
        self.events.put(("bell",))

    # Solo para video (SoundCloud no tiene video): si YouTube bloquea, esperar y reintentar.
    BOT_WAITS = (90, 240)
    BLOCKS_BEFORE_SC = 2  # bloqueos seguidos de YouTube antes de pasar a SoundCloud primero

    def _download_one(self, it, i, quality, prog, dest, n):
        """Devuelve (archivos, fuente). En MP3, si YouTube falla o bloquea, busca la misma canción en SoundCloud."""
        audio = quality == "audio"
        yt_error = None
        if it.url and not (audio and self.sc_first):
            if n > 0:
                # Pausa corta entre canciones: bajar cientos seguidas hace que YouTube pida "no soy un robot".
                self._wait(random.uniform(2, 4), None)
            try:
                files = self._download_with_retries(it, i, quality, prog, dest, retry=not audio)
                self.blocked_streak = 0
                return files, "YouTube" if core.is_youtube(it.url) else "enlace"
            except core.Cancelled:
                raise
            except Exception as e:
                yt_error = e
                if core.is_bot_block(str(e)):
                    self.blocked_streak += 1
                    if audio and self.blocked_streak >= self.BLOCKS_BEFORE_SC:
                        self.sc_first = True
                if not audio:
                    raise
        prog("Buscando en SoundCloud", -1)
        try:
            c = musica.soundcloud_find(it)
        except core.Cancelled:
            raise
        except Exception as e:
            c = None
            sc_error = str(e)
        else:
            sc_error = "no está en SoundCloud (o solo hay un adelanto)"
        if c:
            files = core.download(c["url"], quality, prog, self.cancel, browser="ninguno", dest=dest)
            it.title = f"{c['title']}  ·  {c['channel']}  ·  SoundCloud"
            it.channel = ""
            return files, "SoundCloud"
        if yt_error is not None:
            raise IOError(f"{str(yt_error).splitlines()[-1][:80]} | SoundCloud: {sc_error}")
        raise IOError(f"YouTube bloqueado; SoundCloud: {sc_error}")

    def _download_with_retries(self, it, i, quality, prog, dest, retry=True):
        waits = self.BOT_WAITS if retry else ()
        for attempt in range(len(waits) + 1):
            try:
                return core.download(it.url, quality, prog, self.cancel,
                                     browser=core.browser_choice(), dest=dest)
            except core.Cancelled:
                raise
            except Exception as e:
                if not core.is_bot_block(str(e)) or attempt == len(waits):
                    raise
                it.status = "Esperando…"
                self.events.put(("row", i))
                self._wait(waits[attempt], "YouTube pidió una pausa (\"no soy un robot\"). Reintento en {s} s…")

    def _wait(self, seconds, message):
        """Espera sin bloquear la ventana; se puede cancelar. message lleva {s} para la cuenta regresiva."""
        end = time.time() + seconds
        while True:
            left = end - time.time()
            if left <= 0:
                return
            if message:
                self.events.put(("status", message.format(s=int(left) + 1), None))
            if self.cancel.wait(min(1.0, left)):
                raise core.Cancelled()

    def _set_status(self, text, pct):
        self.status.configure(text=text)
        self.bar.set(max(0, min(pct or 0, 100)) / 100)

    def _poll(self):
        try:
            while True:
                ev = self.events.get_nowait()
                if ev[0] == "row":
                    self._update(ev[1])
                elif ev[0] == "status":
                    self._set_status(ev[1], ev[2])
                    if "navegador" in ev[1].lower() or ev[1].startswith("Terminado"):
                        import navegador_ui
                        navegador_ui.refresh_all()  # el modo automático pudo encontrar un navegador
                elif ev[0] == "idle":
                    self.busy = False
                    for b in (self.search_btn, self.dl_btn):
                        b.configure(state="normal")
                    self.cancel_btn.configure(state="disabled", text_color=tema.TEXT_2)
                elif ev[0] == "bell":
                    try:
                        self.win.bell()
                    except tk.TclError:
                        pass
        except queue.Empty:
            pass
        except tk.TclError:
            return
        try:
            self.frame.after(150, self._poll)
        except tk.TclError:
            pass
