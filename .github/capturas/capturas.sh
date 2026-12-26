#!/bin/bash
# Abre la app en el emulador y saca capturas de cada pestaña en modo claro y oscuro.
set -x
PKG=com.wilmer.descargador
OUT=capturas
mkdir -p $OUT
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb install -r -g app/build/outputs/apk/debug/app-debug.apk || exit 1
adb push .github/capturas/lista.json /data/local/tmp/lista.json
adb shell chmod 644 /data/local/tmp/lista.json
adb shell run-as $PKG sh -c "'mkdir -p files && cp /data/local/tmp/lista.json files/lista.json'"
adb shell run-as $PKG ls -la files

shot() { sleep "${2:-4}"; adb exec-out screencap -p > "$OUT/$1.png"; }
tap() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1
  local xy
  xy=$(python3 - "$1" <<'PY'
import re, sys
xml = open('/tmp/ui.xml', encoding='utf-8').read()
for m in re.finditer(r'<node [^>]*>', xml):
    n = m.group(0)
    t = re.search(r' text="([^"]*)"', n)
    d = re.search(r' content-desc="([^"]*)"', n)
    if (t and t.group(1) == sys.argv[1]) or (d and d.group(1) == sys.argv[1]):
        b = list(map(int, re.findall(r'\d+', re.search(r'bounds="([^"]*)"', n).group(1))))
        print((b[0] + b[2]) // 2, (b[1] + b[3]) // 2)
        break
PY
)
  [ -n "$xy" ] && adb shell input tap $xy
}

for mode in no yes; do
  adb shell cmd uimode night $mode
  adb shell am force-stop $PKG
  adb shell am start -n $PKG/.MainActivity
  shot "1-descargar-$mode" 8
  tap "Lista"; shot "2-lista-$mode"
  tap "Clásicos de los 80"; shot "3-renombrar-$mode" 2
  tap "Cancelar"; sleep 1
  tap "Canción que no existe xyz"; shot "4-cancion-$mode" 3
  tap "Cerrar"; sleep 1
  tap "Ajustes"; shot "5-ajustes-$mode"
  adb shell input swipe 540 1800 540 600 300; shot "5b-ajustes-abajo-$mode" 2
done

# Navegador con el botón flotante y la hoja de formatos.
adb shell cmd uimode night no
adb shell am force-stop $PKG
adb shell am start -n $PKG/.MainActivity
sleep 6
tap "Enlace o nombre de una canción"
adb shell input text "https://www.w3schools.com/html/html5_video.asp"
adb shell input keyevent KEYCODE_ESCAPE
tap "Buscar video en cualquier página"
shot "8-navegador" 15
adb shell input swipe 540 1500 540 1000 300
shot "8b-boton-sobre-video" 3
tap "Más opciones"; shot "8c-menu" 2
adb shell input keyevent KEYCODE_BACK; sleep 1
tap "Descargar de esta página"
shot "9-formatos-cargando" 2
shot "9b-formatos" 40

# Búsqueda real de una canción por nombre (motor yt-dlp dentro del teléfono).
adb shell cmd uimode night no
adb shell am force-stop $PKG
adb shell am start -n $PKG/.MainActivity
sleep 6
tap "Enlace o nombre de una canción"
adb shell input text "Shakira%sWaka%sWaka"
adb shell input keyevent KEYCODE_ESCAPE
tap "MP3"
tap "Descargar"
for i in 1 2 3 4 5 6 7 8 9 10 11 12; do
  sleep 10
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb shell cat /sdcard/ui.xml | grep -q "Resultados para\|No se pudo buscar\|Sin resultados" && break
done
shot "6-busqueda" 1

# Lista: buscar las pendientes de verdad.
tap "Lista"; sleep 2
tap "Buscar"
sleep 60
shot "7-lista-buscada" 1

adb logcat -d -b crash > $OUT/crash.txt
adb logcat -d | grep -iE "descargador|AndroidRuntime|youtubedl" | tail -200 > $OUT/logcat.txt
ls -la $OUT
