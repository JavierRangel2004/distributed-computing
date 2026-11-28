package mx.edu.up.computing.adsoa;

import mx.edu.up.computing.ads.AdsLogger;
import mx.edu.up.computing.ads.AdsMessage;
import mx.edu.up.computing.ads.AdsMessageType;
import mx.edu.up.computing.ads.AdsRole;
import mx.edu.up.computing.ads.AdsService;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Célula de servicios con foliado durable y carga de jars por operación.
 *
 * <p>Al reiniciar se retoman las solicitudes durables sin resultado. Como las
 * operaciones aritméticas son idempotentes, se pueden recomputar si la caída
 * ocurrió entre la ejecución y la persistencia del resultado. Los resultados
 * ya guardados se reenvían sin volver a ejecutar.</p>
 */
public final class Cell implements AutoCloseable {
    private final Path home;
    private final Path servicesDir;
    private final Path journal;
    private final CellConfig config;
    private final String huella;
    private final AdsLogger logger;
    private final CellRegistry registry = new CellRegistry(AdsoaConstants.HEARTBEAT_LEASE_MS);
    private final CellLink link;
    private final Map<String, Stored> events = new HashMap<>();
    private final ExecutorService inbox = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean running;
    private SelfHealing healing;

    private static final class Stored {
        final AdsMessage request;
        AdsMessage result;
        boolean durableResult;
        boolean delivered;
        Stored(AdsMessage request) { this.request = request; }
    }

    public Cell(Path home) throws IOException { this(home, CellConfig.load(home)); }

    public Cell(Path home, CellConfig config) throws IOException {
        this.home = home.toAbsolutePath().normalize();
        this.config = config;
        this.servicesDir = this.home.resolve("servicios");
        this.journal = this.home.resolve("data/eventos.jsonl");
        this.huella = Huella.nueva(this.home.toString());
        this.logger = new AdsLogger("CELULA " + config.id);
        Files.createDirectories(servicesDir);
        Files.createDirectories(journal.getParent());
        Files.createDirectories(this.home.resolve("logs"));
        restore();
        this.link = new CellLink(config.id, huella, AdsRole.SERVER, config.nodeHost, config.nodePort,
                msg -> { if (running) inbox.execute(() -> receive(msg)); }, logger);
        link.onConnected(() -> {
            if (running) inbox.execute(() -> {
                for (Stored stored : events.values()) {
                    if (stored.result != null) continue;
                    try {
                        logger.info("RECUPERA", "Retomando evento " + Huella.corta(stored.request.getEvento()));
                        operation(stored.request, stored.request.getService());
                    } catch (IOException failure) {
                        logger.error("RECUPERA", "No se pudo retomar el evento durable", failure);
                    }
                }
            });
        });
    }

    public synchronized void start() {
        if (running) return;
        healing = new SelfHealing(huella, registry, new ProcessCloner(home, config), this::send,
                config.minVivas, logger, this::activeServices);
        running = true;
        link.start();
        logger.info("INICIO", "Huella " + huella + "; hogar " + home);
        if (config.snapshot().isEmpty()) logger.info("MADRE", "Célula madre sin servicios; espera un ALTA del gestor");
        clock.scheduleAtFixedRate(() -> {
            try {
                heartbeat();
                healing.tick();
            } catch (Exception failure) {
                logger.error("LATIDO", "No se pudo completar el latido: " + failure.getMessage(), failure);
            }
        }, 0, AdsoaConstants.HEARTBEAT_MS, TimeUnit.MILLISECONDS);
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        clock.shutdownNow();
        healing.stop();
        link.stop();
        inbox.shutdown();
        registry.remove(huella);
        logger.info("FIN", "Célula detenida");
    }

    @Override public void close() { stop(); }
    public CellRegistry registry() { return registry; }
    public String huella() { return huella; }
    public CellConfig config() { return config; }
    public Path home() { return home; }
    public void send(AdsMessage msg) { link.send(msg); }

    public Set<String> activeServices() {
        Set<String> active = new TreeSet<>();
        config.snapshot().forEach((service, state) -> {
            if (CellConfig.ACTIVO.equals(state) && Files.isRegularFile(servicesDir.resolve(service + ".jar"))) {
                active.add(service);
            }
        });
        return active;
    }

