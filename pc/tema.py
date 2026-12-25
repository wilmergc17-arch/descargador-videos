"""Aspecto de la app: colores (los mismos que la app de Android), fuentes y piezas reutilizables.

Cada color es (modo claro, modo oscuro); customtkinter elige según el modo de Windows.
"""

from __future__ import annotations

import tkinter as tk
from tkinter import ttk
from typing import Callable, Dict, List, Optional

import customtkinter as ctk

ACCENT = ("#E53935", "#E53935")        # rojo del ícono
ACCENT_HOVER = ("#C62828", "#C62828")
ACCENT_SOFT = ("#FDECEA", "#3A1F1F")
BG = ("#F5F5F7", "#121212")
CARD = ("#FFFFFF", "#1E1E1E")
FIELD = ("#F0F0F3", "#2A2A2A")
FIELD_HOVER = ("#E6E6EA", "#333336")
BORDER = ("#E2E2E6", "#333336")
TEXT = ("#1C1C1E", "#F2F2F2")
TEXT_2 = ("#6B6B70", "#A0A0A0")
OK = ("#2E7D32", "#66BB6A")
BAD = ("#C62828", "#EF5350")
RADIUS = 12

FONT_FAMILY = "Segoe UI"


def font(size=13, weight="normal") -> ctk.CTkFont:
    return ctk.CTkFont(family=FONT_FAMILY, size=size, weight=weight)


def setup() -> None:
    ctk.set_appearance_mode("system")  # claro u oscuro, como Windows


def mode_color(pair) -> str:
    """El color del par que corresponde al modo actual (para widgets de tk/ttk que no entienden pares)."""
    return pair[1] if ctk.get_appearance_mode() == "Dark" else pair[0]


# ---------------------------------------------------------------- piezas

def card(master, **kw) -> ctk.CTkFrame:
    return ctk.CTkFrame(master, fg_color=CARD, corner_radius=RADIUS, border_width=1, border_color=BORDER, **kw)


def title(master, text, size=22) -> ctk.CTkLabel:
    return ctk.CTkLabel(master, text=text, font=font(size, "bold"), text_color=TEXT, anchor="w")


def label(master, text="", size=13, secondary=False, bold=False, **kw) -> ctk.CTkLabel:
    kw.setdefault("justify", "left")
    kw.setdefault("anchor", "w")
    return ctk.CTkLabel(master, text=text, font=font(size, "bold" if bold else "normal"),
                        text_color=TEXT_2 if secondary else TEXT, **kw)


def primary(master, text, command=None, height=46, size=15, **kw) -> ctk.CTkButton:
    """Botón principal: relleno rojo, texto blanco."""
    return ctk.CTkButton(master, text=text, command=command, height=height, corner_radius=RADIUS,
                         fg_color=ACCENT, hover_color=ACCENT_HOVER, text_color="#FFFFFF",
                         text_color_disabled=("#F6B9B7", "#8C4A48"), font=font(size, "bold"), **kw)


def secondary(master, text, command=None, height=36, size=13, **kw) -> ctk.CTkButton:
    """Botón secundario: contorno, sin relleno."""
    return ctk.CTkButton(master, text=text, command=command, height=height, corner_radius=RADIUS,
                         fg_color="transparent", hover_color=FIELD_HOVER, border_width=1, border_color=BORDER,
                         text_color=TEXT, text_color_disabled=TEXT_2, font=font(size), **kw)


def ghost(master, text, command=None, height=32, size=13, **kw) -> ctk.CTkButton:
    """Botón de texto (acciones menores)."""
    return ctk.CTkButton(master, text=text, command=command, height=height, corner_radius=8,
                         fg_color="transparent", hover_color=FIELD_HOVER, text_color=TEXT_2,
                         text_color_disabled=TEXT_2, font=font(size), width=0, **kw)


def entry(master, placeholder="", height=46, size=14, **kw) -> ctk.CTkEntry:
    return ctk.CTkEntry(master, placeholder_text=placeholder, height=height, corner_radius=RADIUS,
                        fg_color=FIELD, border_color=BORDER, border_width=1, text_color=TEXT,
                        placeholder_text_color=TEXT_2, font=font(size), **kw)


def progress(master) -> ctk.CTkProgressBar:
    bar = ctk.CTkProgressBar(master, height=8, corner_radius=4, progress_color=ACCENT, fg_color=FIELD)
    bar.set(0)
    return bar


def switch(master, text, variable, command=None) -> ctk.CTkSwitch:
    return ctk.CTkSwitch(master, text=text, variable=variable, command=command, font=font(13),
                         text_color=TEXT, progress_color=ACCENT, button_color="#FFFFFF",
                         button_hover_color="#F2F2F2", fg_color=("#C9C9CE", "#48484C"),
                         switch_width=40, switch_height=22)


def textbox(master, mono=False, **kw) -> ctk.CTkTextbox:
    return ctk.CTkTextbox(master, corner_radius=RADIUS, fg_color=FIELD, border_color=BORDER, border_width=1,
                          text_color=TEXT, font=ctk.CTkFont(family="Consolas" if mono else FONT_FAMILY,
                                                            size=12 if mono else 13), **kw)


def scrollbar(master, command) -> ctk.CTkScrollbar:
    return ctk.CTkScrollbar(master, command=command, width=12, fg_color="transparent",
                            button_color=FIELD_HOVER, button_hover_color=("#C9C9CE", "#48484C"))


