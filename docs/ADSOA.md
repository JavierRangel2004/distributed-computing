# Proyecto final — ADSOA (protocolos 3–6)

Cómputo Distribuido · Universidad Panamericana · Dr. Carlos Pérez Leguízamo. Entrega: 27 de noviembre de 2026.

## 1. Alcance y arquitectura

La calculadora del segundo parcial conserva su Campo de Datos: nodos TCP iguales, malla completa, mensajes JSON por línea UTF-8, difusión y deduplicación por `messageId`. El paquete `mx.edu.up.computing.adsoa` añade foliado, carga dinámica, autorrecuperación y administración. No usa el middleware del primer parcial ni la selección `targetServerId` de las células ADS históricas.

La demo final inicia **4 nodos, 16 células madre, 4 GUI y 1 gestor**, cada componente en una JVM independiente. En cada nodo hay una GUI y cuatro madres `N<n>-SUM`, `N<n>-SUB`, `N<n>-MUL`, `N<n>-DIV`: todas arrancan vacías y el gestor instala una operación por célula, con cuatro réplicas por operación. Cuatro nodos es la base oficial, no un límite del transporte.

```mermaid
flowchart TB
    N1["N1 :6101"] --- N2["N2 :6102"]
    N1 --- N3["N3 :6103"]
    N1 --- N4["N4 :6104"]
    N2 --- N3
    N2 --- N4
    N3 --- N4
    N1 --- C1["N1-SUM / N1-SUB / N1-MUL / N1-DIV"]
    N2 --- C2["N2-SUM / N2-SUB / N2-MUL / N2-DIV"]
    N3 --- C3["N3-SUM / N3-SUB / N3-MUL / N3-DIV"]
    N4 --- C4["N4-SUM / N4-SUB / N4-MUL / N4-DIV"]
    G1[GUI1] --- N1
    G2[GUI2] --- N2
    G3[GUI3] --- N3
    G4[GUI4] --- N4
    M["GESTOR + monitor de alertas"] --- N1
```

| Componente | Responsabilidad | Entrada Java |
| --- | --- | --- |
| Nodo | Difundir, evitar ciclos, contestar consultas de topología | `mx.edu.up.computing.ads.NodeMain` |
| Célula de servicios | Persistir eventos, acusar, cargar JAR, administrar sus servicios, recuperarse | `mx.edu.up.computing.adsoa.CellMain` |
| GUI | Cola por operación, huella/evento, acuses distintos, primer resultado propio | `mx.edu.up.computing.adsoa.OperatorMain` |
| Gestor | Descubrir topología, altas/bajas/cambios, mostrar alertas | `mx.edu.up.computing.adsoa.ManagerMain` |
| Empaquetador | Compilar servicios externos y crear sus manifiestos | `mx.edu.up.computing.adsoa.ServiceJarBuilder` |

El gestor es una célula de interfaz identificada como `GESTOR`; comparte el transporte de células GUI. **No coordina la autorrecuperación**. Apagarlo elimina la administración y visualización de alertas, no el mecanismo P5.

## 2. Mensajes y códigos de contenido

Se reutiliza `AdsMessage`. `messageId` identifica un envío y evita ciclos en nodos; `evento` identifica una operación lógica y sobrevive a sus reintentos. Cada reintento crea un sobre nuevo con el mismo evento. `huella` identifica al emisor y `huellaDestino` permite aceptación local, no enrutamiento: toda respuesta continúa viajando por difusión.

Otros campos: `service`, `operandA/B`, `result`, `status`, `error`, `intento`, `nodeId`, `servicios`, `texto`, `payload`, `huellasDestino`, `pares`, `celulas`, `createdAt`, `expiresAt` y `requestId`. Los códigos numéricos se serializan como cadenas en `contentCode`; el `type` enumerado acompaña al mensaje. Los saludos `HELLO_NODE`, `HELLO_GUI`, `HELLO_SERVER` y `HELLO_ACK` siguen siendo del transporte ADS y no tienen código numérico nuevo.

