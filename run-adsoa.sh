#!/usr/bin/env bash
# ==============================================================================
# Lanzador del proyecto final (ADSOA): foliado, microservicios, autorrecuperación
# y gestor de microservicios sobre el Campo de Datos del parcial 2 (macOS).
#
#   bash run-adsoa.sh build   compila (mvn package) y genera los .jar de servicios
#   bash run-adsoa.sh up      abre nodos, una GUI y cuatro células madre por nodo
#   bash run-adsoa.sh demo    abre la ventana del guion y corre demo-adsoa.sh (los 5 bloques)
#   bash run-adsoa.sh down    detiene SOLO los procesos de esta demo y cierra sus ventanas
#   bash run-adsoa.sh status  procesos vivos y puertos de la demo
#   bash run-adsoa.sh add-node <N>          incorpora el nodo N a la malla viva
#   bash run-adsoa.sh add-cell <nombre> <N> incorpora una célula madre vacía
#   bash run-adsoa.sh stop-cell <nombre>    detiene su JVM con SIGTERM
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
NODE_COUNT="${ADSOA_NODES:-4}"
read -r -a SERVICES <<< "${ADSOA_SERVICES:-SUM SUB MUL DIV}"
GUI_COUNT="$NODE_COUNT"
MIN_ACKS="${ADSOA_MIN:-3}"
RUNTIME="$DIR/runtime"
REPO="$RUNTIME/servicios-repo"

die() { echo "[ERROR] $*" >&2; exit 1; }
sq() { printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"; }
[[ "$NODE_COUNT" =~ ^[1-9][0-9]*$ ]] && [ "$NODE_COUNT" -le 99 ] || die "ADSOA_NODES debe estar entre 1 y 99: GUI100 usaría 7300, reservado para el gestor."
[ "${#SERVICES[@]}" -gt 0 ] || die "ADSOA_SERVICES no puede estar vacío."
for service in "${SERVICES[@]}"; do
    case "$service" in SUM|SUB|MUL|DIV) ;; *) die "Servicio desconocido: $service." ;; esac
done

valid_node() { [[ "$1" =~ ^[1-9][0-9]*$ ]] && [ "$1" -le 1000 ] || die "El nodo debe ser un número entre 1 y 1000."; }
valid_cell() { [[ "$1" =~ ^[A-Za-z0-9][A-Za-z0-9_-]*$ ]] || die "Nombre de célula inválido: $1."; }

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

# Registro del lanzador, no coordinador del Campo de Datos: solo descubre endpoints locales.
start_node() {
    local n="$1" peers="$2" port; port="$(node_port "$n")"
    mkdir -p "$RUNTIME/nodes"
    open_window "ADSOA Nodo N$n :$port" \
        "cd $(sq "$DIR") && $(sq "$JAVA_BIN") -cp $(sq "$JAR") mx.edu.up.computing.ads.NodeMain --id N$n --port $port --peers $(sq "$peers")" \
        $(( (n - 1) * 20 )) $(( 480 + (n - 1) * 20 )) 600 400
    printf '%s\n' "$port" > "$RUNTIME/nodes/N$n.port"
}

clone_slots() {
    local width=$((756 / NODE_COUNT)) n out=""
    # Primero N3-SUM; después N4-SUM y N1-SUM. N2-SUM cae sin necesitar clon.
    for n in 3 4 1 2; do
        [ "$n" -le "$NODE_COUNT" ] || continue
        [ -z "$out" ] || out="$out;"
        out="$out$((756 + (n - 1) * width)),430,$width,116"
    done
    printf '%s' "${ADSOA_CLONE_SLOTS:-$out}"
}

start_cell() {
    local name="$1" x="$2" y="$3" width="$4" home="$RUNTIME/cells/$1" slots
    slots="$(clone_slots)"
    open_window "ADSOA Célula $name" \
        "cd $(sq "$DIR") && ADSOA_CLONE_TERMINAL=1 ADSOA_CLONE_SLOTS=$(sq "$slots") ADSOA_CLONE_FONT=9 exec $(sq "$JAVA_BIN") -cp $(sq "$home/celula.jar") mx.edu.up.computing.adsoa.CellMain --home $(sq "$home") > >(tee -a $(sq "$home/logs/celula.log")) 2>&1" \
        "$x" "$y" "$width" 116 9
}