def window_bg(win) -> None:
    win.configure(fg_color=BG)


class Choice(ctk.CTkOptionMenu):
    """Menú desplegable con claves internas: el usuario ve textos y el programa trabaja con claves."""

    def __init__(self, master, keys: List[str], labels: Callable[[str], str], value: str,
                 on_change: Optional[Callable[[str], None]] = None, width=220, **kw):
        self.keys = list(keys)
        self._labels = labels
        self._on_change = on_change
        super().__init__(master, values=[labels(k) for k in self.keys], command=self._chosen, width=width, height=36,
                         corner_radius=10, fg_color=FIELD, button_color=FIELD, button_hover_color=FIELD_HOVER,
                         text_color=TEXT, dropdown_fg_color=CARD, dropdown_hover_color=FIELD_HOVER,
                         dropdown_text_color=TEXT, font=font(13), dropdown_font=font(13),
                         dynamic_resizing=False, **kw)
        self.select(value)

    def _chosen(self, text):
        k = self.key()
        if self._on_change:
            self._on_change(k)

    def key(self) -> str:
        labels = [self._labels(k) for k in self.keys]
        text = self.get()
        return self.keys[labels.index(text)] if text in labels else self.keys[0]

    def current(self) -> int:
        return self.keys.index(self.key())

    def select(self, key: str) -> None:
        self.refresh(key)

    def refresh(self, key: Optional[str] = None) -> None:
        key = key if key in self.keys else self.key() if self.get() else self.keys[0]
        values = [self._labels(k) for k in self.keys]
        self.configure(values=values)
        self.set(values[self.keys.index(key)])


# ---------------------------------------------------------------- tablas (ttk.Treeview con los mismos colores)

def style_tree(root, name="DV.Treeview") -> str:
    s = ttk.Style(root)
    try:
        s.theme_use("clam")  # el único tema de ttk que deja cambiar todos los colores
    except tk.TclError:
        pass
    bg, fg, head = mode_color(CARD), mode_color(TEXT), mode_color(FIELD)
    sel = mode_color(ACCENT_SOFT)
    s.configure(name, background=bg, fieldbackground=bg, foreground=fg, rowheight=30, borderwidth=0,
                font=(FONT_FAMILY, 10))
    s.map(name, background=[("selected", sel)], foreground=[("selected", fg)])
    s.configure(f"{name}.Heading", background=head, foreground=mode_color(TEXT_2), relief="flat",
                font=(FONT_FAMILY, 10, "bold"), padding=(6, 6))
    s.map(f"{name}.Heading", background=[("active", mode_color(FIELD_HOVER))])
    s.layout(name, [("Treeview.treearea", {"sticky": "nswe"})])  # sin borde
    return name


def tree_tags(tree: ttk.Treeview) -> None:
    tree.tag_configure("ok", foreground=mode_color(OK))
    tree.tag_configure("bad", foreground=mode_color(BAD))
    tree.tag_configure("work", foreground=mode_color(TEXT), font=(FONT_FAMILY, 10, "bold"))
    tree.tag_configure("odd", background=mode_color(("#FAFAFB", "#222224")))


def menu(master) -> tk.Menu:
    return tk.Menu(master, tearoff=0, bg=mode_color(CARD), fg=mode_color(TEXT), bd=0,
                   activebackground=mode_color(ACCENT_SOFT), activeforeground=mode_color(TEXT),
                   font=(FONT_FAMILY, 10))


def dialog(parent, title_text: str, width=460, height=None) -> ctk.CTkToplevel:
    """Ventana secundaria centrada sobre la principal, con el fondo de la app."""
    win = ctk.CTkToplevel(parent)
    win.title(title_text)
    window_bg(win)
    win.transient(parent)
    try:
        parent.update_idletasks()
        x = parent.winfo_rootx() + (parent.winfo_width() - width) // 2
        y = parent.winfo_rooty() + 60
        win.geometry(f"{width}x{height}+{max(x, 0)}+{max(y, 0)}" if height else f"+{max(x, 0)}+{max(y, 0)}")
    except tk.TclError:
        pass
    win.after(200, win.lift)  # en Windows, CTkToplevel a veces aparece detrás
    win.after(250, win.focus_force)
    return win


def ask_text(parent, title_text: str, prompt: str, initial: str = "") -> Optional[str]:
    """Reemplazo moderno de simpledialog.askstring."""
    win = dialog(parent, title_text, 440)
    result: Dict[str, Optional[str]] = {"v": None}
    body = ctk.CTkFrame(win, fg_color="transparent")
    body.pack(fill="both", expand=True, padx=20, pady=18)
    label(body, prompt, wraplength=400).pack(anchor="w")
    e = entry(body, height=40)
    e.pack(fill="x", pady=(8, 14))
    if initial:
        e.insert(0, initial)

    def ok(_e=None):
        result["v"] = e.get()
        win.destroy()

    row = ctk.CTkFrame(body, fg_color="transparent")
    row.pack(fill="x")
    primary(row, "Aceptar", ok, height=36, size=13, width=110).pack(side="right")
    secondary(row, "Cancelar", win.destroy, width=100).pack(side="right", padx=8)
    e.bind("<Return>", ok)
    win.after(300, e.focus_set)
    win.grab_set()
    parent.wait_window(win)
    return result["v"]
