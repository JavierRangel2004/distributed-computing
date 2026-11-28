#!/usr/bin/env bash
# ==============================================================================
# Lanzador de video del Campo de Datos ADS: 24 procesos REALES y separados,
# cada uno en su propia ventana de Terminal.app (macOS).
#
#   4 nodos    N1..N4      puertos 6101..6104, malla completa (--peers)
#  16 celulas  Nx-<SVC>-k  una por nodo y servicio (SUM/SUB/MUL/DIV)
#   4 GUI      GUI1..GUI4  Swing, cada una apuntando a su nodo
#
# NO es DemoMain: DemoMain corre los 24 componentes dentro de UN solo proceso
# JVM. Aqui cada componente es una JVM propia con su terminal visible.
#
# Interfaz (exactamente esta, sin flags extra):
#   bash run-ads-terminals.sh                abre los 24 componentes
#   bash run-ads-terminals.sh node N2        SOLO ese nodo, en primer plano
#   bash run-ads-terminals.sh server N3 SUM  SOLO la celula N3-SUM-1
#   bash run-ads-terminals.sh client GUI2    SOLO la GUI GUI2 contra 6102
#
# Los modos de un componente corren en PRIMER PLANO: java conserva la terminal
# (los nodos leen status/peers/cells/dedup por stdin) y, al hacer Ctrl+C, solo
# muere esa JVM; el shell de la ventana sigue vivo con el comando en el
# historial (flecha arriba + Enter) para el reinicio. No hay procesos de
# Java en segundo plano: cada ventana conserva el control de su componente.
#
# Aburrido a proposito: no compila, no instala, no borra historiales, no escribe
# PID, no lanza nada en segundo plano, no hace pkill, y no inventa rutas de
# persistencia (los procesos Java siguen usando data/ads). Solo verifica
# Java 21+, que el JAR exista y que los puertos esten libres ANTES de abrir la
# primera ventana; si algo falla, aborta sin abrir nada.
# ==============================================================================
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$DIR"

JAR="target/distributed-computing-1.0.0-jar-with-dependencies.jar"
HOST="127.0.0.1"
BASE_PORT=6101          # N1 -> 6101, N2 -> 6102, N3 -> 6103, N4 -> 6104
NODE_COUNT=4
SERVICES=(SUM SUB MUL DIV)
GUI_COUNT=4

# Cuadricula de las 4 ventanas de nodo (px). Las ventanas de servidor y GUI
# se abren con el tamano por defecto de Terminal y quedan detras: el lanzador
# no las minimiza porque eso exigiria permisos de Accesibilidad y un clic
# extra de Javier; con las ventanas de nodo al frente, las cuatro nodos
# quedan visibles sin pisarse.
NODE_W=560
NODE_H=380
NODE_DX=568
NODE_DY=413
NODE_Y0=25

JAVA_BIN=""
JAVA_PREFIX=""
JAVA_ARGS=()

die() {
    echo "[ERROR] $*" >&2
    exit 1
}

usage() {
    cat >&2 <<'USO'
Uso:
  bash run-ads-terminals.sh                24 procesos en 24 ventanas de Terminal
  bash run-ads-terminals.sh node N1..N4   un nodo en primer plano (reinicio)
  bash run-ads-terminals.sh server N1..N4 SUM|SUB|MUL|DIV
  bash run-ads-terminals.sh client GUI1..GUI4

Los modos de un componente son de primer plano: Ctrl+C detiene solo esa JVM y
deja el shell abierto; la flecha arriba + Enter repite el reinicio.
USO
}

# --- quoting -----------------------------------------------------------------
# Comilla para el shell (comillas simples; las comillas internas se escapan).
sq() {
    printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"
}