| Código | Tipo / contenido | Emisor → interesados |
| --- | --- | --- |
| `1` | `SUM_REQ`, suma y operandos | GUI → células con SUM activo |
| `2` | `SUB_REQ`, resta y operandos | GUI → células con SUB activo |
| `3` | `MUL_REQ`, multiplicación y operandos | GUI → células con MUL activo |
| `4` | `DIV_REQ`, división y operandos | GUI → células con DIV activo |
| `97` | `RESULT_ACK`, evento, huella GUI, destino célula y servicio | GUI → célula cuyo resultado aceptó |
| `98` | `ACK`, evento, huella de célula y destino GUI | Célula → GUI solicitante |
| `99` | `*_RES`, resultado o error, evento y destino GUI | Célula → GUI solicitante |
| `100` | `PING`, evento de consulta | Gestor/GUI → nodos y células |
| `101` | `PONG_NODE`, nodo, puerto, pares y células conectadas | Nodo → solicitante |
| `102` | `PONG_CELL`, servicios, identidad y carpeta | Célula → solicitante |
| `110` | `CELL_STATUS`, servicios/estados, nodo y endpoint | Célula → registros locales y gestor |
| `200` | `SVC_INSTALL`, servicio, destinos y JAR en Base64 | Gestor → células seleccionadas |
| `201` | `SVC_REMOVE`, servicio y destinos | Gestor → células seleccionadas |
| `202` | `SVC_DISABLE`, servicio y destinos | Gestor → células seleccionadas |
| `203` | `SVC_ENABLE`, servicio y destinos | Gestor → células seleccionadas |
| `204` | `SVC_RESULT`, resultado individual de gestión | Célula → gestor solicitante |
| `300` | `CLONE_CLAIM`, servicio, reclamante, nombre del clon y vencimiento | Célula → competidoras y monitor |
| `900` | `ALERT`, evento, servicio y déficit de acuses/resultado | GUI → monitor del gestor |

## 3. P3 — Foliado y persistencia

### Identidad y aceptación

- Cada arranque genera autónomamente una **huella SHA-256** de host, MAC disponible, PID, `nanoTime`, carpeta y 16 bytes de azar seguro. No hay autoridad de folios; la huella cambia al reiniciar.
- La GUI genera **una vez** `evento = SHA-256(huella GUI, consecutivo, reloj)`; dos operaciones iguales del usuario son eventos distintos. El reloj combina alta resolución y tiempo de pared.
- Cada servicio tiene una FIFO independiente y **un solo evento en vuelo por GUI y servicio**. SUM bloqueada no bloquea DIV.
- Solo cuentan ACK de **huellas distintas** para el evento correspondiente. Un resultado ajeno nunca se muestra como propio: incrementa el contador `ajenos`.
- La operación finaliza cuando hay **acuses ≥ mínimo y al menos un resultado**. Se conserva el primer resultado, no se vota entre valores de las réplicas. Un error aritmético también es una respuesta válida del protocolo.

### Recepción durable

Una célula con el servicio activo y su JAR registra la solicitud en `<home>/data/eventos.jsonl` y ejecuta `FileChannel.force(true)` **antes del ACK 98**. Luego carga el servicio, calcula, guarda el resultado y responde 99 con `huellaDestino` de la GUI. El ACK confirma recepción durable, no ejecución exitosa.

Para un evento ya conocido, reenvía acuse y resultado almacenado sin ejecutar de nuevo. Al reiniciar, reconstruye solicitudes/resultados del diario y retoma las solicitudes pendientes al reconectarse. Si cayó después del cálculo pero antes de persistir el resultado, puede recalcular: la aritmética es idempotente. El resultado durable se reutiliza. Se descarta una última línea incompleta; corrupción en un registro completo produce error, no una recuperación ficticia.

Al aceptar el primer resultado propio, la GUI difunde una sola confirmación `RESULT_ACK` (97) por evento, con su huella, el servicio y `huellaDestino` de la célula elegida; los duplicados no generan otra. Solo esa célula, si conoce el evento en su diario, anexa un registro durable `ENTREGADO` con fsync y etiqueta de bitácora `ENTREGA`, sin responder al acuse. Un reintento posterior conserva el comportamiento anterior: reenvía ACK 98 y el resultado cacheado, sin recalcular.

