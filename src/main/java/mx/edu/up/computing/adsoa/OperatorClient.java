package mx.edu.up.computing.adsoa;

import com.google.gson.Gson;
import mx.edu.up.computing.ads.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Foliado por evento: una cola independiente y un solo envío activo por servicio. */
public final class OperatorClient implements AutoCloseable {
    public enum State { EN_COLA, ENVIADA, REINTENTO, COMPLETADA, FALLIDA }
    static final long ACK_GRACE_MS = 1_500L;
    static final long PROVIDER_RETENTION_MS = 60_000L;

    public record AckSender(String name, String huella) {
        @Override public String toString() { return name + " (huella " + Huella.corta(huella) + ")"; }
    }

    public record OperationView(String evento, AdsService service, double a, double b, State state,
                                int acks, int min, int intento, Double result, String status,
                                String resolvingCellName, String resolvingCellHuella,
                                long createdAt, long sentAt, long updatedAt, long completedAt,
                                String requestCode, String resultCode, String version,
                                List<AckSender> ackSenders, List<AckSender> missingAckSenders,
                                boolean absencesFinalized, List<String> missingDescriptions) { }

    public interface Listener {
        void onUpdate(OperationView operation);
        void onLog(String text);
    }

    private static final Gson GSON = new Gson();
    private final String name;
    private final String huella = Huella.nueva(null);
    private final CellLink link;
    private final AdsLogger logger;
    private final Path history;
    private final EnumMap<AdsService, Integer> minimums = new EnumMap<>(AdsService.class);
    private final EnumMap<AdsService, ArrayDeque<Operation>> queues = new EnumMap<>(AdsService.class);
    private final Map<String, Operation> operations = new LinkedHashMap<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final CellRegistry registry = new CellRegistry(AdsoaConstants.HEARTBEAT_LEASE_MS);
    // Un lease vencido indica sospecha; no borra inmediatamente quién debía prestar el servicio.
    private final CellRegistry knownProviders = new CellRegistry(PROVIDER_RETENTION_MS);
    private Operation lastCompleted;
    private long detectedAbsences;
    private ScheduledExecutorService scheduler;
    private long sequence;
    private long foreignMessages;
    private long duplicateMessages;
    private long retryTimeoutMs = AdsoaConstants.RETRY_TIMEOUT_MS;
    private int maxRetries = AdsoaConstants.MAX_RETRIES;
    private boolean running;
    private boolean closed;
    private String nodeName;

    public OperatorClient(String name, String host, int port) {
        this(name, host, port, Path.of("data", "adsoa", "guis"));
    }

    OperatorClient(String name, String host, int port, Path historyDirectory) {
        if (name == null || !name.matches("[\\p{L}\\p{N}_-]+")) {
            throw new IllegalArgumentException("Nombre de GUI inválido");
        }
        this.name = name;
        this.history = historyDirectory.resolve(name + ".jsonl");
        this.logger = new AdsLogger("GUI " + name);
        for (AdsService service : AdsService.values()) {
            minimums.put(service, AdsoaConstants.DEFAULT_MIN);
            queues.put(service, new ArrayDeque<>());
        }
        link = new CellLink(name, huella, AdsRole.GUI, host, port, this::receive, logger);
        link.onConnected(() -> {
            log("Conectado a " + host + ":" + port + "; huella " + huella);
            AdsMessage ping = AdsMessage.create(AdsMessageType.PING);
            ping.setEvento(UUID.randomUUID().toString());
            link.send(ping);
            synchronized (this) { pump(); }
        });
    }

    public String name() { return name; }
    public String huella() { return huella; }
    public boolean isConnected() { return link.isConnected(); }
    public synchronized String nodeLabel() {
        return nodeName == null ? link.nodeHost() + ":" + link.nodePort() : nodeName;
    }
    public synchronized long foreignMessages() { return foreignMessages; }
    public synchronized long duplicateMessages() { return duplicateMessages; }
    public synchronized long detectedAbsences() { return detectedAbsences; }
    public synchronized int aliveCells() { return registry.alive().size(); }

    public synchronized String last() {
        if (lastCompleted == null) return "Sin operaciones terminadas";
        OperationView op = lastCompleted.view();
        return "folio=" + op.evento() + " código=" + op.requestCode() + "/" + display(op.resultCode())
                + " ACK de=" + op.ackSenders() + " faltaron="
                + (op.absencesFinalized() ? op.missingDescriptions() : "(esperando 1.5 s)")
                + " resultado=" + (op.result() == null ? display(op.status()) : op.result())
                + " versión=" + display(op.version()) + " estado=" + op.state();
    }