    private void heartbeat() {
        AdsMessage msg = base(AdsMessageType.CELL_STATUS);
        Map<String, String> advertised = config.snapshot();
        advertised.replaceAll((service, state) -> Files.isRegularFile(servicesDir.resolve(service + ".jar"))
                ? state : CellConfig.INACTIVO);
        msg.setServicios(advertised);
        msg.setTexto(config.versionText());
        msg.setHost(config.nodeHost);
        msg.setPort(config.nodePort);
        msg.setExpiresAt(msg.getCreatedAt() + AdsoaConstants.HEARTBEAT_LEASE_MS);
        registry.offer(msg);
        send(msg);
    }

    private AdsMessage base(AdsMessageType type) {
        AdsMessage msg = AdsMessage.create(type);
        msg.setContentCode(AdsoaCodes.codeOf(type));
        msg.setHuella(huella);
        msg.setOriginId(config.id);
        msg.setNodeId(config.nodeId);
        return msg;
    }

    private void receive(AdsMessage msg) {
        if (msg == null || msg.isExpired() || msg.getContentCode() == null) return;
        try {
            AdsService service = AdsoaCodes.serviceOfRequestCode(msg.getContentCode());
            if (service != null) {
                operation(msg, service.name());
                return;
            }
            switch (msg.getContentCode()) {
                case AdsoaCodes.RESULT_ACK -> {
                    if (!huella.equals(msg.getHuellaDestino())) return;
                    Stored stored = events.get(msg.getEvento());
                    if (stored == null || stored.delivered) return;
                    msg.setStatus("ENTREGADO");
                    append(msg);
                    stored.delivered = true;
                    logger.event("ENTREGA", "Resultado entregado para evento " + Huella.corta(msg.getEvento()));
                }
                case AdsoaCodes.CELL_STATUS -> registry.offer(msg);
                case AdsoaCodes.CLONE_CLAIM -> healing.onClaim(msg);
                case AdsoaCodes.PING -> {
                    AdsMessage pong = base(AdsMessageType.PONG_CELL);
                    pong.setEvento(msg.getEvento());
                    pong.setHuellaDestino(msg.getHuella());
                    pong.setServicios(config.snapshot());
                    pong.setTexto(home + "\n" + config.versionText());
                    send(pong);
                }
                case AdsoaCodes.SVC_INSTALL, AdsoaCodes.SVC_REMOVE,
                     AdsoaCodes.SVC_DISABLE, AdsoaCodes.SVC_ENABLE -> manage(msg);
                default -> { }
            }
        } catch (Exception failure) {
            logger.error("MENSAJE", "No se pudo procesar evento " + msg.getEvento() + ": " + failure.getMessage(), failure);
        }
    }

    private void operation(AdsMessage request, String service) throws IOException {
        if (request.getEvento() == null || request.getHuella() == null
                || request.getOperandA() == null || request.getOperandB() == null) return;
        if (!config.isActive(service) || !Files.isRegularFile(servicesDir.resolve(service + ".jar"))) {
            logger.info("IGNORA", "código " + request.getContentCode() + ": "
                    + (config.snapshot().containsKey(service) ? "servicio inactivo" : "servicio dado de baja")
                    + "; " + service + "; evento " + Huella.corta(request.getEvento()));
            return;
        }
        Stored stored = events.get(request.getEvento());
        if (stored == null) {
            request.setService(service);
            append(request);
            stored = new Stored(request);
            events.put(request.getEvento(), stored);
        } else if (!service.equals(stored.request.getService())
                || !request.getHuella().equals(stored.request.getHuella())) {
            logger.warn("EVENTO", "Evento repetido con emisor o servicio distinto; ignorado");
            return;
        }
        AdsMessage ack = base(AdsMessageType.ACK);
        ack.setEvento(request.getEvento());
        ack.setHuellaDestino(request.getHuella());
        ack.setService(service);
        send(ack);
        logger.event("ACUSE", "Evento durable " + Huella.corta(request.getEvento()) + "; " + service);
        if (stored.result == null) {
            ServiceRuntime.Result value = ServiceRuntime.run(servicesDir, service,
                    request.getOperandA(), request.getOperandB());
            AdsMessage result = response(stored.request);
            result.setResult(value.value());
            result.setError(value.error());
            result.setVersion(value.version());
            result.setStatus(value.success() ? "SUCCESS"
                    : ("DIV".equals(service) && request.getOperandB() == 0 ? "ERROR_DIVISION_BY_ZERO" : "ERROR"));
            result.setTexto(value.steps() + " en " + value.elapsedMs() + " ms");
            stored.result = result;
            logger.info("DESCARGA", result.getTexto());
        } else {
            logger.info("REINTENTO", "Reenvío sin ejecutar de nuevo: " + Huella.corta(request.getEvento()));
        }
        if (!stored.durableResult) {
            append(stored.result);
            stored.durableResult = true;
        }
        AdsMessage reply = response(stored.request);
        reply.setResult(stored.result.getResult());
        reply.setStatus(stored.result.getStatus());
        reply.setError(stored.result.getError());
        reply.setTexto(stored.result.getTexto());
        reply.setVersion(stored.result.getVersion());
        send(reply);
    }

