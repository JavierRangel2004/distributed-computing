#!/usr/bin/env bash
# ==============================================================================
# Guion automático de la demo grabada del proyecto final (ADSOA).
# Requiere la demo abierta con 'bash run-adsoa.sh up'. Maneja las ventanas por
# sus puertos de control locales (7201–7204 GUI, 7300 gestor): no mueve ratón ni
# teclado. Las caídas de células son reales (kill -9 al proceso de la célula).
#
#   bash demo-adsoa.sh            corre los 5 bloques que pide el profesor
#   bash demo-adsoa.sh <n>        corre solo el bloque n (1..5)
# ==============================================================================
set -uo pipefail
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$DIR"
CELLS="$DIR/runtime/cells"
JCMD=/opt/homebrew/opt/openjdk/bin/jcmd
PAUSE="${ADSOA_PAUSE:-4}"
ctl() { printf '%s\n' "$2" | nc -w 3 127.0.0.1 "$1" | head -1 | sed -E 's/([0-9a-f]{12})[0-9a-f-]{20,}/\1…/g'; }
gui() { echo "  GUI$1 ⟵ $2  →  $(ctl $((7200 + $1)) "$2")"; }
mgr() { echo "  GESTOR ⟵ $1  →  $(ctl 7300 "$1")"; }
banner() { echo; echo "════════════════════════════════════════════════════════════"; echo "  $*"; echo "════════════════════════════════════════════════════════════"; }
# ADSOA_PAUSE escala TODAS las pausas (4 = ritmo base; 8 = el doble de tiempo en pantalla).
pause() { sleep "$(awk -v s="${1:-4}" -v p="$PAUSE" 'BEGIN { printf "%.1f", s * p / 4 }')"; }
kill_cell() {
    local pid; pid="$(cat "$CELLS/$1/celula.pid" 2>/dev/null || true)"
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
        kill -9 "$pid"; echo "  ✖ Célula $1 (PID $pid) derribada con kill -9"
    else
        echo "  (célula $1 ya no estaba viva)"
    fi
}

bloque1() {
    banner "1/5 · Gestor: topología y alta de servicios en células madre"
    mgr "ping"; pause 3
    mgr "install SUM N1-SUM,N2-SUM,N3-SUM,N4-SUM"; pause 2
    mgr "install SUB N1-SUB,N2-SUB,N3-SUB,N4-SUB"; pause 2
    mgr "install MUL N1-MUL,N2-MUL,N3-MUL,N4-MUL"; pause 2
    mgr "install DIV N1-DIV,N2-DIV,N3-DIV,N4-DIV"; pause 3
    mgr "ping"; pause "$PAUSE"
    banner "1/5 · Nodos comunicando: operaciones con foliado (huella, evento, acuses)"
    gui 1 "op SUM 10 5"; pause 2
    gui 2 "op MUL 6 7"; pause 2
    gui 3 "op SUB 20 8"; pause 2
    gui 4 "op DIV 9 3"; pause 2
    gui 4 "op DIV 1 0"; pause 2
    gui 1 "burst SUM 5"; pause 6
    for g in 1 2 3 4; do gui "$g" "status"; done
    pause "$PAUSE"
}

bloque2() {
    banner "2/5 · Microservicios en disco: carga dinámica y nada en memoria"
    echo "  Carpeta de la célula N1-SUM:"; (cd "$CELLS/N1-SUM" && find . -maxdepth 2 -not -path './data/*' | sort | sed 's/^/    /')
    echo "  cell.json:"; sed 's/^/    /' "$CELLS/N1-SUM/cell.json"; echo
    local pid; pid="$(cat "$CELLS/N1-SUM/celula.pid")"
    "$JCMD" "$pid" GC.run >/dev/null 2>&1 || true
    echo "  ¿Hay clases servicio.* cargadas en la JVM de N1-SUM (PID $pid)? (jcmd VM.class_hierarchy)"
    echo "    en reposo: $("$JCMD" "$pid" VM.class_hierarchy 2>/dev/null | grep -c 'servicio\.' || true)"
    gui 1 "op SUM 2 3"; pause 2
    echo "    justo después de una suma (cargador recién cerrado, aún sin recolectar): $("$JCMD" "$pid" VM.class_hierarchy 2>/dev/null | grep -c 'servicio\.' || true)"
    "$JCMD" "$pid" GC.run >/dev/null 2>&1 || echo "    (jcmd GC.run falló)"
    local after; after="$("$JCMD" "$pid" VM.class_hierarchy 2>/dev/null)" || after="ERROR"
    if [ "$after" = "ERROR" ]; then
        echo "    tras el recolector de basura: jcmd no respondió (sin evidencia)"
    else
        local n; n="$(printf '%s\n' "$after" | grep -c 'servicio\.' || true)"
        echo "    tras el recolector de basura: $n$([ "$n" = 0 ] && echo '  → la clase se descargó')"
    fi
    echo "  Bitácora de la célula N1-SUM: CARGA → EJECUTA → DESCARGA en cada solicitud."
    pause "$PAUSE"
}

bloque3() {
    banner "3/5 · Células caídas hasta el mínimo (3 por servicio): el sistema sigue"
    kill_cell N2-SUM; pause 6
    mgr "ping"
    gui 1 "op SUM 100 1"; pause 2
    gui 2 "op DIV 50 5"; pause 4
    gui 1 "status"; gui 2 "status"
    pause "$PAUSE"
}

bloque4() {
    banner "4/5 · Autorrecuperación gradual sin cáncer"
    echo "  SUM baja de 3 a 2 vivas: las sobrevivientes esperan un retraso"
    echo "  sembrado por su huella; reclama la de huella menor y se clona UNA."
    kill_cell N3-SUM; pause 1
    gui 1 "op SUM 7 7"; pause 18
    mgr "ping"; gui 1 "status"
    pause 4
    echo "  Caen dos células de SUM a la vez: se recuperan una por una, justo hasta 3."
    kill_cell N4-SUM; kill_cell N1-SUM; pause 30
    mgr "ping"
    gui 3 "op SUM 1 1"; pause 4; gui 3 "status"
    pause "$PAUSE"
}

bloque5() {
    banner "5/5 · Gestor: modificar, desactivar y dar de baja servicios en vivo"
    mgr "disable SUB N1-SUB"; pause 2
    mgr "ping"; gui 1 "op SUB 9 4"; pause 4
    mgr "enable SUB N1-SUB"; pause 2
    mgr "install MUL N1-SUB"; pause 2
    mgr "remove MUL N1-SUB"; pause 2
    mgr "ping"; pause "$PAUSE"
    banner "Fin de la demo"
}

case "${1:-all}" in
    1) bloque1 ;; 2) bloque2 ;; 3) bloque3 ;; 4) bloque4 ;; 5) bloque5 ;;
    all) bloque1; bloque2; bloque3; bloque4; bloque5 ;;
    *) sed -n 2,10p "$0"; exit 2 ;;
esac