    private static String display(String text) { return text == null ? "—" : text; }
    public void addListener(Listener listener) { listeners.add(Objects.requireNonNull(listener)); }
    public void removeListener(Listener listener) { listeners.remove(listener); }
    public synchronized int minimum(AdsService service) { return minimums.get(service); }

    public synchronized void start() {
        if (closed) throw new IllegalStateException("La GUI está cerrada");
        if (running) return;
        running = true;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "adsoa-foliado-" + name);
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleAtFixedRate(this::tick, 250, 250, TimeUnit.MILLISECONDS);
        link.start();
    }

    public synchronized String enqueue(AdsService service, double a, double b) {
        if (closed) throw new IllegalStateException("La GUI está cerrada");
        Objects.requireNonNull(service, "Servicio requerido");
        if (!Double.isFinite(a) || !Double.isFinite(b)) throw new IllegalArgumentException("Operandos finitos requeridos");
        Operation operation = new Operation(Huella.evento(huella, ++sequence), service, a, b, minimums.get(service));
        operations.put(operation.evento, operation);
        queues.get(service).addLast(operation);
        publish(operation);
        pump();
        return operation.evento;
    }

    /** El mínimo nuevo también se aplica a solicitudes pendientes de ese servicio. */
    public synchronized void setMinimum(AdsService service, int minimum) {
        Objects.requireNonNull(service);
        if (minimum < 1) throw new IllegalArgumentException("El mínimo debe ser mayor que cero");
        minimums.put(service, minimum);
        for (Operation operation : queues.get(service)) {
            operation.min = minimum;
            publish(operation);
        }
        Operation active = queues.get(service).peekFirst();
        if (active != null) completeIfReady(active);
    }

    synchronized void setRetryPolicy(long timeoutMs, int retries) {
        if (timeoutMs < 1 || retries < 0) throw new IllegalArgumentException("Política de reintentos inválida");
        retryTimeoutMs = timeoutMs;
        maxRetries = retries;
    }

    public synchronized OperationView operation(String evento) {
        Operation operation = operations.get(evento);
        return operation == null ? null : operation.view();
    }

    public synchronized List<OperationView> operations() {
        return operations.values().stream().map(Operation::view).toList();
    }

    public synchronized String summary() {
        StringBuilder out = new StringBuilder(name).append(isConnected() ? " conectado a " : " desconectado de ")
                .append(nodeLabel()).append(" huella=").append(huella);
        for (State state : State.values()) {
            long count = operations.values().stream().filter(op -> op.state == state).count();
            out.append(' ').append(state).append('=').append(count);
        }
        return out.append(" ajenos=").append(foreignMessages).append(" duplicados=").append(duplicateMessages)
                .append(" ausencias detectadas ").append(detectedAbsences)
                .append(" células vivas=").append(aliveCells()).append(" última: ").append(last()).toString();
    }

    private synchronized void receive(AdsMessage message) {
        if (closed) return;
        String code = message.getContentCode();
        if (AdsoaCodes.CELL_STATUS.equals(code)) {
            registry.offer(message);
            knownProviders.offer(message);
            return;
        }
        if (AdsoaCodes.PONG_NODE.equals(code) && huella.equals(message.getHuellaDestino())) {
            // Los PONG de los demás nodos de la malla no sustituyen al nodo local.
            if (Integer.valueOf(link.nodePort()).equals(message.getPort())) nodeName = message.getNodeId();
            return;
        }
        if (!AdsoaCodes.ACK.equals(code) && !AdsoaCodes.RESULT.equals(code)) return;
        if (!huella.equals(message.getHuellaDestino())) {
            foreignMessages++;
            log("Ajeno ignorado: evento " + Huella.corta(message.getEvento()) + " → " + Huella.corta(message.getHuellaDestino()));
            return;
        }
        Operation operation = operations.get(message.getEvento());
        if (operation == null || !operation.service.name().equals(message.getService()) ||
                message.getHuella() == null || message.getHuella().isBlank()) return;
        if (operation.state == State.COMPLETADA && !operation.absencesFinalized) {
            if (System.currentTimeMillis() >= operation.completedAt + ACK_GRACE_MS) {
                finalizeAbsences(operation);
            } else if (AdsoaCodes.ACK.equals(code)) {
                if (operation.ackingCells.putIfAbsent(message.getHuella(),
                        new AckSender(Objects.requireNonNullElse(message.getOriginId(), "Sin nombre"), message.getHuella())) == null) {
                    log("Acuse durante gracia de " + message.getOriginId() + " para " + Huella.corta(operation.evento));
                    publish(operation);
                } else {
                    duplicateMessages++;
                }
                return;
            }
        }
        if (operation.state == State.COMPLETADA || operation.state == State.FALLIDA) {
            duplicateMessages++;
            log("Duplicado tardío ignorado: " + Huella.corta(operation.evento));
            return;
        }
        if (operation.state == State.EN_COLA) return;
        if (AdsoaCodes.ACK.equals(code)) {
            if (operation.ackingCells.putIfAbsent(message.getHuella(),
                    new AckSender(Objects.requireNonNullElse(message.getOriginId(), "Sin nombre"), message.getHuella())) != null) {
                duplicateMessages++;
                log("Acuse duplicado ignorado: " + Huella.corta(operation.evento) + " de " + message.getOriginId());
                return;
            }
            log("Acuse " + operation.ackingCells.size() + "/" + operation.min + " de " + message.getOriginId() + " para " + Huella.corta(operation.evento));
        } else {
            if (operation.resultReceived) {
                duplicateMessages++;
                log("Resultado duplicado ignorado: " + Huella.corta(operation.evento));
                return;
            }
            operation.resultReceived = true;
            operation.result = message.getResult();
            operation.status = message.getStatus();
            operation.version = message.getVersion();
            operation.resultCode = code;
            if (message.getError() != null) operation.status = message.getStatus() + ": " + message.getError();
            operation.resolvingName = message.getOriginId();
            operation.resolvingHuella = message.getHuella();
            log("Primer resultado de " + message.getOriginId() + ": " + message.getTexto());
            AdsMessage resultAck = AdsMessage.create(AdsMessageType.RESULT_ACK);
            resultAck.setEvento(operation.evento);
            resultAck.setHuella(huella);
            resultAck.setHuellaDestino(operation.resolvingHuella);
            resultAck.setService(operation.service.name());
            link.send(resultAck);
        }
        if (!completeIfReady(operation)) publish(operation);
    }

    private void pump() {
        if (!running || !link.isConnected()) return;
        for (ArrayDeque<Operation> queue : queues.values()) {
            Operation operation = queue.peekFirst();
            if (operation != null && operation.state == State.EN_COLA) send(operation);
        }
    }

    private void send(Operation operation) {
        AdsMessage request = AdsMessage.create(AdsMessageType.valueOf(operation.service.name() + "_REQ"));
        request.setEvento(operation.evento);
        request.setIntento(operation.intento);
        request.setService(operation.service.name());
        request.setOperandA(operation.a);
        request.setOperandB(operation.b);
        if (operation.intento == 0) {
            for (CellRegistry.CellInfo cell : knownProviders.aliveWith(operation.service.name())) {
                operation.expectedCells.put(cell.huella(), cell);
            }
        } else {
            detectMissing(operation);
        }
        operation.sentAt = System.currentTimeMillis();
        operation.state = operation.intento == 0 ? State.ENVIADA : State.REINTENTO;
        boolean sent = link.send(request);
        log((sent ? "Enviada " : "Sin enlace; esperando reintento ") + operation.service + " evento " + Huella.corta(operation.evento) + " intento " + operation.intento);
        publish(operation);
    }

    private synchronized void tick() {
        if (!running) return;
        pump();
        long now = System.currentTimeMillis();
        for (AdsService service : AdsService.values()) {
            Operation operation = queues.get(service).peekFirst();
            if (operation == null || operation.state == State.EN_COLA || now - operation.sentAt < retryTimeoutMs) continue;
            if (operation.intento < maxRetries) {
                operation.intento++;
                send(operation);
            } else {
                operation.state = State.FALLIDA;
                operation.status = "Sin mínimo de acuses o resultado tras " + maxRetries + " reintentos";
                operation.completedAt = now;
                AdsMessage alert = AdsMessage.create(AdsMessageType.ALERT);
                alert.setEvento(operation.evento);
                alert.setService(service.name());
                alert.setTexto(operation.status + "; acuses=" + operation.ackingCells.size() + "/" + operation.min);
                boolean sent = link.send(alert);
                log("ALERTA " + Huella.corta(operation.evento) + ": " + alert.getTexto() + (sent ? "" : " (sin enlace para difundir)"));
                finish(operation);
            }
        }
    }

    private boolean completeIfReady(Operation operation) {
        if (!operation.resultReceived || operation.ackingCells.size() < operation.min) return false;
        operation.state = State.COMPLETADA;
        operation.completedAt = System.currentTimeMillis();
        log("Completada " + Huella.corta(operation.evento) + " con " + operation.ackingCells.size() + " huellas distintas");
        finish(operation);
        return true;
    }

    private void finish(Operation operation) {
        if (operation.state == State.COMPLETADA) {
            operation.missingCells.clear();
            operation.missingDescriptions.clear();
            scheduler.schedule(() -> {
                synchronized (OperatorClient.this) {
                    if (!closed) finalizeAbsences(operation);
                }
            }, ACK_GRACE_MS, TimeUnit.MILLISECONDS);
        } else {
            detectMissing(operation);
            operation.absencesFinalized = true;
        }
        lastCompleted = operation;
        publish(operation);
        persist(operation);
        queues.get(operation.service).removeFirst();
        pump();
    }

    private void finalizeAbsences(Operation operation) {
        if (operation.absencesFinalized) return;
        detectMissing(operation);
        operation.absencesFinalized = true;
        publish(operation);
        persist(operation);
    }

    /** Anexa vistas del mismo folio: terminada y, después, acuses cerrados tras la gracia. */
    private void persist(Operation operation) {
        try {
            Files.createDirectories(history.getParent());
            Files.writeString(history, GSON.toJson(operation.view()) + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | IllegalArgumentException e) {
            log("No se pudo persistir " + operation.evento + ": " + e.getMessage());
        }
    }

    /** La ausencia es una observación al cierre/plazo, no una prueba de caída física. */
    private void detectMissing(Operation operation) {
        operation.missingCells.clear();
        operation.missingDescriptions.clear();
        Map<String, CellRegistry.CellInfo> latest = new HashMap<>();
        for (CellRegistry.CellInfo cell : knownProviders.alive()) latest.put(cell.huella(), cell);
        long now = System.currentTimeMillis();
        operation.expectedCells.forEach((fingerprint, expected) -> {
            if (!operation.ackingCells.containsKey(fingerprint)) {
                CellRegistry.CellInfo cell = latest.getOrDefault(fingerprint, expected);
                AckSender sender = new AckSender(Objects.requireNonNullElse(cell.name(), "Sin nombre"), fingerprint);
                long silenceMs = Math.max(0, now - cell.lastSeen());
                String reason = silenceMs <= AdsoaConstants.HEARTBEAT_LEASE_MS
                        ? "sin ACK (latido vigente)" : "sin latido desde hace " + silenceMs / 1_000 + " s";
                String description = sender + ": " + reason;
                operation.missingCells.put(fingerprint, sender);
                operation.missingDescriptions.put(fingerprint, description);
                if (operation.detectedMissing.add(fingerprint)) detectedAbsences++;
                log("Faltó ACK de " + description + " para folio " + Huella.corta(operation.evento));
            }
        });
    }

    private void publish(Operation operation) {
        operation.updatedAt = System.currentTimeMillis();
        OperationView view = operation.view();
        for (Listener listener : listeners) {
            try { listener.onUpdate(view); }
            catch (RuntimeException e) { logger.error("ESCUCHA", e.getMessage()); }
        }
    }

    private void log(String text) {
        logger.info("FOLIADO", text);
        for (Listener listener : listeners) {
            try { listener.onLog(text); }
            catch (RuntimeException e) { logger.error("ESCUCHA", e.getMessage()); }
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        running = false;
        closed = true;
        if (scheduler != null) scheduler.shutdownNow();
        link.stop();
    }

    private static final class Operation {
        final String evento;
        final AdsService service;
        final double a;
        final double b;
        final long createdAt = System.currentTimeMillis();
        final Map<String, AckSender> ackingCells = new LinkedHashMap<>();
        final Map<String, CellRegistry.CellInfo> expectedCells = new LinkedHashMap<>();
        final Map<String, AckSender> missingCells = new LinkedHashMap<>();
        final Map<String, String> missingDescriptions = new LinkedHashMap<>();
        final Set<String> detectedMissing = new HashSet<>();
        State state = State.EN_COLA;
        int min;
        int intento;
        boolean resultReceived;
        boolean absencesFinalized;
        Double result;
        String status;
        String version;
        String resultCode;
        String resolvingName;
        String resolvingHuella;
        long sentAt;
        long updatedAt;
        long completedAt;

        Operation(String evento, AdsService service, double a, double b, int min) {
            this.evento = evento; this.service = service; this.a = a; this.b = b; this.min = min;
        }

        OperationView view() {
            return new OperationView(evento, service, a, b, state, ackingCells.size(), min, intento,
                    result, status, resolvingName, resolvingHuella, createdAt, sentAt, updatedAt, completedAt,
                    AdsoaCodes.requestCode(service), resultCode, version,
                    List.copyOf(ackingCells.values()), List.copyOf(missingCells.values()), absencesFinalized,
                    List.copyOf(missingDescriptions.values()));
        }
    }
}