```mermaid
sequenceDiagram
    participant G as GUI solicitante
    participant D as Campo de Datos
    participant C as Réplicas con servicio activo
    participant J as Diario local de cada réplica
    participant O as Otra GUI
    G->>G: Generar evento y tomar cabeza FIFO
    G->>D: REQ 1–4, huella GUI, evento E
    D->>C: Difusión
    C->>J: Anexar solicitud E y fsync
    J-->>C: Solicitud durable
    C->>D: ACK 98, E, huellaDestino GUI
    D-->>G: Contar huellas distintas
    C->>C: Cargar JAR, ejecutar, cerrar cargador
    C->>J: Persistir resultado y fsync
    C->>D: RESULT 99, E, huellaDestino GUI
    D-->>O: Descartar por destino; ajenos++
    D-->>G: Conservar primer resultado propio
    alt Acuses suficientes y resultado recibido
        G->>G: COMPLETADA; avanzar FIFO del servicio
    else Plazo de 8 s vencido
        G->>D: Nuevo messageId, mismo evento E
        C->>D: ACK y resultado cacheado, sin recalcular
    end
```

Después de 8 s sin completar, la GUI reintenta con el mismo evento; admite tres reintentos tras el envío inicial. Agotado el último plazo, marca `FALLIDA`, emite ALERT 900 y avanza su cola. Sin enlace al nodo no puede garantizar entrega de la alerta. El historial de operaciones terminadas está en `data/adsoa/guis/<GUI>.jsonl`; no equivale al diario durable de la célula ni restaura la cola GUI tras reinicio.

## 4. P4 — Microservicios externos

Las operaciones no están dentro del ejecutable de la célula. Sus fuentes v1 están en `servicios/src/servicio/`; `ServiceJarBuilder.buildAll` produce `SUM.jar`, `SUB.jar`, `MUL.jar` y `DIV.jar` en `runtime/servicios-repo/`. Además compila `servicios/src-v2/servicio/Suma.java` por separado y genera `SUM-v2.jar`: mantiene el nombre `servicio.Suma`, el contrato `SUM` y la misma aritmética, pero `version()` devuelve `"2"`; la versión predeterminada de la interfaz es `"1"`.

Cada JAR declara `Microservicio-Class` en el manifiesto e implementa la interfaz compartida `Microservicio`. Antes de instalar, la célula verifica SHA-256 sobre los bytes recibidos y valida el candidato temporal: manifiesto, clase instanciable, interfaz, `nombre()` igual al servicio solicitado y versión válida. Solo entonces sustituye atómicamente `servicios/<SVC>.jar`, activa el servicio y guarda su versión en el mapa separado `cell.json:versiones`; un candidato inválido no modifica el JAR anterior. SHA-256 detecta corrupción, no autentica al remitente.

Por solicitud nueva, `ServiceRuntime` localiza el JAR, valida manifiesto e identidad, abre un **URLClassLoader nuevo**, instancia el servicio, ejecuta y cierra el cargador. La terminal muestra `LOCALIZA → VALIDA → CARGA SUM v2 → EJECUTA → DESCARGA SUM v2`; cada resultado 99 conserva la versión que calculó, también al reenviar un resultado durable anterior a una sustitución. No conserva instancias, clases ni cargadores del servicio; el caché guarda datos de resultado, no objetos del microservicio.

Cerrar un cargador libera sus recursos, pero **no obliga a la JVM a descargar clases de inmediato**. La evidencia prevista en reposo es un histograma posterior a GC sin objetos `servicio.*`; la ausencia de objetos por sí sola no prueba ausencia de metadatos de clases. Para estudiar descarga de clases se puede complementar con el registro JVM `-Xlog:class+unload=info` al arrancar la célula. No se publica aquí una medición ejecutada.

## 5. P5 — Autorrecuperación gradual

Cada célula conserva su `CellRegistry`, alimentado por latidos 110 cada segundo y lease de cuatro segundos. Solo cuentan servicios activos. El objetivo predeterminado es **tres células vivas por servicio**.