# --- preflight ---------------------------------------------------------------
java_major() {
    local line version
    line="$("$1" -version 2>&1)" || return 1
    line="${line%%$'\n'*}"
    [[ "$line" =~ version[[:space:]]+\"([^\"]+)\" ]] || return 1
    version="${BASH_REMATCH[1]}"
    if [[ "$version" == 1.* ]]; then
        version="${version#1.}"
    fi
    [ -n "$version" ] || return 1
    printf '%s' "${version%%.*}"
}

resolve_java() {
    local candidate major
    for candidate in /opt/homebrew/opt/openjdk/bin/java "$(command -v java 2>/dev/null || true)"; do
        [ -n "$candidate" ] || continue
        [ -x "$candidate" ] || continue
        if major="$(java_major "$candidate")" && [ "$major" -ge 21 ] 2>/dev/null; then
            JAVA_BIN="$candidate"
            echo "[JAVA] $JAVA_BIN (major $major)"
            return 0
        fi
    done
    die "No se encontro un JDK 21+ ejecutable (/opt/homebrew/opt/openjdk/bin/java o 'java' en el PATH). Este lanzador no instala nada."
}

require_jar() {
    [ -f "$JAR" ] || die "No existe $JAR. Compila antes con 'mvn package'; este lanzador no construye."
    if [ -n "$(find src -name '*.java' -newer "$JAR" -print -quit 2>/dev/null)" ]; then
        echo "[AVISO] Hay fuentes .java mas nuevas que el JAR; recompila con 'mvn package' antes de grabar."
    fi
    JAVA_PREFIX="$(sq "$JAVA_BIN") -cp $(sq "$JAR")"
}

port_busy() {
    lsof -nP -iTCP:"$1" -sTCP:LISTEN >/dev/null 2>&1
}

require_free_port() {
    local port="$1" extra="${2:-}"
    if port_busy "$port"; then
        echo "[ERROR] El puerto $port esta ocupado; no se abre ninguna ventana." >&2
        [ -n "$extra" ] && echo "        En uso por: $extra" >&2
        lsof -nP -iTCP:"$port" -sTCP:LISTEN 2>/dev/null | tail -n +2 >&2 || true
        echo "        Cierra el componente anterior (Ctrl+C en su terminal) y repite el lanzador." >&2
        exit 1
    fi
}

# --- topologia ---------------------------------------------------------------
node_index() { printf '%s' "${1#N}"; }
node_port() { printf '%s' "$((BASE_PORT + $1 - 1))"; }
gui_index() { printf '%s' "${1#GUI}"; }

# peers del nodo de indice $1 (1..4) en formato ID@host:port, sin incluirse.
peers_for() {
    local me="$1" m out=""
    for ((m = 1; m <= NODE_COUNT; m++)); do
        [ "$m" -eq "$me" ] && continue
        if [ -n "$out" ]; then out="$out,"; fi
        out="$out N${m}@${HOST}:$(node_port "$m")"
    done
    printf '%s' "${out// /}"
}

service_slot() {
    local svc="$1" k
    for ((k = 0; k < ${#SERVICES[@]}; k++)); do
        if [ "${SERVICES[$k]}" = "$svc" ]; then
            printf '%s' "$((k + 1))"
            return 0
        fi
    done
    return 1
}

# --- argumentos java (JAVA_ARGS) y cadena de comando --------------------------
set_args() { JAVA_ARGS=("$@"); }

node_args() { set_args --id "$1" --port "$(node_port "$2")" --peers "$(peers_for "$2")"; }
server_args() { set_args --id "$1-$2-$(service_slot "$2")" --service "$2" --host "$HOST" --port "$(node_port "$3")"; }
client_args() { set_args --id "$1" --host "$HOST" --port "$(node_port "$2")"; }

# Línea de comando tal como la teclea el shell de la ventana de Terminal.
window_cmd() {
    local class="$1" out="" a
    for a in "${JAVA_ARGS[@]}"; do
        out="$out $(sq "$a")"
    done
    printf 'cd %s && %s %s%s' "$(sq "$DIR")" "$JAVA_PREFIX" "$class" "$out"
}

# --- ventanas ----------------------------------------------------------------
# open_window TITLE CMD [X Y W H] -> imprime el id de ventana de Terminal.
# El comando viaja como argumento de osascript (no se interpola en el source
# AppleScript), asi que espacios y comillas del path no se rompen.
open_window() {
    local title="$1" cmd="$2" x="${3:--1}" y="${4:--1}" w="${5:-0}" h="${6:-0}" wid
    if ! wid="$(osascript - "$title" "clear; $cmd" "$x" "$y" "$w" "$h" <<'APPLESCRIPT'
on run argv
    set theTitle to item 1 of argv
    set theCommand to item 2 of argv
    set bx to (item 3 of argv) as integer
    tell application "Terminal"
        set theTab to do script theCommand
        set theWindow to first window whose selected tab is theTab
        set custom title of theWindow to theTitle
        if bx >= 0 then
            set topEdge to (item 4 of argv) as integer
            set bounds of theWindow to {bx, topEdge, bx + ((item 5 of argv) as integer), topEdge + ((item 6 of argv) as integer)}
        end if
        return id of theWindow as string
    end tell
end run
APPLESCRIPT
)"; then
        echo "[ERROR] Terminal.app no pudo abrir la ventana «${title}»." >&2
        echo "        Cierra a mano las ventanas ya abiertas y revisa los permisos de Automatizacion de macOS." >&2
        exit 1
    fi
    case "$wid" in
        ''|*[!0-9]*) die "Terminal.app devolvio un id de ventana invalido ($wid) para «${title}»." ;;
    esac
    printf '%s' "$wid"
}

# Trae al frente, dentro de Terminal, solo esas ventanas (las de nodo).
bring_to_front() {
    local n=1 arg lines="" rc=0
    for arg in "$@"; do
        lines="$lines        set index of window id $arg to $n"$'\n'
        n=$((n + 1))
    done
    osascript <<APPLESCRIPT >/dev/null || rc=$?
tell application "Terminal"
${lines}    activate
end tell
APPLESCRIPT
    if [ "$rc" -ne 0 ]; then
        echo "[AVISO] No se pudieron ordenar al frente las ventanas de nodo; el clúster ya está corriendo." >&2
    fi
}

# --- modo completo -----------------------------------------------------------
launch_all() {
    local n svc gui opened
    local -a node_windows=()

    echo "=================================================================="
    echo "    CAMPO DE DATOS ADS — 24 PROCESOS, 24 TERMINALES"
    echo "    $NODE_COUNT nodos + $((NODE_COUNT * ${#SERVICES[@]})) celulas + $GUI_COUNT GUI"
    echo "=================================================================="

    # 1) nodos primero: la malla se forma antes de que exista ninguna celula
    for ((n = 1; n <= NODE_COUNT; n++)); do
        node_args "N${n}" "$n"
        node_windows+=("$(open_window \
            "ADS · NODO N${n} · $(node_port "$n")" \
            "$(window_cmd mx.edu.up.computing.ads.NodeMain)" \
            "$(( (n - 1) % 2 * NODE_DX ))" "$(( NODE_Y0 + (n - 1) / 2 * NODE_DY ))" "$NODE_W" "$NODE_H")")
        echo "[$n/$NODE_COUNT] Nodo N${n} — puerto $(node_port "$n") — peers $(peers_for "$n")"
        sleep 0.6
    done

    sleep 1

    # 2) celulas: SUM, SUB, MUL y DIV por nodo
    opened=$NODE_COUNT
    for ((n = 1; n <= NODE_COUNT; n++)); do
        for svc in "${SERVICES[@]}"; do
            server_args "N${n}" "$svc" "$n"
            open_window \
                "ADS · SERVIDOR N${n}-${svc}-$(service_slot "$svc")" \
                "$(window_cmd mx.edu.up.computing.ads.ServerMain)" >/dev/null
            opened=$((opened + 1))
            echo "[$opened/24] Celula N${n}-${svc}-$(service_slot "$svc")"
            sleep 0.3
        done
    done

    # 3) GUI: una por nodo, autoconexion al arrancar
    for ((n = 1; n <= GUI_COUNT; n++)); do
        gui="GUI${n}"
        client_args "$gui" "$n"
        open_window \
            "ADS · CLIENTE ${gui} · $(node_port "$n")" \
            "$(window_cmd mx.edu.up.computing.ads.ClientMain)" >/dev/null
        opened=$((opened + 1))
        echo "[$opened/24] GUI ${gui} — contra 127.0.0.1:$(node_port "$n")"
        sleep 0.5
    done

    bring_to_front "${node_windows[@]}"

    echo ""
    for ((n = 1; n <= NODE_COUNT; n++)); do
        port_busy "$(node_port "$n")" || die "N${n} no escucha en $(node_port "$n"); revisa su ventana."
    done
    echo "[OK] 24 ventanas abiertas; nodos escuchando en 6101..6104."
    echo "     Comprueba las 4 GUI conectadas y status en cada nodo antes de grabar."
    echo "     Las 4 ventanas de nodo quedaron en cuadricula y al frente; las de"
    echo "     servidor y GUI quedan detras (Cmd+grave rota entre ventanas de Terminal)."
    echo "     Mientras un nodo corre, escribe en su ventana: status, peers, cells o dedup."
    echo "     Ctrl+C detiene solo el proceso de esa ventana; el shell queda abierto."
    echo "     Reinicio de un componente, en esa misma ventana:"
    echo "         bash run-ads-terminals.sh node N2"
    echo "         bash run-ads-terminals.sh server N3 SUM"
    echo "         bash run-ads-terminals.sh client GUI2"
}

# --- modo de un componente (primer plano) ------------------------------------
run_foreground() {
    local kind="$1" main="$2" svc="${3:-}" n
    case "$kind" in
        node)
            n="$(node_index "$main")"
            echo "[ADS] NODO $main en primer plano — puerto $(node_port "$n") — peers $(peers_for "$n")"
            echo "[ADS] Comandos: status, peers, cells, dedup, quit | Ctrl+C detiene solo este proceso."
            node_args "$main" "$n"
            "$JAVA_BIN" -cp "$JAR" mx.edu.up.computing.ads.NodeMain "${JAVA_ARGS[@]}"
            ;;
        server)
            n="$(node_index "$main")"
            echo "[ADS] SERVIDOR ${main}-${svc}-$(service_slot "$svc") en primer plano — nodo ${main}:$(node_port "$n")"
            server_args "$main" "$svc" "$n"
            "$JAVA_BIN" -cp "$JAR" mx.edu.up.computing.ads.ServerMain "${JAVA_ARGS[@]}"
            ;;
        client)
            n="$(gui_index "$main")"
            echo "[ADS] CLIENTE $main en primer plano — 127.0.0.1:$(node_port "$n")"
            client_args "$main" "$n"
            "$JAVA_BIN" -cp "$JAR" mx.edu.up.computing.ads.ClientMain "${JAVA_ARGS[@]}"
            ;;
    esac
}

