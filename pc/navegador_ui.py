"""Selector de navegador compartido por la ventana principal y la lista de canciones."""

from tkinter import ttk

import core


def browser_combo(parent, width=34):
    """Selector "Navegador": Automático / Firefox / Edge / Chrome / Brave / Opera / Ninguno. Se guarda al elegir."""
    keys = list(core.BROWSER_CHOICES)
    combo = ttk.Combobox(parent, state="readonly", width=width)

    def refresh():
        combo.configure(values=[core.browser_label(k) for k in keys])
        cur = core.browser_choice()
        combo.current(keys.index(cur))

    def chosen(_e=None):
        cfg = core.load_config()
        cfg["navegador"] = keys[combo.current()]
        core.save_config(cfg)
        refresh()

    combo.configure(postcommand=refresh)
    combo.bind("<<ComboboxSelected>>", chosen)
    combo.refresh = refresh
    refresh()
    return combo


BROWSER_HELP = ("Navegador: de dónde tomar tu sesión de YouTube (u otra red) si pide \"no soy un robot\" o iniciar "
                "sesión. Automático prueba Firefox, Edge, Chrome… y recuerda el que sirvió. Firefox es el que mejor "
                "funciona; con Chrome o Edge a veces hay que cerrarlos antes.")
