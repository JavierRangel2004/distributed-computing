package mx.edu.up.computing.adsoa;

import mx.edu.up.computing.ads.AdsLogger;
import mx.edu.up.computing.ads.AdsMessage;
import mx.edu.up.computing.ads.AdsMessageType;

import java.io.IOException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Autorrecuperación P5 sin directorio central. Cada servicio debe haber alcanzado
 * su mínimo antes de armarse, y la célula espera dos leases al arrancar. El déficit
 * cuenta células vivas y reclamos vigentes cuyo clon todavía no aparece.
 *
 * <p>Reglas anticáncer: retraso aleatorio reproducible sembrado por huella, servicio
 * y ronda, más un escalón por rango; prioridad lexicográfica a la menor huella;
 * reclamo difundido y período de gracia antes de actuar; nueva comprobación del
 * déficit justo antes de clonar. Los reclamos rivales de la misma ronda ceden al
 * menor. Solo se crea un clon por ronda y por servicio: nadie abre otra ronda
 * hasta observar ese clon o caducar su reclamo. Así se repone gradualmente el
 * número exacto que falta, sin multiplicar procesos durante su arranque.</p>
 *
 * <p>El scheduler de un solo hilo serializa latidos, reclamos y temporizadores.
 * La exclusión distribuida presupone que el Campo de Datos entrega los reclamos
 * dentro de la gracia; sin consenso no se garantiza exclusión durante particiones.</p>
 */
public final class SelfHealing {
    /** Tiempos inyectables para pruebas pequeñas sin sockets ni procesos. */
    record Timing(long warmup, long base, long randomWindow, long rankStep, long grace, long ttl) { }

    private record Claim(String id, String service, String owner, String cloneName, long expiresAt) { }

    private static final class Attempt {
        ScheduledFuture<?> timer;
        Claim claim;
        CellRegistry.CellInfo target;
    }

    private final String myHuella;
    private final CellRegistry registry;
    private final Cloner cloner;
    private final Consumer<AdsMessage> sender;
    private final int minVivas;
    private final AdsLogger logger;
    private final Supplier<Set<String>> myActiveServices;
    private final Timing timing;
    private final long startedAt = System.currentTimeMillis();
    private final ScheduledExecutorService scheduler;
    private final Map<String, Claim> claims = new HashMap<>();
    private final Map<String, Attempt> attempts = new HashMap<>();
    private final Set<String> armed = new HashSet<>();
    private final Map<String, Long> rounds = new HashMap<>();
    private long cloneCounter;

    public SelfHealing(String myHuella, CellRegistry registry, Cloner cloner,
                       Consumer<AdsMessage> sender, int minVivas, AdsLogger logger,
                       Supplier<Set<String>> myActiveServices) {
        this(myHuella, registry, cloner, sender, minVivas, logger, myActiveServices,
                new Timing(2 * AdsoaConstants.HEARTBEAT_LEASE_MS,
                        AdsoaConstants.HEAL_BASE_DELAY_MS, AdsoaConstants.HEAL_RANDOM_WINDOW_MS,
                        AdsoaConstants.HEAL_RANK_STEP_MS, AdsoaConstants.CLONE_CLAIM_GRACE_MS,
                        AdsoaConstants.CLONE_CLAIM_TTL_MS));
    }

