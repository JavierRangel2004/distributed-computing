#!/usr/bin/env bash
# ==============================================================================
# Lanzador del proyecto final (ADSOA): foliado, microservicios, autorrecuperación
# y gestor de microservicios sobre el Campo de Datos del parcial 2 (macOS).
#
#   bash run-adsoa.sh build   compila (mvn package) y genera los .jar de servicios
#   bash run-adsoa.sh up      abre la demo: 4 nodos, 8 células madre, 4 GUI y el gestor
#   bash run-adsoa.sh demo    abre la ventana del guion y corre demo-adsoa.sh (los 5 bloques)
#   bash run-adsoa.sh down    detiene SOLO los procesos de esta demo y cierra sus ventanas
#   bash run-adsoa.sh status  procesos vivos y puertos de la demo
#
# Cada componente es una JVM propia en su propia ventana de Terminal.app.
# Las células arrancan VACÍAS (células madre): sus servicios se instalan desde el
# gestor. Cada célula vive en runtime/cells/<nombre>/ con su ejecutable
# (celula.jar), su cell.json, su carpeta servicios/, sus datos y su bitácora.
# Los clones de la autorrecuperación abren su propia ventana (ADSOA_CLONE_TERMINAL=1).
#
# Puertos: nodos 6101–6104; control local de la demo 7201–7204 (GUI) y 7300 (gestor).
# ==============================================================================
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$DIR"

JAR="target/distributed-computing-1.0.0-jar-with-dependencies.jar"
HOST="127.0.0.1"
BASE_PORT=6101
NODE_COUNT=4
CELLS_PER_NODE=2
GUI_COUNT=4
MIN_ACKS="${ADSOA_MIN:-3}"
RUNTIME="$DIR/runtime"
REPO="$RUNTIME/servicios-repo"

die() { echo "[ERROR] $*" >&2; exit 1; }
sq() { printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"; }

resolve_java() {
    for candidate in /opt/homebrew/opt/openjdk/bin/java "$(command -v java 2>/dev/null || true)"; do
        [ -n "$candidate" ] && [ -x "$candidate" ] || continue
        if "$candidate" -version >/dev/null 2>&1; then JAVA_BIN="$candidate"; return 0; fi
    done
    die "No se encontró Java 21+ (brew install openjdk)."
}

node_port() { printf '%s' "$((BASE_PORT + $1 - 1))"; }
peers_for() {
    local me="$1" m out=""
    for ((m = 1; m <= NODE_COUNT; m++)); do
        [ "$m" -eq "$me" ] && continue
        [ -n "$out" ] && out="$out,"
        out="${out}N${m}@${HOST}:$(node_port "$m")"
    done
    printf '%s' "$out"
}

port_busy() { lsof -nP -iTCP:"$1" -sTCP:LISTEN >/dev/null 2>&1; }

open_window() {
    local title="$1" cmd="$2" x="${3:--1}" y="${4:--1}" w="${5:-0}" h="${6:-0}" font="${7:-0}"
    osascript - "$title" "clear; $cmd" "$x" "$y" "$w" "$h" "$font" >/dev/null <<'APPLESCRIPT'
on run argv
    set theTitle to item 1 of argv
    set theCommand to item 2 of argv
    set bx to (item 3 of argv) as integer
    set fs to (item 7 of argv) as integer
    tell application "Terminal"
        set theTab to do script theCommand
        set theWindow to first window whose selected tab is theTab
        set custom title of theWindow to theTitle
        if fs > 0 then set font size of theTab to fs
        if bx >= 0 then
            set topEdge to (item 4 of argv) as integer
            set bounds of theWindow to {bx, topEdge, bx + ((item 5 of argv) as integer), topEdge + ((item 6 of argv) as integer)}
        end if
    end tell
end run
APPLESCRIPT
}

cmd_build() {
    resolve_java
    export JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$JAVA_BIN")")")"
    mvn -q -B -DskipTests package
    mkdir -p "$REPO"
    "$JAVA_BIN" -cp "$JAR" mx.edu.up.computing.adsoa.ServiceJarBuilder --src servicios/src --out "$REPO"
    ls -l "$REPO"
}