1. Un servicio se arma para recuperación solo después de que la vista local haya observado su mínimo. Hay además un calentamiento inicial de dos leases (8 s). La instalación incompleta no provoca clones.
2. Las sobrevivientes que conservan ese servicio ordenan sus huellas ascendentemente. Cada una programa `1.5 s + azar[0,2 s) + rango × 2.5 s`; el azar reproducible usa huella, servicio y ronda como semilla.
3. Al vencer su temporizador, vuelve a comprobar déficit y reclamos. Si sigue faltando una célula, difunde `CLONE_CLAIM` y espera **0.8 s**. Cede ante un reclamo de huella menor.
4. Antes de lanzar vuelve a revisar. La ganadora crea **una célula por ronda y servicio**, con solo `celula.jar`, `servicios/<S>.jar` y `cell.json` nuevo. No copia datos ni bitácoras; los directorios de ejecución se crean nuevos.
5. El reclamo reserva una plaza mientras arranca el clon: deja de ser pendiente al observar su latido o al vencer **20 s**. No se abre otra ronda del mismo servicio mientras haya un reclamo pendiente.
6. El clon se conecta al nodo conocido con menos células vivas de ese servicio; empate por identificador de nodo. Las rondas continúan hasta cubrir el mínimo, no hasta reconstruir necesariamente las cuatro réplicas iniciales.

```mermaid
sequenceDiagram
    participant A as Sobreviviente de menor huella
    participant B as Otra sobreviviente
    participant D as Campo de Datos
    participant X as Nuevo proceso
    D-->>A: Lease vencido: servicio bajo mínimo
    D-->>B: Lease vencido: servicio bajo mínimo
    A->>A: Esperar base + azar + rango
    B->>B: Esperar base + azar + rango
    A->>A: Revalidar déficit
    A->>D: CLONE_CLAIM 300
    D-->>B: Reclamo de huella menor
    B->>B: Ceder; contar plaza pendiente
    A->>A: Esperar gracia 0.8 s y revalidar
    A->>X: Copiar ejecutable + servicio + config nueva; arrancar
    X->>D: CELL_STATUS 110 con nueva huella
    D-->>A: Confirmar clon vivo; retirar reserva
    D-->>B: Actualizar registro local
    Note over A,B: Si todavía falta otra réplica, iniciar otra ronda
```

**Invariantes:** no clonar una madre vacía; no clonar desde un servicio local inactivo; no heredar diario ni huella; no delegar la recuperación al gestor; no descontar prematuramente las plazas pendientes. La convergencia al objetivo supone entrega de reclamos durante la gracia y una vista suficientemente consistente. No constituye consenso ni exclusión garantizada bajo particiones.

## 6. P6 — Gestor y células madre

La primera implantación arranca con `servicios: {}` y carpetas de servicios vacías. El gestor consulta PING 100: cada nodo responde 101 con pares/células conectadas y sigue difundiendo la consulta; las células responden 102 con servicios, versiones y carpeta. El árbol agrupa por nodo y muestra las células y sus estados observados, por ejemplo `SUM v2:ACTIVO`; los latidos 110 actualizan disponibilidad y versiones sin alterar los estados usados por P5.

| Orden | Efecto local en la célula |
| --- | --- |
| Alta / sustitución 200 | Recibir JAR completo en Base64 y SHA-256, validar antes de reemplazar atómicamente el archivo, marcar `ACTIVO` y guardar versión en `cell.json` |
| Baja 201 | Borrar JAR, eliminar servicio y versión de configuración; ignorar sus solicitudes, incluso reintentos cacheados |
| Desactivar 202 | Mantener JAR y versión; marcar `INACTIVO` |
| Reactivar 203 | Validar nuevamente el JAR existente y marcar `ACTIVO` |

Las órdenes llevan huellas seleccionadas; cada célula responde 204. **Orden enviada no significa cambio confirmado**: revisar el resultado por célula. El gestor permite instalar el mismo servicio en varias células y una célula con varios servicios. Conviene repartir réplicas entre nodos desde el inicio.

La orden `distribute` usa todos los nodos con células vivas y reserva una madre distinta por operación en cada nodo. Prefiere los nombres `<nodo>-SUM`, `<nodo>-SUB`, `<nodo>-MUL` y `<nodo>-DIV`; cuando falta un nombre, selecciona una madre todavía vacía y no reservada. Comprueba destinos y JAR antes del primer envío; si falta una madre libre, informa el error en vez de reutilizar una célula para dos operaciones.

