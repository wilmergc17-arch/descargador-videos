"""Ventana de "Descargar Video" para PC: pega (o copia) un enlace y se guarda en Descargas.

Tres secciones, igual que la app de Android: Descargar, Lista y Ajustes.
"""

from __future__ import annotations

import os
import queue
import subprocess
import sys
import threading
import time
import tkinter as tk
from pathlib import Path
from tkinter import messagebox, ttk

import customtkinter as ctk

import core
import musica
import tema
from navegador_ui import BROWSER_HELP, browser_choice

VERSION = os.environ.get("DV_VERSION", "dev")
try:
    from version import VERSION  # generado al compilar
except Exception:
    pass

SECTIONS = ("Descargar", "Lista", "Ajustes")


class App:
    def __init__(self, root: ctk.CTk, initial: str | None):
        self.root = root
        self.cfg = core.load_config()
        self.events: "queue.Queue[tuple]" = queue.Queue()
        self.jobs: "queue.Queue[tuple]" = queue.Queue()
        self.cancel = threading.Event()
        self.pending = 0
        self.last_clip = ""
        self.last_files: dict[str, Path] = {}
        self.recent: dict[str, float] = {}
        self.list_window = None

        root.title(core.APP_NAME)
        root.geometry("1000x700")
        root.minsize(820, 600)
        tema.window_bg(root)
        self._icon()
        tema.style_tree(root)

        # ---- encabezado: marca + secciones
        head = ctk.CTkFrame(root, fg_color="transparent")
        head.pack(fill="x", padx=24, pady=(18, 10))
        logo = ctk.CTkLabel(head, text="⬇", width=40, height=40, corner_radius=12, fg_color=tema.ACCENT,
                            text_color="#FFFFFF", font=tema.font(20, "bold"))
        logo.pack(side="left")
        names = ctk.CTkFrame(head, fg_color="transparent")
        names.pack(side="left", padx=12)
        tema.label(names, "Descargar Video", size=18, bold=True).pack(anchor="w")
        tema.label(names, "TikTok · Instagram · Facebook · X · YouTube · Ok.ru y más", size=12,
                   secondary=True).pack(anchor="w")
        self.tabs = ctk.CTkSegmentedButton(
            head, values=list(SECTIONS), command=self.show, height=36, font=tema.font(13, "bold"),
            corner_radius=10, fg_color=tema.FIELD, selected_color=tema.CARD, selected_hover_color=tema.CARD,
            unselected_color=tema.FIELD, unselected_hover_color=tema.FIELD_HOVER, text_color=tema.TEXT)
        self.tabs.pack(side="right")

        self.body = ctk.CTkFrame(root, fg_color="transparent")
        self.body.pack(fill="both", expand=True, padx=24, pady=(0, 20))
        self.pages = {
            "Descargar": self._build_download(self.body),
            "Lista": ctk.CTkFrame(self.body, fg_color="transparent"),
            "Ajustes": self._build_settings(self.body),
        }
        self.show("Descargar")

        threading.Thread(target=self._worker, daemon=True).start()
        threading.Thread(target=self._update_engine, daemon=True).start()
        root.after(100, self._poll)

        try:
            self.last_clip = root.clipboard_get()
        except tk.TclError:
            self.last_clip = ""
        if initial:
            self._set_entry(initial)
            self.start()
        elif core.is_social_link(self.last_clip):
            self._set_entry(core.extract_url(self.last_clip))
        root.after(1000, self._watch_clipboard)
        root.after(300, self.entry.focus_set)

    # ------------------------------------------------------------ secciones

    def show(self, name: str):
        if name == "Lista" and self.list_window is None:
            import lista
            self.list_window = lista.ListWindow(self, self.pages["Lista"])
        for n, page in self.pages.items():
            if n == name:
                page.pack(fill="both", expand=True)
            else:
                page.pack_forget()
        self.tabs.set(name)
        if name == "Ajustes":
            self._refresh_settings()

    def _build_download(self, parent) -> ctk.CTkFrame:
        page = ctk.CTkFrame(parent, fg_color="transparent")

        # Tarjeta principal: enlace, formato y botones
        c = tema.card(page)
        c.pack(fill="x")
        inner = ctk.CTkFrame(c, fg_color="transparent")
        inner.pack(fill="x", padx=20, pady=20)
        tema.label(inner, "Enlace del video o nombre de la canción", size=13, bold=True).pack(anchor="w")
        row = ctk.CTkFrame(inner, fg_color="transparent")
        row.pack(fill="x", pady=(8, 14))
        self.entry = tema.entry(row, "Pega aquí el enlace (Ctrl+V) o escribe, por ejemplo: Juan Gabriel - Querida")
        self.entry.pack(side="left", fill="x", expand=True)
        self.entry.bind("<Return>", lambda e: self.start())
        tema.secondary(row, "Pegar", self.paste, height=46, width=90).pack(side="left", padx=(10, 0))

        opts = ctk.CTkFrame(inner, fg_color="transparent")
        opts.pack(fill="x")
        col1 = ctk.CTkFrame(opts, fg_color="transparent")
        col1.pack(side="left")
        tema.label(col1, "Calidad", size=12, secondary=True).pack(anchor="w")
        self.quality_keys = list(core.QUALITIES)
        q = self.cfg.get("calidad", "compatible")
        self.quality = tema.Choice(col1, self.quality_keys, core.QUALITIES.get, q if q in core.QUALITIES else "compatible",
                                   lambda k: self._save(), width=240)
        self.quality.pack(anchor="w", pady=(2, 0))
        col2 = ctk.CTkFrame(opts, fg_color="transparent")
        col2.pack(side="left", padx=16)
        tema.label(col2, "Navegador", size=12, secondary=True).pack(anchor="w")
        self.browser = browser_choice(col2, width=300)
        self.browser.pack(anchor="w", pady=(2, 0))

        btns = ctk.CTkFrame(inner, fg_color="transparent")
        btns.pack(fill="x", pady=(18, 10))
        btns.grid_columnconfigure((0, 1), weight=1, uniform="b")
        self.btn = tema.primary(btns, "⬇   Descargar", self.start)
        self.btn.grid(row=0, column=0, sticky="ew", padx=(0, 6))
        self.mp3_btn = ctk.CTkButton(btns, text="♪   Descargar MP3", command=lambda: self.start(quality="audio"),
                                     height=46, corner_radius=tema.RADIUS, fg_color=tema.ACCENT_SOFT,
                                     hover_color=tema.FIELD_HOVER, text_color=tema.ACCENT, font=tema.font(15, "bold"))
        self.mp3_btn.grid(row=0, column=1, sticky="ew", padx=(6, 0))

        self.auto = tk.BooleanVar(value=self.cfg.get("auto", True))
        tema.switch(inner, "Descargar solo al copiar un enlace (como el atajo de iPhone)", self.auto,
                    self._save).pack(anchor="w")

        # Tarjeta de estado
        st = tema.card(page)
        st.pack(fill="x", pady=(14, 0))
        sti = ctk.CTkFrame(st, fg_color="transparent")
        sti.pack(fill="x", padx=20, pady=16)
        top = ctk.CTkFrame(sti, fg_color="transparent")
        top.pack(fill="x")
        self.status = tema.label(top, "Listo.", size=13, wraplength=760)
        self.status.pack(side="left", fill="x", expand=True)
        self.cancel_btn = tema.ghost(top, "Cancelar", self.cancel_job, state="disabled")
        self.cancel_btn.pack(side="right")
        self.bar = tema.progress(sti)
        self.bar.pack(fill="x", pady=(10, 0))

        # Últimas descargas
        hist = tema.card(page)
        hist.pack(fill="both", expand=True, pady=(14, 0))
        hh = ctk.CTkFrame(hist, fg_color="transparent")
        hh.pack(fill="x", padx=20, pady=(14, 6))
        tema.label(hh, "Últimas descargas", size=14, bold=True).pack(side="left")
        tema.ghost(hh, "Ver informe", self.show_report).pack(side="right")
        tema.ghost(hh, "📂  Abrir carpeta", self.open_folder).pack(side="right", padx=4)
        tf = ctk.CTkFrame(hist, fg_color="transparent")
        tf.pack(fill="both", expand=True, padx=14, pady=(0, 14))
        self.history = ttk.Treeview(tf, columns=("name", "state"), show="headings", style="DV.Treeview", height=5)
        self.history.heading("name", text="Archivo", anchor="w")
        self.history.heading("state", text="Estado", anchor="w")
        self.history.column("name", stretch=True, width=560, anchor="w")
        self.history.column("state", stretch=False, width=140, anchor="w")
        sb = tema.scrollbar(tf, self.history.yview)
        self.history.configure(yscrollcommand=sb.set)
        self.history.pack(side="left", fill="both", expand=True)
        sb.pack(side="right", fill="y")
        tema.tree_tags(self.history)
        self.history.bind("<Double-Button-1>", lambda e: self.open_selected())
        self.history_empty = tema.label(tf, "Aquí aparecerán tus descargas. Doble clic para abrirlas.", size=12,
                                        secondary=True)
        self.history_empty.place(relx=0.5, rely=0.55, anchor="center")
        return page

    def _build_settings(self, parent) -> ctk.CTkScrollableFrame:
        page = ctk.CTkScrollableFrame(parent, fg_color="transparent", scrollbar_button_color=tema.FIELD_HOVER,
                                      scrollbar_button_hover_color=("#C9C9CE", "#48484C"))

        def section(title, text=None):
            c = tema.card(page)
            c.pack(fill="x", pady=(0, 14))
            i = ctk.CTkFrame(c, fg_color="transparent")
            i.pack(fill="x", padx=20, pady=16)
            tema.label(i, title, size=15, bold=True).pack(anchor="w")
            if text:
                tema.label(i, text, size=12, secondary=True, wraplength=820).pack(anchor="w", pady=(4, 10))
            return i

        s = section("Videos privados o que piden cuenta", BROWSER_HELP)
        browser_choice(s, width=340).pack(anchor="w")

        s = section("Motor de descarga", "yt-dlp se actualiza solo una vez al día. Si una red dejó de funcionar, "
                                         "actualízalo ahora.")
        row = ctk.CTkFrame(s, fg_color="transparent")
        row.pack(fill="x")
        self.engine_label = tema.label(row, "yt-dlp: consultando…", size=13)
        self.engine_label.pack(side="left")
        tema.secondary(row, "Actualizar ahora", self._update_now, width=150).pack(side="right")

        s = section("Usar Descargar Video desde Claude", (
            "Después de conectar, en la app de escritorio de Claude puedes pedir cosas como: \"Descarga en MP3 las 10 "
            "canciones más famosas de Juan Gabriel\" o \"Lee el Excel C:\\Users\\...\\Fiesta.xlsx y baja todas en MP3\". "
            "No necesita clave ni pago extra. Al conectar, cierra Claude por completo (también desde el ícono junto "
            "al reloj) y ábrelo de nuevo."))
        tema.secondary(s, "✳  Conectar con Claude", self.connect_claude, width=200).pack(anchor="w")
        self.claude_status = tema.label(s, "", size=12, wraplength=820)
        self.claude_status.pack(anchor="w", pady=(8, 0))

        s = section("Acerca de")
        self.about = tema.label(s, "", size=12, secondary=True)
        self.about.pack(anchor="w")
        row = ctk.CTkFrame(s, fg_color="transparent")
        row.pack(fill="x", pady=(10, 0))
        tema.secondary(row, "📂  Abrir carpeta de descargas", self.open_folder, width=230).pack(side="left")
        tema.secondary(row, "Ver informe de la última descarga", self.show_report, width=250).pack(side="left", padx=8)
        return page

    def _refresh_settings(self):
        self.about.configure(text=f"Versión {VERSION}\nLas descargas se guardan en {core.downloads_dir()}")
        threading.Thread(target=lambda: self.events.put(("label", self.engine_label,
                                                         "yt-dlp " + core.ytdlp_version())), daemon=True).start()

    def _update_now(self):
        self.engine_label.configure(text="Actualizando…")
        threading.Thread(target=lambda: self.events.put(
            ("label", self.engine_label,
             (core.update_ytdlp(force=True) or "Actualizado") + f" (yt-dlp {core.ytdlp_version()})")),
            daemon=True).start()

    def connect_claude(self):
        import claude_mcp
        exe = claude_mcp.server_exe()
        if not exe.exists():
            self.claude_status.configure(text_color=tema.BAD,
                                         text=f"No encontré {exe.name} junto al programa. Reinstala Descargar Video.")
            return
        try:
            paths = claude_mcp.install_in_claude(exe)
        except Exception as e:
            self.claude_status.configure(text_color=tema.BAD, text=str(e))
            return
        self.claude_status.configure(text_color=tema.OK, text=(
            "¡Listo! Cierra Claude por completo y ábrelo otra vez. En un chat nuevo verás \"descargar-video\" en el "
            "menú de herramientas.\nConfiguración guardada en: " + ", ".join(str(p) for p in paths)))

    # ------------------------------------------------------------ interfaz

    def _icon(self):
        ico = core.app_dir() / "icono.ico"
        if ico.exists() and core.IS_WINDOWS:
            try:
                self.root.iconbitmap(default=str(ico))
            except tk.TclError:
                pass

    def _save(self):
        self.cfg = core.load_config()
        self.cfg["calidad"] = self.quality.key()
        self.cfg["auto"] = bool(self.auto.get())
        core.save_config(self.cfg)

    def _set_entry(self, text: str):
        self.entry.delete(0, "end")
        if text:
            self.entry.insert(0, text)

    def paste(self):
        try:
            text = self.root.clipboard_get()
        except tk.TclError:
            return
        self._set_entry(core.extract_url(text) or text.strip())
        self.last_clip = text

    def start(self, text: str | None = None, quality: str | None = None):
        text = (text or self.entry.get()).strip()
        if not text:
            self._set_status("Pega el enlace del video (Ctrl+V) o escribe el nombre de una canción.", None)
            return
        quality = quality or self.quality.key()
        key = (core.extract_url(text) or text.lower()) + quality
        now = time.time()
        if now - self.recent.get(key, 0) < 30:  # mismo enlace pegado y copiado a la vez
            self._set_status("Ese enlace ya se está descargando.", None if self.pending == 0 else -1)
            self._set_entry("")
            return
        self.recent[key] = now
        self.pending += 1
        self.jobs.put((text, quality))
        self._set_entry("")
        self._set_status("En cola…" if self.pending > 1 else "Empezando…", -1)

    def cancel_job(self):
        self.cancel.set()

    def open_folder(self):
        _open(core.downloads_dir())

    def open_selected(self):
        for iid in self.history.selection():
            if iid in self.last_files:
                _open(self.last_files[iid])

    def open_list(self, items=None, name="Lista"):
        self.show("Lista")
        if items:
            self.list_window.add_items(items, name)

    def show_report(self):
        win = tema.dialog(self.root, "Informe de la última descarga", 680, 460)
        body = ctk.CTkFrame(win, fg_color="transparent")
        body.pack(fill="both", expand=True, padx=16, pady=16)
        txt = tema.textbox(body, mono=True, wrap="word")
        txt.insert("1.0", core.last_report())
        txt.pack(fill="both", expand=True)
        row = ctk.CTkFrame(body, fg_color="transparent")
        row.pack(fill="x", pady=(12, 0))

        def copy():
            content = txt.get("1.0", "end")
            self.root.clipboard_clear()
            self.root.clipboard_append(content)
            self.last_clip = content
            note.configure(text="Copiado. Pégalo en el chat si algo falló.")

        tema.primary(row, "Copiar informe", copy, height=36, size=13, width=150).pack(side="left")
        note = tema.label(row, "Pégalo en el chat si algo falló.", size=12, secondary=True)
        note.pack(side="left", padx=12)
        tema.secondary(row, "Cerrar", win.destroy, width=90).pack(side="right")

    def options(self):  # compatibilidad: antes era una ventana aparte
        self.show("Ajustes")

    def _set_status(self, text, pct):
        self.status.configure(text=text, text_color=tema.TEXT)
        if pct is None:
            self.bar.stop()
            self.bar.configure(mode="determinate")
            self.bar.set(0)
        elif pct < 0:
            if self.bar.cget("mode") != "indeterminate":
                self.bar.configure(mode="indeterminate")
                self.bar.start()
        else:
            if self.bar.cget("mode") != "determinate":
                self.bar.stop()
                self.bar.configure(mode="determinate")
            self.bar.set(max(0, min(pct, 100)) / 100)

    def _add_history(self, text: str, state: str, tag: str, path: Path | None = None):
        iid = self.history.insert("", 0, values=(text, state), tags=(tag,))
        if path:
            self.last_files[iid] = path
        self.history_empty.place_forget()

    def _watch_clipboard(self):
        try:
            clip = self.root.clipboard_get()
        except tk.TclError:
            clip = ""
        if clip and clip != self.last_clip:
            self.last_clip = clip
            if core.is_social_link(clip):
                if self.auto.get():
                    self.start(clip)
                else:
                    self._set_entry(core.extract_url(clip))
        self.root.after(1000, self._watch_clipboard)

    def _poll(self):
        try:
            while True:
                ev = self.events.get_nowait()
                kind = ev[0]
                if kind == "progress":
                    _, text, pct = ev
                    waiting = self.pending - 1
                    if waiting > 0:
                        text += f"  ({waiting} en cola)"
                    self._set_status(text + (f" {pct:.0f}%" if pct >= 0 else "…"), pct)
                elif kind == "busy":
                    self.cancel_btn.configure(state="normal" if ev[1] else "disabled",
                                              text_color=tema.ACCENT if ev[1] else tema.TEXT_2)
                elif kind == "done":
                    self.pending -= 1
                    files = ev[1]
                    for f in reversed(files):
                        self._add_history(f.name, "✔ Descargado", "ok", f)
                    self._set_status(f"Guardado en Descargas\\{core.APP_NAME}: {files[0].name}"
                                     + (f" y {len(files) - 1} más" if len(files) > 1 else ""), 100)
                    self.status.configure(text_color=tema.OK)
                    self._flash()
                elif kind == "error":
                    self.pending -= 1
                    self._add_history(ev[2][:90], "✖ Falló", "bad")
                    self._set_status("No se pudo descargar.", None)
                    self.status.configure(text_color=tema.BAD)
                    messagebox.showerror("No se pudo descargar", ev[1] + "\n\nEn \"Ver informe\" está el detalle.",
                                         parent=self.root)
                elif kind == "cancelled":
                    self.pending -= 1
                    self._set_status("Cancelado.", None)
                elif kind == "label":
                    try:
                        ev[1].configure(text=ev[2])
                    except tk.TclError:
                        pass
        except queue.Empty:
            pass
        self.root.after(100, self._poll)

    def _flash(self):
        try:
            self.root.bell()
        except tk.TclError:
            pass

    # ------------------------------------------------------------ trabajo en segundo plano

    def _update_engine(self):
        core.update_ytdlp()

    def _worker(self):
        while True:
            text, quality = self.jobs.get()
            self.cancel.clear()
            self.events.put(("busy", True))
            prog = lambda t, p: self.events.put(("progress", t, p))
            try:
                browser = core.browser_choice()
                if not core.extract_url(text):  # nombre de canción: se busca en YouTube
                    prog(f"Buscando \"{text[:50]}\" en YouTube", -1)
                    url, best = musica.search_to_url(text)
                    prog(f"Encontrado: {best['title'][:60]}", -1)
                    text = url
                files = core.download(text, quality, prog, self.cancel, browser=browser)
                self.events.put(("done", files))
            except core.Cancelled:
                self.events.put(("cancelled",))
            except Exception as e:
                self.events.put(("error", str(e), core.extract_url(text) or text))
            finally:
                self.events.put(("busy", False))


