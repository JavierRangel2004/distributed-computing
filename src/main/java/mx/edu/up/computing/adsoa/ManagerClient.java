package mx.edu.up.computing.adsoa;

import mx.edu.up.computing.ads.AdsLogger;
import mx.edu.up.computing.ads.AdsMessage;
import mx.edu.up.computing.ads.AdsMessageType;
import mx.edu.up.computing.ads.AdsRole;
import mx.edu.up.computing.ads.AdsService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Célula de gestión: descubre el campo, administra jars y recibe las alertas. */
public final class ManagerClient implements AutoCloseable {
    public static final long PING_WINDOW_MS = 1_500;

    public record NodeInfo(String id, int port, List<String> pares, List<String> cells) { }
    public record CellInfo(String huella, String name, String nodeId, Map<String, String> servicios,
                           Map<String, String> versiones, String home, long lastSeen, boolean alive) { }
    public record Topology(List<NodeInfo> nodes, List<CellInfo> cells, Map<String, Integer> liveCounts) {
        public String summary() {
            StringBuilder out = new StringBuilder("nodes ").append(nodes.size())
                    .append(", cells ").append(cells.size());
            for (AdsService service : AdsService.values()) {
                out.append(", ").append(service.name()).append(" vivas: ")
                        .append(liveCounts.getOrDefault(service.name(), 0))
                        .append('/').append(AdsoaConstants.DEFAULT_MIN);
            }
            return out.toString();
        }
    }
    public record Event(long timestamp, String type, String cell, String service,
                        String status, String evento, String text) { }
    public interface Listener {
        default void onTopology(Topology topology) { }
        default void onEvent(Event event) { }
    }