Para sustituir en línea: `replace SUM N1-SUM,N2-SUM v2` envía `SUM-v2.jar` a las huellas seleccionadas como alta 200. En Swing se seleccionan células, servicio y versión (`v1`/`v2`) y se pulsa **Sustituir versión**; v1 usa el JAR original. La sustitución no reinicia células y la siguiente ejecución usa otro cargador. Revisar `SVC_RESULT SUCCESS` con versión y la topología; los errores de validación devuelven `ERROR` con el motivo. Tras la baja, la célula registra `IGNORA código 1: servicio dado de baja` para una solicitud SUM válida y no envía ACK ni resultado.

Desactivar o dar de baja reduce el número de réplicas activas: si el servicio ya estaba armado, P5 puede reponer esa capacidad en otra célula. No confundir administración manual con suspensión global de la política de disponibilidad.

## 7. Disco y parámetros

| Ruta de una célula | Contenido |
| --- | --- |
| `runtime/cells/N1-SUM/celula.jar` | Ejecutable de protocolos, sin clases `servicio.*` |
| `runtime/cells/N1-SUM/cell.json` | Identidad legible, nodo, endpoint, `minVivas`, estados de servicios |
| `runtime/cells/N1-SUM/servicios/SUM.jar` | Servicio instalado; vacío al inicio |
| `runtime/cells/N1-SUM/data/eventos.jsonl` | Solicitudes y resultados durables propios |
| `runtime/cells/N1-SUM/logs/` | Bitácoras locales cuando hay redirección |
| `runtime/cells/N1-SUM/celula.pid` | PID escrito por `CellMain` |

Los clones son carpetas hermanas con nombre de nodo, servicio y sufijo `CLON`; tienen configuración e identidad nuevas. El repositorio de JAR del gestor no es el directorio de servicios de una célula.

| Parámetro | Valor | Configuración efectiva |
| --- | --- | --- |
| Mínimo de acuses | 3 | GUI, `OperatorMain --min 3` o `--min SUM=3,DIV=2`; control `min SUM 3` |
| Mínimo de células por servicio | 3 | `cell.json:minVivas`; `CellMain --init --min` al crear configuración |
| Mínimo inicial del lanzador | 3 | `ADSOA_MIN`, aplicado a GUI y configuraciones nuevas |
| Reintento / máximo | 8 s / 3 reintentos | `AdsoaConstants`; no son opciones CLI públicas |
| Latido / lease | 1 s / 4 s | `AdsoaConstants` |
| Calentamiento P5 | 8 s | Dos leases |
| Retraso P5 | 1.5 s + [0,2 s) + rango × 2.5 s | `AdsoaConstants` |
| Gracia / TTL de reclamo | 0.8 s / 20 s | `AdsoaConstants` |
| Ventana PING gestor | 1.5 s | `ManagerClient.PING_WINDOW_MS` |
| Nodos demo | 4; puerto `6100 + N` | `ADSOA_NODES=1..99` al ejecutar `up` |
| Madres por nodo | `SUM SUB MUL DIV` | `ADSOA_SERVICES`, lista separada por espacios; no instala genes |
| Ventanas de clones | Huecos de N3-SUM, N4-SUM, N1-SUM y N2-SUM | `ADSOA_CLONE_SLOTS`, rectángulos `x,y,w,h` separados por `;` |
| Controles GUI / gestor | 7201–7204 / 7300 | `--control-port`; escucha local |
| Pausa de demo | 4 s | `ADSOA_PAUSE` |

Cambiar el mínimo de acuses en una GUI no modifica `minVivas` de las células. Mantener ambos alineados según la prueba deseada. El resumen del gestor usa el denominador predeterminado 3, no descubre el objetivo configurado de cada célula.

## 8. Instalación y ejecución

Requisitos: **JDK 21+ completo**, Maven 3.9+, Bash, escritorio macOS con `Terminal.app`/`osascript`, `lsof`, `nc` y `jcmd` del JDK. El núcleo Java puede iniciarse manualmente en otros sistemas; los lanzadores gráficos de esta entrega son de macOS. No mezclar con los lanzadores del parcial 2, que ocupan los mismos puertos.