    SelfHealing(String myHuella, CellRegistry registry, Cloner cloner,
                Consumer<AdsMessage> sender, int minVivas, AdsLogger logger,
                Supplier<Set<String>> myActiveServices, Timing timing) {
        this.myHuella = myHuella;
        this.registry = registry;
        this.cloner = cloner;
        this.sender = sender;
        this.minVivas = minVivas;
        this.logger = logger;
        this.myActiveServices = myActiveServices;
        this.timing = timing;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "autorrecuperacion-" + Huella.corta(myHuella));
            t.setDaemon(true);
            return t;
        });
    }

    public void tick() {
        submit(this::evaluate);
    }

    public void onClaim(AdsMessage message) {
        if (!AdsoaCodes.CLONE_CLAIM.equals(message.getContentCode())
                || message.getEvento() == null || message.getHuella() == null
                || message.getService() == null || message.getTexto() == null
                || message.getCreatedAt() == null) return;
        long expiration = message.getCreatedAt() + timing.ttl();
        if (message.getExpiresAt() != null) expiration = Math.min(expiration, message.getExpiresAt());
        Claim claim = new Claim(message.getEvento(), message.getService(), message.getHuella(),
                message.getTexto(), expiration);
        submit(() -> receive(claim));
    }

    public void stop() {
        scheduler.shutdownNow();
    }

    private void submit(Runnable action) {
        try {
            scheduler.execute(action);
        } catch (RejectedExecutionException ignored) {
            // El enlace puede entregar su último mensaje durante el apagado.
        }
    }

    private void evaluate() {
        prune();
        Set<String> active = Set.copyOf(myActiveServices.get());
        for (String service : List.copyOf(attempts.keySet())) {
            if (!active.contains(service)) cancel(service, "servicio desactivado");
        }
        for (String service : active) {
            List<CellRegistry.CellInfo> alive = registry.aliveWith(service);
            // Se arma al ver el mínimo completo o un clon vivo del servicio: un clon solo
            // existe si el servicio ya estuvo completo, así que la recuperación sigue aunque
            // caiga la célula que lo clonó antes de llegar otra vez al mínimo.
            if (alive.size() >= minVivas
                    || alive.stream().anyMatch(c -> c.name() != null && c.name().contains("-CLON-"))) {
                armed.add(service);
            }
            int deficit = minVivas - alive.size() - claimCount(service, null);
            if (deficit <= 0) {
                if (attempts.containsKey(service) && attempts.get(service).claim == null)
                    cancel(service, "mínimo cubierto");
                continue;
            }
            if (!armed.contains(service) || System.currentTimeMillis() - startedAt < timing.warmup()
                    || attempts.containsKey(service) || claimCount(service, null) > 0) continue;
            int rank = -1;
            for (int i = 0; i < alive.size(); i++) {
                if (myHuella.equals(alive.get(i).huella())) rank = i;
            }
            if (rank < 0) continue;
            long round = rounds.merge(service, 1L, Long::sum);
            long random = timing.randomWindow() == 0 ? 0
                    : new Random((myHuella + "|" + service + "|" + round).hashCode())
                            .nextLong(timing.randomWindow());
            long delay = timing.base() + random + rank * timing.rankStep();
            logger.warn("DEFICIT", service + ": faltan " + deficit + " de " + minVivas);
            logger.info("ESPERA", service + ": " + delay + " ms, rango=" + rank + ", ronda=" + round);
            Attempt attempt = new Attempt();
            attempts.put(service, attempt);
            attempt.timer = scheduler.schedule(() -> claim(service, attempt), delay, TimeUnit.MILLISECONDS);
        }
    }

    private void claim(String service, Attempt attempt) {
        if (attempts.get(service) != attempt) return;
        prune();
        if (!canHeal(service) || claimCount(service, null) > 0) {
            cancel(service, "otro reclamo o mínimo cubierto");
            return;
        }
        CellRegistry.CellInfo target = targetNode(service);
        if (target == null) {
            cancel(service, "ningún nodo conocido");
            return;
        }
        String cloneName = target.nodeId() + "-" + service + "-CLON-"
                + myHuella.substring(0, Math.min(6, myHuella.length())) + "-" + (++cloneCounter);
        long now = System.currentTimeMillis();
        Claim claim = new Claim(UUID.randomUUID().toString(), service, myHuella, cloneName, now + timing.ttl());
        claims.put(claim.id(), claim);
        attempt.claim = claim;
        attempt.target = target;
        AdsMessage message = AdsMessage.create(AdsMessageType.CLONE_CLAIM);
        message.setContentCode(AdsoaCodes.CLONE_CLAIM);
        message.setHuella(myHuella);
        message.setService(service);
        message.setEvento(claim.id());
        message.setTexto(cloneName);
        message.setCreatedAt(now);
        message.setExpiresAt(claim.expiresAt());
        registry.alive().stream().filter(c -> myHuella.equals(c.huella())).findFirst()
                .ifPresent(c -> message.setNodeId(c.nodeId()));
        logger.event("RECLAMA", service + ": " + cloneName + ", gracia=" + timing.grace() + " ms");
        attempt.timer = scheduler.schedule(() -> launch(service, attempt), timing.grace(), TimeUnit.MILLISECONDS);
        try {
            sender.accept(message);
        } catch (RuntimeException e) {
            cancel(service, "no fue posible difundir el reclamo");
            logger.error("RECLAMA", e.getMessage());
        }
    }

    private void receive(Claim incoming) {
        prune();
        if (incoming.expiresAt() <= System.currentTimeMillis() || claims.containsKey(incoming.id())) return;
        boolean lowerExists = claims.values().stream().anyMatch(c -> c.service().equals(incoming.service())
                && c.owner().compareTo(incoming.owner()) < 0);
        if (lowerExists) return;
        // Los perdedores de una elección no reservan lugares fantasma hasta su TTL.
        claims.values().removeIf(c -> c.service().equals(incoming.service())
                && c.owner().compareTo(incoming.owner()) > 0);
        claims.put(incoming.id(), incoming);
        Attempt attempt = attempts.get(incoming.service());
        if (attempt != null && !incoming.owner().equals(myHuella)
                && (attempt.claim == null || incoming.owner().compareTo(myHuella) < 0)) {
            cancel(incoming.service(), "prioridad de " + Huella.corta(incoming.owner()));
        }
    }

    private void launch(String service, Attempt attempt) {
        if (attempts.get(service) != attempt) return;
        prune();
        Claim own = attempt.claim;
        boolean lower = claims.values().stream().anyMatch(c -> c.service().equals(service)
                && c.owner().compareTo(myHuella) < 0);
        if (lower || !claims.containsKey(own.id()) || !canHeal(service)
                || registry.aliveWith(service).size() + claimCount(service, own.id()) >= minVivas) {
            claims.remove(own.id());
            cancel(service, "recomprobación del déficit o reclamo menor");
            return;
        }
        try {
            String home = cloner.cloneService(service, attempt.target, own.cloneName());
            logger.event("CLONA", service + ": " + own.cloneName() + " en " + home);
        } catch (IOException | RuntimeException e) {
            logger.error("CLONA", "No se pudo arrancar " + own.cloneName() + ": " + e.getMessage());
            // Conserva el reclamo hasta caducar: evita una tormenta si falla el disco.
        } finally {
            attempts.remove(service);
        }
    }

    private boolean canHeal(String service) {
        List<CellRegistry.CellInfo> alive = registry.aliveWith(service);
        return myActiveServices.get().contains(service) && armed.contains(service)
                && alive.stream().anyMatch(c -> myHuella.equals(c.huella()))
                && alive.size() < minVivas;
    }

    private int claimCount(String service, String exceptId) {
        return (int) claims.values().stream().filter(c -> c.service().equals(service)
                && !c.id().equals(exceptId)).count();
    }

    private void prune() {
        long now = System.currentTimeMillis();
        Set<String> names = new HashSet<>();
        for (CellRegistry.CellInfo cell : registry.alive()) names.add(cell.name());
        claims.values().removeIf(c -> {
            if (names.contains(c.cloneName())) {
                logger.event("CLON_VIVO", c.service() + ": " + c.cloneName());
                return true;
            }
            return c.expiresAt() <= now;
        });
    }

    private void cancel(String service, String reason) {
        Attempt attempt = attempts.remove(service);
        if (attempt == null) return;
        if (attempt.timer != null) attempt.timer.cancel(false);
        if (attempt.claim != null) claims.remove(attempt.claim.id());
        logger.info("CEDE", service + ": " + reason);
    }

    private CellRegistry.CellInfo targetNode(String service) {
        List<CellRegistry.CellInfo> alive = registry.alive();
        Map<String, CellRegistry.CellInfo> nodes = new HashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        for (CellRegistry.CellInfo cell : alive) {
            if (cell.nodeId() == null || cell.nodeHost() == null || cell.nodePort() <= 0) continue;
            nodes.putIfAbsent(cell.nodeId(), cell);
            if (cell.activeServices().contains(service)) counts.merge(cell.nodeId(), 1, Integer::sum);
        }
        return nodes.values().stream().min(Comparator
                .comparingInt((CellRegistry.CellInfo c) -> counts.getOrDefault(c.nodeId(), 0))
                .thenComparing(CellRegistry.CellInfo::nodeId)).orElse(null);
    }
}