prepare_cell() {
    local name="$1" node="$2" port="$3" home="$RUNTIME/cells/$1"
    rm -rf "$home"
    mkdir -p "$home/servicios" "$home/data" "$home/logs"
    cp "$JAR" "$home/celula.jar"
    cat > "$home/cell.json" <<EOF
{
  "id": "$name",
  "nodeId": "$node",
  "nodeHost": "$HOST",
  "nodePort": $port,
  "minVivas": $MIN_ACKS,
  "servicios": {}
}
EOF
}

cmd_up() {
    resolve_java
    [ -f "$JAR" ] || die "Falta $JAR: corre primero 'bash run-adsoa.sh build'."
    [ -f "$REPO/SUM.jar" ] || die "Faltan los .jar de servicios en $REPO: corre 'bash run-adsoa.sh build'."
    if [ -n "${ADSOA_RETRY_MS:-}" ] && ! [[ "$ADSOA_RETRY_MS" =~ ^[0-9]+$ ]]; then
        die "ADSOA_RETRY_MS debe ser un número de milisegundos."
    fi
    local p
    for p in 6101 6102 6103 6104 7201 7202 7203 7204 7300; do
        port_busy "$p" && die "El puerto $p está ocupado; no se abre nada (bash run-adsoa.sh down)."
    done
    rm -rf "$RUNTIME/cells" "$DIR/data/adsoa"
    mkdir -p "$RUNTIME/cells"
    local J; J="$(sq "$JAVA_BIN")"
    local CD; CD="cd $(sq "$DIR")"

    # Distribución para grabar en una pantalla de 1512×982 puntos, dentro de la franja
    # y=30..895 (el video recorta barra de menú y Dock): arriba el gestor (izquierda) y
    # GUI1 (derecha); abajo el guion con letra grande (izquierda) y las 8 células con
    # letra chica (derecha, 2 filas); la tercera fila de la derecha es para los clones.
    # Los nodos y las terminales que lanzan las ventanas Swing quedan detrás del guion.
    # Fondo oscuro propio detrás de todo: tapa el escritorio dentro de la franja grabada.
    open_window "ADSOA Fondo" "printf '\\033[?25l'; clear; exec sleep 86400" 0 30 1512 865
    echo "[ADSOA] Nodos del Campo de Datos"
    local n
    for ((n = 1; n <= NODE_COUNT; n++)); do
        open_window "ADSOA Nodo N$n :$(node_port "$n")" \
            "$CD && $J -cp $(sq "$JAR") mx.edu.up.computing.ads.NodeMain --id N$n --port $(node_port "$n") --peers $(peers_for "$n")" \
            $(( (n - 1) * 20 )) $(( 480 + (n - 1) * 20 )) 600 400
    done
    sleep 2

    echo "[ADSOA] GUI de operaciones (foliado) y gestor"
    local g
    for g in 2 3 4 1; do
        open_window "ADSOA GUI$g (lanzador)" \
            "$CD && $J -Dadsoa.bounds=756,30,756,400 -Dadsoa.ontop=$([ "$g" = 1 ] && echo true || echo false) -cp $(sq "$JAR") mx.edu.up.computing.adsoa.OperatorMain --name GUI$g --node-host $HOST --node-port $(node_port "$g") --min $MIN_ACKS ${ADSOA_RETRY_MS:+--retry-ms $ADSOA_RETRY_MS} --control-port $((7200 + g))" \
            100 500 500 300
        sleep 1
    done
    open_window "ADSOA Gestor (lanzador)" \
        "$CD && $J -Dadsoa.bounds=0,30,756,430 -Dadsoa.ontop=true -cp $(sq "$JAR") mx.edu.up.computing.adsoa.ManagerMain --node-host $HOST --node-port 6101 --repo $(sq "$REPO") --control-port 7300" \
        100 500 500 300

    echo "[ADSOA] Células madre (vacías)"
    # Las 4 GUI comparten el recuadro de arriba a la derecha (el guion pasa al frente la
    # que se nombra con el comando 'front'); las 8 células van abajo a la derecha con letra
    # legible, y cada clon abre su ventana en la fila de abajo (ADSOA_CLONE_SLOTS): primero
    # sobre N3-C1 y N4-C1 (las que derriba el guion) y después sobre N3-C2 y N4-C2, que siguen
    # vivas pero ya no se comentan en la demo; el quinto clon queda escalonado sobre el primero.
    local slots="756,662,189,232;1134,662,189,232;945,662,189,232;1323,662,189,232;756,690,189,204"
    local c i=0
    for ((n = 1; n <= NODE_COUNT; n++)); do
        for ((c = 1; c <= CELLS_PER_NODE; c++)); do
            local name="N$n-C$c"
            prepare_cell "$name" "N$n" "$(node_port "$n")"
            local home="$RUNTIME/cells/$name"
            # exec conserva la JVM como proceso de la ventana; tee solo duplica su salida.
            open_window "ADSOA Célula $name" \
                "$CD && ADSOA_CLONE_TERMINAL=1 ADSOA_CLONE_SLOTS='$slots' ADSOA_CLONE_FONT=11 exec $J -cp $(sq "$home/celula.jar") mx.edu.up.computing.adsoa.CellMain --home $(sq "$home") > >(tee -a $(sq "$home/logs/celula.log")) 2>&1" \
                $(( 756 + (i % 4) * 189 )) $(( 430 + (i / 4) * 232 )) 189 232 11
            i=$((i + 1))
        done
    done
    osascript -e 'tell application "Terminal" to activate' >/dev/null 2>&1 || true
    echo "[ADSOA] Listo. Gestor → 'Consultar topología' y luego dar de alta servicios."
    echo "        Demo guiada: bash run-adsoa.sh demo (los clones abren su ventana en la fila de abajo a la derecha)"
}