```bash
# Desde la raíz del repositorio
bash run-adsoa.sh build
bash run-adsoa.sh up
bash run-adsoa.sh status
bash demo-adsoa.sh
bash run-adsoa.sh down
```

`build` empaqueta con Maven omitiendo pruebas y genera los cuatro servicios externos. `up` abre **25 JVM iniciales** (4 nodos + 16 madres + 4 GUI + 1 gestor), sin instalar operaciones. Por ejemplo, `ADSOA_NODES=5 bash run-adsoa.sh up` inicia cinco nodos en malla completa, cinco GUI y veinte madres. `ADSOA_SERVICES="SUM SUB"` cambia la lista de madres por nodo para pruebas específicas; la demo oficial requiere las cuatro operaciones. **Advertencia: `up` borra `runtime/cells/`, el registro local `runtime/nodes/` y `data/adsoa/` para comenzar una demostración limpia. Respaldar evidencia antes de repetirlo.** Para demostrar recuperación de un diario existente, reiniciar `CellMain --home <misma carpeta>`, no ejecutar `up`.

El lanzador admite `ADSOA_NODES` de **1 a 99**: cada GUI usa `7200 + N` y el gestor reserva 7300, por lo que GUI100 chocaría con él. Antes de abrir ventanas, `up` comprueba todos los puertos previstos: nodos `6100 + N`, controles GUI `7200 + N` y gestor 7300; si alguno está ocupado, no inicia la demo.

La distribución de grabación usa una pantalla de 1512×982 puntos y la franja y=30..895: gestor arriba izquierda (756×430), GUI superpuestas arriba derecha (756×400; control `front`), guion abajo izquierda (756×435, fuente 16), y células abajo derecha en columnas por nodo y cuatro filas por operación (189×116 con cuatro nodos, fuente 9). Los clones cubren primero N3-SUM, luego N4-SUM/N1-SUM; N2-SUM cae primero sin provocar clon porque aún quedan tres réplicas. MUL y DIV conservan todas sus células durante esas caídas.

### Cambios de topología en caliente (escenario 8)

```bash
# Con up ya en ejecución; no reinicia ni borra las células existentes.
bash run-adsoa.sh add-node 5
# Esperar que N5 escuche en 6105 antes de conectar su madre.
bash run-adsoa.sh add-cell N5-NUEVA 5
# En el control del gestor: ping, y luego install SUM N5-NUEVA.
bash run-adsoa.sh stop-cell N5-NUEVA
# Volver a consultar ping para observar la baja.
```

`add-node N` usa como pares todos los nodos vivos registrados por este lanzador en `runtime/nodes/`; el registro es solo una ayuda local de arranque, no una dependencia del protocolo. Los nodos existentes aceptan el `HELLO_NODE` entrante aunque no tengan configurado el identificador nuevo y lo incorporan a `activePeerIds`. Cada nodo responde al PING difundido con `PONG_NODE`, por lo que el gestor descubre también nodos sin células. `add-cell` crea una carpeta nueva con `servicios: {}` y rechaza sobrescribir una existente. `stop-cell` valida el PID y envía SIGTERM a su JVM, sin borrar configuración ni diario; si ya tenía genes activos, su baja puede activar P5.

`down` busca procesos por sus clases/nombres de demo y cierra ventanas relacionadas; no usarlo junto con otra sesión ADSOA manual o con nodos ADS de los mismos nombres/puertos. La coincidencia es por proceso, no un inventario exclusivo de esta ejecución.

El guion admite `bash demo-adsoa.sh 1` hasta `5`. Ejecutar primero el bloque 1 para instalar servicios; los siguientes suponen el estado de los anteriores. Los bloques de caída envían **SIGKILL real** y los clones pueden abrir ventanas nuevas.

| Bloque | Evidencia prevista |
| --- | --- |
| 1 | Madres, topología, altas distribuidas, cuatro operaciones, división entre cero y FIFO |
| 2 | Carpetas/configuración, carga externa y observación de memoria antes/después |
| 3 | Caída de una réplica, servicio todavía disponible con tres |
| 4 | Déficit, reclamos, clon único por ronda y recuperación hasta tres |
| 5 | Desactivar/reactivar, alta y baja en línea |