def _open(path: Path):
    core.open_path(path)


def self_test(out: Path) -> int:
    """Comprobación usada al compilar: el motor y ffmpeg están incluidos y funcionan."""
    lines, ok = [], True
    v = core.ytdlp_version()
    lines.append(f"yt-dlp: {v}")
    ok &= v[:1].isdigit()
    ff = core.ffmpeg_path()
    lines.append(f"ffmpeg: {ff}")
    ok &= bool(ff)
    deno = core.deno_path()
    lines.append(f"deno: {deno}")
    ok &= bool(deno)
    lines.append(f"descargas: {core.downloads_dir()}")
    try:
        import openpyxl  # lector de Excel incluido
        lines.append(f"openpyxl: {openpyxl.__version__}")
    except Exception as e:
        lines.append(f"openpyxl: FALTA ({e})")
        ok = False
    try:  # la interfaz moderna (customtkinter) y sus temas están incluidos
        win = ctk.CTk()
        win.destroy()
        lines.append(f"customtkinter: {ctk.__version__}")
    except Exception as e:
        lines.append(f"customtkinter: FALLA ({e})")
        ok = False
    claude = core.app_dir() / ("DescargarVideo-Claude.exe" if core.IS_WINDOWS else "DescargarVideo-Claude")
    lines.append(f"conexión con Claude: {claude.exists() or not getattr(sys, 'frozen', False)}")
    ok &= claude.exists() or not getattr(sys, "frozen", False)
    lines.append("OK" if ok else "FALLA")
    out.write_text("\n".join(lines), "utf-8")
    return 0 if ok else 1


def main():
    # En el .exe sin consola no hay stdout/stderr; cualquier print fallaría.
    for name in ("stdout", "stderr"):
        if getattr(sys, name) is None:
            setattr(sys, name, open(os.devnull, "w", encoding="utf-8"))
    args = sys.argv[1:]
    if args and args[0] == "--selftest":
        sys.exit(self_test(Path(args[1] if len(args) > 1 else "selftest.txt")))
    if core.IS_WINDOWS:
        try:
            import ctypes
            ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("Wilmer.DescargarVideo")
        except Exception:
            pass
    tema.setup()
    root = ctk.CTk()
    App(root, " ".join(args) if args else None)
    root.mainloop()


if __name__ == "__main__":
    main()