    private final String huella = Huella.nueva(null);
    private final Path repository;
    private final AdsLogger logger = new AdsLogger("GESTOR");
    private final CellLink link;
    private final Object lock = new Object();
    private final Map<String, NodeInfo> nodes = new LinkedHashMap<>();
    private final Map<String, CellInfo> cells = new LinkedHashMap<>();
    private final Map<String, Long> pingDeadlines = new LinkedHashMap<>();
    private final List<Event> events = new ArrayList<>();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "adsoa-gestor-vigencia");
        t.setDaemon(true);
        return t;
    });
    private boolean started;

    public ManagerClient(String nodeHost, int nodePort) {
        this(nodeHost, nodePort, Path.of("runtime/servicios-repo"));
    }

    public ManagerClient(String nodeHost, int nodePort, Path repository) {
        this.repository = repository.toAbsolutePath().normalize();
        link = new CellLink("GESTOR", huella, AdsRole.GUI, nodeHost, nodePort, this::receive, logger);
    }

    public String huella() { return huella; }
    public boolean isConnected() { return link.isConnected(); }
    public void addListener(Listener listener) { listeners.add(Objects.requireNonNull(listener)); }
    public void removeListener(Listener listener) { listeners.remove(listener); }

    public synchronized void start() {
        if (started) return;
        started = true;
        link.start();
        clock.scheduleAtFixedRate(this::publishTopology, 1, 1, TimeUnit.SECONDS);
    }

    /** Espera la conexión y luego reúne respuestas durante una ventana de 1,5 s. No usar en EDT. */
    public Topology ping() throws InterruptedException {
        long connectionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!link.isConnected() && System.nanoTime() < connectionDeadline) Thread.sleep(20);
        AdsMessage request = AdsMessage.create(AdsMessageType.PING);
        request.setEvento(UUID.randomUUID().toString());
        long deadline = System.currentTimeMillis() + PING_WINDOW_MS;
        synchronized (lock) {
            pingDeadlines.values().removeIf(value -> value < System.currentTimeMillis());
            pingDeadlines.put(request.getEvento(), deadline);
        }
        if (!link.send(request)) {
            synchronized (lock) { pingDeadlines.remove(request.getEvento()); }
            throw new IllegalStateException("Sin conexión al nodo; consulte de nuevo cuando esté disponible");
        }
        long remaining;
        while ((remaining = deadline - System.currentTimeMillis()) > 0) Thread.sleep(remaining);
        synchronized (lock) { pingDeadlines.remove(request.getEvento()); }
        publishTopology();
        return topology();
    }

    public String install(String service, List<String> huellas) throws IOException {
        return installJar(normalize(service), huellas, "");
    }

    /** Sustituye el gen por un JAR versionado usando la misma alta distribuida 200. */
    public String replace(String service, List<String> huellas, String version) throws IOException {
        if (version == null || !version.matches("v?[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("Versión inválida");
        }
        String value = version.startsWith("v") ? version.substring(1) : version;
        return installJar(normalize(service), huellas, "1".equals(value) ? "" : "-v" + value);
    }

    private String installJar(String service, List<String> huellas, String suffix) throws IOException {
        byte[] bytes = Files.readAllBytes(repository.resolve(service + suffix + ".jar"));
        String hash;
        try {
            hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 no disponible", impossible);
        }
        return command(AdsMessageType.SVC_INSTALL, service, huellas,
                Base64.getEncoder().encodeToString(bytes), hash);
    }

    public String remove(String service, List<String> huellas) {
        return command(AdsMessageType.SVC_REMOVE, service, huellas, null);
    }

    public String disable(String service, List<String> huellas) {
        return command(AdsMessageType.SVC_DISABLE, service, huellas, null);
    }

    public String enable(String service, List<String> huellas) {
        return command(AdsMessageType.SVC_ENABLE, service, huellas, null);
    }

    private String command(AdsMessageType type, String service, List<String> targets, String payload) {
        return command(type, service, targets, payload, null);
    }

    private String command(AdsMessageType type, String service, List<String> targets, String payload, String sha256) {
        String normalized = normalize(service);
        if (targets == null || targets.isEmpty()) throw new IllegalArgumentException("Seleccione al menos una célula");
        if (targets.stream().anyMatch(h -> h == null || h.isBlank())) {
            throw new IllegalArgumentException("La huella de destino no puede estar vacía");
        }
        AdsMessage msg = AdsMessage.create(type);
        msg.setEvento(UUID.randomUUID().toString());
        msg.setService(normalized);
        msg.setHuellasDestino(targets.stream().distinct().toList());
        msg.setPayload(payload);
        msg.setSha256(sha256);
        if (!link.send(msg)) throw new IllegalStateException("Sin conexión al nodo; orden no enviada");
        logger.event(type.name(), normalized + " enviado a " + targets.size() + " células; evento=" + msg.getEvento());
        return msg.getEvento();
    }

    public List<String> resolveNames(String names) {
        Topology snapshot = topology();
        List<String> result = new ArrayList<>();
        for (String name : names.split(",", -1)) {
            String wanted = name.trim();
            List<CellInfo> matches = snapshot.cells().stream().filter(c -> wanted.equals(c.name()) && c.alive()).toList();
            if (matches.size() != 1) {
                throw new IllegalArgumentException("Célula no viva o nombre ambiguo: " + wanted + "; consulte PING");
            }
            result.add(matches.getFirst().huella());
        }
        return List.copyOf(result);
    }

    /** Instala una operación por madre en cada nodo vivo, sin fijar el número de nodos. */
    public String distribute() throws IOException {
        Map<String, List<CellInfo>> byNode = new TreeMap<>();
        for (CellInfo cell : topology().cells()) {
            if (cell.alive()) byNode.computeIfAbsent(cell.nodeId(), key -> new ArrayList<>()).add(cell);
        }
        if (byNode.isEmpty()) throw new IllegalStateException("No hay células vivas; consulte PING");
        Map<String, List<CellInfo>> destinations = new LinkedHashMap<>();
        for (AdsService service : AdsService.values()) destinations.put(service.name(), new ArrayList<>());
        for (var entry : byNode.entrySet()) {
            List<CellInfo> group = entry.getValue();
            Map<String, CellInfo> selected = new LinkedHashMap<>();
            java.util.Set<String> used = new java.util.HashSet<>();
            // Reservar primero todos los nombres explícitos evita que una elección genérica los ocupe.
            for (AdsService service : AdsService.values()) {
                group.stream().filter(cell -> cell.name().equals(entry.getKey() + "-" + service.name()))
                        .findFirst().ifPresent(cell -> {
                            selected.put(service.name(), cell);
                            used.add(cell.huella());
                        });
            }
            for (AdsService service : AdsService.values()) {
                CellInfo cell = selected.get(service.name());
                if (cell == null) {
                    cell = group.stream().filter(candidate -> !used.contains(candidate.huella())
                                    && candidate.servicios().isEmpty())
                            .findFirst().orElseThrow(() -> new IllegalStateException(
                                    "No hay una madre libre para " + service.name() + " en " + entry.getKey()
                                            + "; se requieren cuatro madres por nodo"));
                    used.add(cell.huella());
                }
                destinations.get(service.name()).add(cell);
            }
        }
        // Se comprueban todos los jars antes de enviar la primera orden.
        for (AdsService service : AdsService.values()) {
            if (!Files.isReadable(repository.resolve(service.name() + ".jar"))) {
                throw new IOException("Jar no disponible: " + repository.resolve(service.name() + ".jar"));
            }
        }
        List<String> description = new ArrayList<>();
        for (AdsService service : AdsService.values()) {
            List<CellInfo> chosen = destinations.get(service.name());
            String event = install(service.name(), chosen.stream().map(CellInfo::huella).toList());
            description.add(service.name() + " -> " + String.join(",", chosen.stream().map(CellInfo::name).toList())
                    + " evento=" + event);
        }
        return "Órdenes enviadas; resultados por célula en el monitor: " + String.join("; ", description);
    }

    public Topology topology() {
        synchronized (lock) {
            long cutoff = System.currentTimeMillis() - AdsoaConstants.HEARTBEAT_LEASE_MS;
            List<CellInfo> snapshot = cells.values().stream()
                    .map(c -> new CellInfo(c.huella(), c.name(), c.nodeId(), c.servicios(), c.versiones(), c.home(), c.lastSeen(), c.lastSeen() >= cutoff))
                    .sorted(Comparator.comparing(CellInfo::nodeId).thenComparing(CellInfo::name).thenComparing(CellInfo::huella))
                    .toList();
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (AdsService service : AdsService.values()) {
                counts.put(service.name(), (int) snapshot.stream().filter(c -> c.alive()
                        && CellConfig.ACTIVO.equals(c.servicios().get(service.name()))).count());
            }
            return new Topology(nodes.values().stream().sorted(Comparator.comparing(NodeInfo::id)).toList(),
                    snapshot, Map.copyOf(counts));
        }
    }

    public List<Event> events() {
        synchronized (lock) { return List.copyOf(events); }
    }

    private void receive(AdsMessage msg) {
        if (msg == null || msg.isExpired() || msg.getContentCode() == null) return;
        String code = msg.getContentCode();
        if (AdsoaCodes.PONG_NODE.equals(code) || AdsoaCodes.PONG_CELL.equals(code)) {
            if (!huella.equals(msg.getHuellaDestino())) return;
            synchronized (lock) {
                Long deadline = pingDeadlines.get(msg.getEvento());
                if (deadline == null || deadline < System.currentTimeMillis()) return;
                if (AdsoaCodes.PONG_NODE.equals(code)) {
                    if (msg.getNodeId() == null) return;
                    nodes.put(msg.getNodeId(), new NodeInfo(msg.getNodeId(), msg.getPort() == null ? 0 : msg.getPort(),
                            msg.getPares() == null ? List.of() : List.copyOf(msg.getPares()),
                            msg.getCelulas() == null ? List.of() : List.copyOf(msg.getCelulas())));
                } else updateCell(msg, true);
            }
            publishTopology();
        } else if (AdsoaCodes.CELL_STATUS.equals(code)) {
            synchronized (lock) { updateCell(msg, false); }
            publishTopology();
        } else if (AdsoaCodes.SVC_RESULT.equals(code)) {
            if (!huella.equals(msg.getHuellaDestino())) return;
            synchronized (lock) { updateCell(msg, false); }
            publishTopology();
            publishEvent(msg);
        } else if (AdsoaCodes.ALERT.equals(code) || AdsoaCodes.CLONE_CLAIM.equals(code)) {
            publishEvent(msg);
        }
    }

    private void updateCell(AdsMessage msg, boolean pong) {
        if (msg.getHuella() == null) return;
        CellInfo old = cells.get(msg.getHuella());
        String nodeId = msg.getNodeId() != null ? msg.getNodeId() : old == null ? "Sin nodo" : old.nodeId();
        String name = msg.getOriginId() != null ? msg.getOriginId() : old == null ? Huella.corta(msg.getHuella()) : old.name();
        Map<String, String> services = msg.getServicios() != null ? Map.copyOf(msg.getServicios())
                : old == null ? Map.of() : old.servicios();
        String text = Objects.toString(msg.getTexto(), "");
        int marker = text.indexOf("versiones=");
        Map<String, String> versions = old == null ? Map.of() : old.versiones();
        if (marker >= 0) {
            Map<String, String> parsed = new TreeMap<>();
            for (String entry : text.substring(marker + "versiones=".length()).split(",")) {
                String[] pair = entry.split("=", 2);
                if (pair.length == 2) parsed.put(pair[0], pair[1]);
            }
            versions = Map.copyOf(parsed);
        } else if (msg.getService() != null && msg.getVersion() != null && "SUCCESS".equals(msg.getStatus())) {
            Map<String, String> updated = new TreeMap<>(versions);
            updated.put(msg.getService(), msg.getVersion());
            versions = Map.copyOf(updated);
        }
        Map<String, String> installedVersions = new TreeMap<>(versions);
        installedVersions.keySet().retainAll(services.keySet());
        String home = pong && msg.getTexto() != null ? text.split("\\n", 2)[0] : old == null ? "" : old.home();
        long now = System.currentTimeMillis();
        long lastSeen = AdsoaCodes.CELL_STATUS.equals(msg.getContentCode()) && msg.getCreatedAt() != null
                ? Math.min(now, msg.getCreatedAt()) : now;
        if (old != null && lastSeen < old.lastSeen()) return;
        cells.put(msg.getHuella(), new CellInfo(msg.getHuella(), name, nodeId, services,
                Map.copyOf(installedVersions), home, lastSeen, true));
        nodes.putIfAbsent(nodeId, new NodeInfo(nodeId, msg.getPort() == null ? 0 : msg.getPort(), List.of(), List.of()));
    }

    private void publishTopology() {
        Topology snapshot = topology();
        for (Listener listener : listeners) {
            try { listener.onTopology(snapshot); }
            catch (RuntimeException e) { logger.error("VISTA", "No se pudo actualizar la topología", e); }
        }
    }

    private void publishEvent(AdsMessage msg) {
        String type = switch (msg.getContentCode()) {
            case AdsoaCodes.SVC_RESULT -> "SVC_RESULT";
            case AdsoaCodes.ALERT -> "ALERT";
            default -> "CLONE_CLAIM";
        };
        Event event = new Event(System.currentTimeMillis(), type,
                Objects.toString(msg.getOriginId(), Huella.corta(msg.getHuella())), msg.getService(),
                msg.getStatus(), msg.getEvento(), Objects.toString(msg.getTexto(), Objects.toString(msg.getError(), "")));
        synchronized (lock) {
            if (events.size() == 1_000) events.removeFirst();
            events.add(event);
        }
        logger.event(type, event.cell() + " " + event.service() + " " + event.status() + " " + event.text());
        for (Listener listener : listeners) {
            try { listener.onEvent(event); }
            catch (RuntimeException e) { logger.error("VISTA", "No se pudo mostrar el evento", e); }
        }
    }

    private static String normalize(String service) {
        if (service == null) throw new IllegalArgumentException("Indique SUM, SUB, MUL o DIV");
        try { return AdsService.valueOf(service.trim().toUpperCase(Locale.ROOT)).name(); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("Servicio inválido: " + service); }
    }

    @Override public void close() {
        clock.shutdownNow();
        link.stop();
    }
}