El guion fija `jcmd` en `/opt/homebrew/opt/openjdk/bin/jcmd`; ajustar esa ruta si el JDK está instalado en otro lugar. Una salida vacía o fallo de `jcmd` **no demuestra** ausencia de clases: ejecutar la orden directamente, conservar su salida completa y comprobar su código de salida.

## 9. Pruebas y evidencia

Esta documentación **no certifica una corrida**. Los siguientes son comandos y criterios para verificación, no resultados observados.

```bash
mvn -q -Dtest=OperatorClientTest,ServiceRuntimeTest,SelfHealingTest test
```

| Prueba existente | Cobertura declarada en el código |
| --- | --- |
| `OperatorClientTest` | Tres huellas distintas, rechazo de respuestas en otra GUI, reintento con mismo evento |
| `ServiceRuntimeTest` | SUM externa, error DIV entre cero, clase de servicio fuera del classpath de la célula |
| `SelfHealingTest` | Competencia de sobrevivientes, dos faltantes graduales, instalación incompleta sin clones y nodo menos ocupado |

Para una comprobación integral: conservar las trazas de nodos, solicitudes/resultados del diario y vistas de las cuatro GUI; verificar que `ajenos` puede crecer pero nunca los resultados propios; provocar reintento y comprobar evento estable; reiniciar una célula sobre la misma carpeta para revisar recuperación; esperar vencimiento de lease y TTL al observar P5; cerrar el gestor y confirmar que las sobrevivientes continúan recuperándose. Revisar los 204 de cada alta/baja, no solo la orden de control.

Ejemplo de inspección puntual, con una célula en reposo y su PID real:

```bash
PID=$(cat runtime/cells/N1-SUM/celula.pid)
"$JAVA_HOME/bin/jcmd" "$PID" GC.run
"$JAVA_HOME/bin/jcmd" "$PID" VM.class_hierarchy | grep -c 'servicio\.'
```

El criterio esperado es 0 clases `servicio.*` en reposo, 1 justo después de una solicitud (el cargador ya se cerró pero aún no se recolecta) y 0 después de `GC.run`: la clase se descarga porque ni la célula ni el cargador conservan referencias.

## 10. Límites conocidos

- Laboratorio de **una sola máquina**: nodos lógicos distintos no son dominios independientes de falla física. Todos los clones se crean y ejecutan en el mismo host; elegir otro nodo cambia su conexión, no su ubicación física.
- Sin autenticación, firmas ni cifrado. Un JAR inyectado ejecuta código en la JVM: solo usar repositorios y participantes confiables. No hay aislamiento de seguridad por `URLClassLoader`.
- No se promete *exactly-once* global ni *at-most-once* entre réplicas o particiones. Cada réplica activa calcula; solo se deduplica por evento en su diario local. Caídas en la ventana cálculo/persistencia pueden repetir aritmética.
- No hay consenso: retrasos, pausas de JVM y particiones pueden producir vistas divergentes, falsas sospechas y clones adicionales. La llegada exacta al objetivo es condicional, no una garantía bizantina ni de partición.
- Si no queda ninguna copia viva de un servicio, no hay sobreviviente que pueda clonarlo. El gestor permite reinstalarlo manualmente; P5 no fabrica servicios perdidos.
- La elección de destino conoce nodos a través de células vivas: un nodo sin ninguna célula anunciada no es candidato de ese registro.
- La huella es probabilísticamente única, no identidad autenticada ni identidad estable entre reinicios. Las GUI no restauran operaciones en vuelo tras reiniciarse.
- Diario y caché crecen con los eventos; no hay compactación, sincronización histórica entre réplicas ni respaldo remoto. Clonar deliberadamente no transfiere pendientes de otra célula.
- Archivo JAR y configuración no forman una transacción conjunta frente a fallas de disco. El fsync del diario no sustituye copias de seguridad ni garantiza supervivencia de todo el host.
- El mínimo es una política de diseño, no se infiere de los ACK. Una desactivación administrativa puede provocar reposición automática si reduce una capacidad ya armada.

La especificación histórica del segundo parcial permanece en [ADS.md](ADS.md); sus políticas de selección de servidor y tiempos no sustituyen las de esta entrega.