cmd_add_node() {
    local n="${1:-}" peers="" file id port
    valid_node "$n"; resolve_java
    [ -f "$JAR" ] || die "Falta $JAR: ejecutar build."
    port_busy "$(node_port "$n")" && die "El nodo N$n ya tiene su puerto ocupado."
    for file in "$RUNTIME"/nodes/N*.port; do
        [ -f "$file" ] || continue
        id="$(basename "$file" .port)"; port="$(cat "$file")"
        [ "$id" != "N$n" ] && port_busy "$port" || continue
        [ -z "$peers" ] || peers="$peers,"
        peers="$peers$id@$HOST:$port"
    done
    [ -n "$peers" ] || die "No hay nodos vivos del lanzador; ejecutar up primero."
    start_node "$n" "$peers"
    echo "[ADSOA] Nodo N$n incorporado; consultar PING en el gestor."
}

cmd_add_cell() {
    local name="${1:-}" n="${2:-}"
    valid_cell "$name"; valid_node "$n"; resolve_java
    [ -f "$JAR" ] || die "Falta $JAR: ejecutar build."
    port_busy "$(node_port "$n")" || die "El nodo N$n no está escuchando."
    [ ! -e "$RUNTIME/cells/$name" ] || die "Ya existe la carpeta de $name; no se sobrescribe."
    prepare_cell "$name" "N$n" "$(node_port "$n")"
    start_cell "$name" 756 430 "$((756 / NODE_COUNT))"
    echo "[ADSOA] Madre $name vacía en N$n; consultar PING e instalar desde el gestor."
}

cmd_stop_cell() {
    local name="${1:-}" pid command
    valid_cell "$name"
    pid="$(cat "$RUNTIME/cells/$name/celula.pid" 2>/dev/null)" || die "No hay PID para $name."
    [[ "$pid" =~ ^[1-9][0-9]*$ ]] || die "PID inválido para $name."
    command="$(ps -p "$pid" -o command=)" || die "La célula $name no está viva."
    [[ "$command" == *"mx.edu.up.computing.adsoa.CellMain --home $RUNTIME/cells/$name" ]] || die "El PID ya no pertenece a $name."
    kill -TERM "$pid"
    echo "[ADSOA] SIGTERM enviado a $name (PID $pid); consultar PING en el gestor."
}