cmd_demo() {
    mkdir -p "$RUNTIME"
    open_window "ADSOA Guion de la demo" "cd $(sq "$DIR") && ADSOA_PAUSE=${ADSOA_PAUSE:-4} bash demo-adsoa.sh 2>&1 | tee runtime/guion.log" 0 460 756 435 16
    osascript -e 'tell application "Terminal" to activate' >/dev/null 2>&1 || true
}

own_pids() {
    {
        pgrep -f "mx.edu.up.computing.adsoa.(CellMain|OperatorMain|ManagerMain)" || true
        pgrep -f "mx.edu.up.computing.ads.NodeMain --id N[1-4] --port 610[1-4]" || true
    } | sort -u
}

cmd_down() {
    local pids; pids="$(own_pids)"
    if [ -n "$pids" ]; then
        echo "[ADSOA] Deteniendo: $(echo "$pids" | tr '\n' ' ')"
        # shellcheck disable=SC2086
        kill $pids 2>/dev/null || true
        sleep 2
        pids="$(own_pids)"
        # shellcheck disable=SC2086
        [ -n "$pids" ] && kill -9 $pids 2>/dev/null || true
    fi
    osascript <<'APPLESCRIPT' >/dev/null 2>&1 || true
tell application "Terminal"
    repeat with w in (every window)
        try
            if (custom title of w starts with "ADSOA") or (name of w contains "CLON") then close w saving no
        end try
    end repeat
end tell
APPLESCRIPT
    echo "[ADSOA] Demo detenida."
}


cmd_status() {
    echo "Procesos de la demo:"; own_pids | while read -r p; do ps -o pid=,command= -p "$p" | cut -c1-160; done
    echo "Puertos:"; for p in 6101 6102 6103 6104 7201 7202 7203 7204 7300; do port_busy "$p" && echo "  $p ocupado" || echo "  $p libre"; done
}

case "${1:-}" in
    build) cmd_build ;;
    up) cmd_up ;;
    demo) cmd_demo ;;
    down) cmd_down ;;
    status) cmd_status ;;
    *) sed -n 2,18p "$0"; exit 2 ;;
esac