    private AdsMessage response(AdsMessage request) {
        AdsMessage result = base(AdsMessageType.valueOf(request.getService() + "_RES"));
        result.setEvento(request.getEvento());
        result.setRequestId(request.getMessageId());
        result.setHuellaDestino(request.getHuella());
        result.setService(request.getService());
        result.setOperandA(request.getOperandA());
        result.setOperandB(request.getOperandB());
        return result;
    }

    private void append(AdsMessage message) throws IOException {
        ByteBuffer bytes = StandardCharsets.UTF_8.encode(message.toJson() + "\n");
        try (FileChannel channel = FileChannel.open(journal, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            while (bytes.hasRemaining()) channel.write(bytes);
            channel.force(true);
        }
    }

    private void restore() throws IOException {
        if (!Files.exists(journal)) return;
        long validBytes = 0;
        long totalBytes = Files.size(journal);
        try (BufferedReader reader = Files.newBufferedReader(journal, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                long next = validBytes + line.getBytes(StandardCharsets.UTF_8).length + 1;
                if (next > totalBytes) {
                    logger.warn("RECUPERA", "Se descarta el último registro incompleto de la bitácora");
                    break;
                }
                AdsMessage msg;
                try { msg = AdsMessage.fromJson(line); }
                catch (RuntimeException failure) { throw new IOException("Bitácora corrupta en byte " + validBytes, failure); }
                if (msg == null || msg.getEvento() == null) throw new IOException("Registro de evento sin folio");
                if (AdsoaCodes.serviceOfRequestCode(msg.getContentCode()) != null) {
                    events.putIfAbsent(msg.getEvento(), new Stored(msg));
                } else if (AdsoaCodes.RESULT.equals(msg.getContentCode())) {
                    Stored stored = events.get(msg.getEvento());
                    if (stored == null) throw new IOException("Resultado sin solicitud en la bitácora");
                    stored.result = msg;
                    stored.durableResult = true;
                } else if (AdsoaCodes.RESULT_ACK.equals(msg.getContentCode())) {
                    Stored stored = events.get(msg.getEvento());
                    if (stored == null) throw new IOException("Entrega sin solicitud en la bitácora");
                    stored.delivered = true;
                }
                validBytes = next;
            }
        }
        if (validBytes < totalBytes) {
            try (FileChannel channel = FileChannel.open(journal, StandardOpenOption.WRITE)) {
                channel.truncate(validBytes);
                channel.force(true);
            }
        }
        logger.info("RECUPERA", events.size() + " eventos recuperados de disco");
    }

    private void manage(AdsMessage request) {
        if (request.getHuellasDestino() == null || !request.getHuellasDestino().contains(huella)) return;
        AdsMessage reply = base(AdsMessageType.SVC_RESULT);
        reply.setEvento(request.getEvento());
        reply.setHuellaDestino(request.getHuella());
        reply.setService(request.getService());
        Path previousJar = null;
        Path installedJar = null;
        boolean jarChanged = false;
        try {
            String service = request.getService();
            if (!Set.of("SUM", "SUB", "MUL", "DIV").contains(service == null ? "" : service)) {
                throw new IllegalArgumentException("Servicio desconocido: " + service);
            }
            Path jar = servicesDir.resolve(service + ".jar");
            String tag;
            synchronized (config) {
                Map<String, String> previous = config.snapshot();
                Map<String, String> previousVersions = config.versionSnapshot();
                switch (request.getContentCode()) {
                    case AdsoaCodes.SVC_INSTALL -> {
                        byte[] bytes = Base64.getDecoder().decode(request.getPayload());
                        String hash = java.util.HexFormat.of().formatHex(
                                java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
                        if (request.getSha256() == null || !hash.equalsIgnoreCase(request.getSha256())) {
                            throw new IOException("SHA-256 del JAR no coincide");
                        }
                        Path temp = Files.createTempFile(servicesDir, service + "-", ".jar");
                        try {
                            Files.write(temp, bytes);
                            String version = ServiceRuntime.validate(temp, service);
                            reply.setVersion(version);
                            if (Files.isRegularFile(jar)) {
                                previousJar = Files.createTempFile(servicesDir, service + "-anterior-", ".jar");
                                Files.copy(jar, previousJar, StandardCopyOption.REPLACE_EXISTING);
                            }
                            installedJar = jar;
                            Files.move(temp, jar, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                            jarChanged = true;
                            config.versiones.put(service, version);
                        } finally { Files.deleteIfExists(temp); }
                        config.servicios.put(service, CellConfig.ACTIVO);
                        tag = previous.containsKey(service) ? "SUSTITUYE" : "ALTA";
                    }
                    case AdsoaCodes.SVC_REMOVE -> {
                        Files.deleteIfExists(jar);
                        config.servicios.remove(service);
                        config.versiones.remove(service);
                        tag = "BAJA";
                    }
                    case AdsoaCodes.SVC_DISABLE -> {
                        if (!Files.isRegularFile(jar)) throw new IOException("Servicio no instalado: " + service);
                        config.servicios.put(service, CellConfig.INACTIVO);
                        tag = "DESACTIVA";
                    }
                    case AdsoaCodes.SVC_ENABLE -> {
                        if (!Files.isRegularFile(jar)) throw new IOException("Servicio no instalado: " + service);
                        config.versiones.put(service, ServiceRuntime.validate(jar, service));
                        config.servicios.put(service, CellConfig.ACTIVO);
                        tag = "REACTIVA";
                    }
                    default -> throw new IllegalArgumentException("Acción desconocida");
                }
                try { config.save(home); }
                catch (IOException failure) {
                    config.servicios.clear();
                    config.servicios.putAll(previous);
                    config.versiones.clear();
                    config.versiones.putAll(previousVersions);
                    throw failure;
                }
            }
            reply.setStatus("SUCCESS");
            reply.setVersion(config.versionSnapshot().get(service));
            reply.setTexto(tag + " " + service
                    + (reply.getVersion() == null ? "" : " v" + reply.getVersion()) + " aplicada en " + config.id);
            logger.event(tag, reply.getTexto());
        } catch (Exception | LinkageError failure) {
            if (jarChanged) {
                try {
                    if (previousJar == null) Files.deleteIfExists(installedJar);
                    else Files.move(previousJar, installedJar,
                            StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                    logger.error("GESTION", "No se pudo restaurar el JAR anterior", rollbackFailure);
                }
            }
            reply.setVersion(null);
            reply.setStatus("ERROR");
            reply.setTexto("No se pudo gestionar el servicio: " + failure.getMessage());
            reply.setError(failure.getMessage());
            logger.error("GESTION", reply.getTexto());
        } finally {
            if (previousJar != null) {
                try { Files.deleteIfExists(previousJar); }
                catch (IOException failure) { logger.error("GESTION", "No se pudo eliminar respaldo temporal", failure); }
            }
        }
        reply.setServicios(config.snapshot());
        send(reply);
        heartbeat();
    }
}
