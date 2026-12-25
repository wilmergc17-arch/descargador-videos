# -*- mode: python ; coding: utf-8 -*-
# Dos programas en la misma carpeta (comparten _internal):
#   DescargarVideo.exe         la ventana normal
#   DescargarVideo-Claude.exe  la conexión con Claude (servidor MCP por consola; lo abre Claude Desktop)

from PyInstaller.utils.hooks import collect_data_files

a = Analysis(['app.py'], datas=collect_data_files('customtkinter'),
             hiddenimports=['openpyxl', 'lista', 'claude_mcp', 'musica', 'navegador_ui', 'tema', 'customtkinter'])
b = Analysis(['claude_mcp.py'], hiddenimports=['openpyxl'], excludes=['tkinter'])

pyz_a = PYZ(a.pure)
pyz_b = PYZ(b.pure)

exe_a = EXE(pyz_a, a.scripts, [], exclude_binaries=True, name='DescargarVideo',
            console=False, icon='icono.ico', upx=False)
exe_b = EXE(pyz_b, b.scripts, [], exclude_binaries=True, name='DescargarVideo-Claude',
            console=True, icon='icono.ico', upx=False)

coll = COLLECT(exe_a, a.binaries, a.datas,
               exe_b, b.binaries, b.datas,
               strip=False, upx=False, name='DescargarVideo')
