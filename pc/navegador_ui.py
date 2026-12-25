"""Selector de navegador compartido por las secciones Descargar, Lista y Ajustes."""

import core
import tema

_all = []  # todos los selectores abiertos, para que muestren lo mismo


def browser_choice(master, width=260):
    """Selector "Navegador": Automático / Firefox / Edge / Chrome / Brave / Opera / Ninguno. Se guarda al elegir."""

    def chosen(key):
        cfg = core.load_config()
        cfg["navegador"] = key
        core.save_config(cfg)
        refresh_all()

    combo = tema.Choice(master, list(core.BROWSER_CHOICES), core.browser_label, core.browser_choice(), chosen,
                        width=width)
    _all.append(combo)
    combo.bind("<Destroy>", lambda e: combo in _all and _all.remove(combo), add="+")
    return combo


def refresh_all():
    """Vuelve a leer la configuración (por ejemplo, después de que el modo automático encontró un navegador)."""
    for c in list(_all):
        try:
            c.refresh(core.browser_choice())
        except Exception:
            _all.remove(c)


BROWSER_HELP = ("De dónde tomar tu sesión de YouTube (u otra red) si pide \"no soy un robot\" o iniciar sesión. "
                "Automático prueba Firefox, Edge, Chrome… y recuerda el que sirvió. Firefox es el que mejor funciona: "
                "entra a YouTube con tu cuenta en Firefox y elígelo aquí.")