cmd_up() {
    resolve_java
    [ -f "$JAR" ] || die "Falta $JAR: corre primero 'bash run-adsoa.sh build'."
    [ -f "$REPO/SUM.jar" ] || die "Faltan los .jar de servicios en $REPO: corre 'bash run-adsoa.sh build'."
    if [ -n "${ADSOA_RETRY_MS:-}" ] && ! [[ "$ADSOA_RETRY_MS" =~ ^[0-9]+$ ]]; then
        die "ADSOA_RETRY_MS debe ser un número de milisegundos."
    fi
    local p n g
    local ports=(7300)
    for ((n = 1; n <= NODE_COUNT; n++)); do ports+=("$(node_port "$n")"); done
    for ((g = 1; g <= GUI_COUNT; g++)); do ports+=("$((7200 + g))"); done
    for p in "${ports[@]}"; do
        port_busy "$p" && die "El puerto $p está ocupado; no se abre nada (bash run-adsoa.sh down)."
    done
    rm -rf "$RUNTIME/cells" "$RUNTIME/nodes" "$DIR/data/adsoa"
    mkdir -p "$RUNTIME/cells" "$RUNTIME/nodes"
    local J; J="$(sq "$JAVA_BIN")"
    local CD; CD="cd $(sq "$DIR")"

    # Pantalla 1512×982: gestor arriba izquierda, GUI superpuestas arriba derecha;
    # guion abajo izquierda y células en columnas por nodo y filas por operación.
    # Los clones ocupan los huecos de SUM que deja el guion.
    # Los nodos y lanzadores Swing quedan detrás del guion.
    # Fondo oscuro propio detrás de todo: tapa el escritorio dentro de la franja grabada.
    open_window "ADSOA Fondo" "printf '\\033[?25l'; clear; exec sleep 86400" 0 30 1512 865
    echo "[ADSOA] Nodos del Campo de Datos"
    for ((n = 1; n <= NODE_COUNT; n++)); do
        start_node "$n" "$(peers_for "$n")"
    done
    sleep 2

    echo "[ADSOA] GUI de operaciones (foliado) y gestor"
    local g
    for ((g = GUI_COUNT; g >= 1; g--)); do
        open_window "ADSOA GUI$g (lanzador)" \
            "$CD && $J -Dadsoa.bounds=756,30,756,400 -Dadsoa.ontop=$([ "$g" = 1 ] && echo true || echo false) -cp $(sq "$JAR") mx.edu.up.computing.adsoa.OperatorMain --name GUI$g --node-host $HOST --node-port $(node_port "$g") --min $MIN_ACKS ${ADSOA_RETRY_MS:+--retry-ms $ADSOA_RETRY_MS} --control-port $((7200 + g))" \
            100 500 500 300
        sleep 1
    done
    open_window "ADSOA Gestor (lanzador)" \
        "$CD && $J -Dadsoa.bounds=0,30,756,430 -Dadsoa.ontop=true -cp $(sq "$JAR") mx.edu.up.computing.adsoa.ManagerMain --node-host $HOST --node-port 6101 --repo $(sq "$REPO") --control-port 7300" \
        100 500 500 300

    echo "[ADSOA] Células madre (vacías)"
    # Todas siguen vacías: el nombre indica únicamente la instalación prevista.
    local service row width=$((756 / NODE_COUNT))
    for ((n = 1; n <= NODE_COUNT; n++)); do
        row=0
        for service in "${SERVICES[@]}"; do
            local name="N$n-$service"
            prepare_cell "$name" "N$n" "$(node_port "$n")"
            start_cell "$name" "$((756 + (n - 1) * width))" "$((430 + row * 116))" "$width"
            row=$((row + 1))
        done
    done
    osascript -e 'tell application "Terminal" to activate' >/dev/null 2>&1 || true
    echo "[ADSOA] Listo. Gestor → 'Consultar topología' y luego dar de alta servicios."
    echo "        Demo guiada: bash run-adsoa.sh demo (los clones cubren los huecos de SUM)"
}

cmd_demo() {
    mkdir -p "$RUNTIME"
    open_window "ADSOA Guion de la demo" "cd $(sq "$DIR") && ADSOA_PAUSE=${ADSOA_PAUSE:-4} bash demo-adsoa.sh 2>&1 | tee runtime/guion.log" 0 460 756 435 16
    osascript -e 'tell application "Terminal" to activate' >/dev/null 2>&1 || true
}

own_pids() {
    {
        pgrep -f "mx.edu.up.computing.adsoa.(CellMain|OperatorMain|ManagerMain)" || true
        pgrep -f "mx.edu.up.computing.ads.NodeMain --id N[0-9]+ --port [0-9]+" || true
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
    echo "Puertos:"
    local n p file
    for ((n = 1; n <= NODE_COUNT; n++)); do
        for p in "$(node_port "$n")" "$((7200 + n))"; do port_busy "$p" && echo "  $p ocupado" || echo "  $p libre"; done
    done
    for file in "$RUNTIME"/nodes/N*.port; do
        [ -f "$file" ] || continue
        p="$(cat "$file")"; port_busy "$p" && echo "  $(basename "$file" .port) :$p vivo" || true
    done
    port_busy 7300 && echo "  7300 ocupado" || echo "  7300 libre"
}

case "${1:-}" in
    build) cmd_build ;;
    up) cmd_up ;;
    demo) cmd_demo ;;
    down) cmd_down ;;
    status) cmd_status ;;
    add-node) cmd_add_node "${2:-}" ;;
    add-cell) cmd_add_cell "${2:-}" "${3:-}" ;;
    stop-cell) cmd_stop_cell "${2:-}" ;;
    *) sed -n 2,18p "$0"; exit 2 ;;
esac