# --- main --------------------------------------------------------------------
case "${1:-}" in
    -h|--help)
        usage
        exit 0
        ;;
esac

resolve_java
require_jar

if [ "$#" -eq 0 ]; then
    for ((n = BASE_PORT; n < BASE_PORT + NODE_COUNT; n++)); do
        require_free_port "$n"
    done
    launch_all
    exit 0
fi

case "$1" in
    node)
        [ "$#" -eq 2 ] || { usage; exit 2; }
        main="$(printf '%s' "$2" | tr '[:lower:]' '[:upper:]')"
        [[ "$main" =~ ^N[1-$NODE_COUNT]$ ]] || { echo "[ERROR] Nodo invalido: $2 (usa N1..N$NODE_COUNT)." >&2; exit 2; }
        require_free_port "$(node_port "$(node_index "$main")")" "nodo $main"
        run_foreground node "$main"
        ;;
    server)
        [ "$#" -eq 3 ] || { usage; exit 2; }
        main="$(printf '%s' "$2" | tr '[:lower:]' '[:upper:]')"
        svc="$(printf '%s' "$3" | tr '[:lower:]' '[:upper:]')"
        [[ "$main" =~ ^N[1-$NODE_COUNT]$ ]] || { echo "[ERROR] Nodo invalido: $2 (usa N1..N$NODE_COUNT)." >&2; exit 2; }
        service_slot "$svc" >/dev/null || { echo "[ERROR] Servicio invalido: $3 (usa ${SERVICES[*]})." >&2; exit 2; }
        run_foreground server "$main" "$svc"
        ;;
    client)
        [ "$#" -eq 2 ] || { usage; exit 2; }
        main="$(printf '%s' "$2" | tr '[:lower:]' '[:upper:]')"
        [[ "$main" =~ ^GUI[1-$GUI_COUNT]$ ]] || { echo "[ERROR] GUI invalida: $2 (usa GUI1..GUI$GUI_COUNT)." >&2; exit 2; }
        run_foreground client "$main"
        ;;
    *)
        usage
        exit 2
        ;;
esac