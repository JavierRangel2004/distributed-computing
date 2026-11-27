package mx.edu.up.computing.adsoa;

import mx.edu.up.computing.ads.AdsLogger;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SelfHealingTest {
    private static final SelfHealing.Timing FAST = new SelfHealing.Timing(0, 10, 10, 30, 35, 700);

    @Test
    void unFaltanteProduceUnSoloClonAunqueDosCelulasCompitan() throws Exception {
        try (Cluster cluster = new Cluster()) {
            cluster.start(3);
            cluster.pump(100);
            cluster.lose(2);
            cluster.pump(650);

            assertEquals(1, cluster.calls.size(), "Dos candidatas no deben duplicar la recuperación");
            assertEquals(3, cluster.registry.aliveWith("SUM").size());
            assertEquals(2, cluster.calls.getFirst().aliveAtLaunch());
            assertEquals("N1", cluster.calls.getFirst().nodeId(), "Desempate por menor nodo");
            assertEquals(0, cluster.overlap.get(), "No se abre otra ronda antes del latido del clon");
        }
    }

    @Test
    void dosFaltantesSeReponenUnoDespuesDelOtroSinExcederElMinimo() throws Exception {
        try (Cluster cluster = new Cluster()) {
            cluster.start(3);
            cluster.pump(100);
            cluster.lose(1);
            cluster.lose(2);
            cluster.pump(900);

            assertEquals(2, cluster.calls.size());
            assertEquals(1, cluster.calls.get(0).aliveAtLaunch());
            assertEquals(2, cluster.calls.get(1).aliveAtLaunch(),
                    "El segundo clon espera a que el primero aparezca");
            assertEquals(3, cluster.registry.aliveWith("SUM").size());
            assertEquals(0, cluster.overlap.get());
        }
    }

    @Test
    void instalacionInicialIncompletaNoClona() throws Exception {
        try (Cluster cluster = new Cluster()) {
            cluster.start(2);
            cluster.pump(250);
            assertTrue(cluster.calls.isEmpty(), "No se arma antes de observar el mínimo inicial");
        }
    }

    @Test
    void distribuyeAlNodoConMenosCelulasDelServicio() throws Exception {
        try (Cluster cluster = new Cluster()) {
            cluster.start(3);
            cluster.registry.put(new CellRegistry.CellInfo("dddddd", "MADRE", "N3", "127.0.0.1",
                    6303, Set.of(), System.currentTimeMillis()));
            cluster.pump(100);
            cluster.lose(2);
            cluster.pump(650);
            assertEquals(1, cluster.calls.size());
            assertEquals("N3", cluster.calls.getFirst().nodeId());
        }
    }

    private record CloneCall(String name, String nodeId, int aliveAtLaunch) { }

    /** Bus de reclamos y arranque diferido; no abre sockets ni procesos. */
    private static final class Cluster implements AutoCloseable {
        final CellRegistry registry = new CellRegistry(10_000);
        final List<SelfHealing> bus = new CopyOnWriteArrayList<>();
        final List<SelfHealing> all = new ArrayList<>();
        final List<CloneCall> calls = new CopyOnWriteArrayList<>();
        final AtomicInteger pendingBirths = new AtomicInteger();
        final AtomicInteger overlap = new AtomicInteger();
        final ScheduledExecutorService births = Executors.newSingleThreadScheduledExecutor();
        final List<String> originals = List.of("aaaaaa", "bbbbbb", "cccccc");

        void start(int count) {
            for (int i = 0; i < count; i++) {
                String fingerprint = originals.get(i);
                String node = i == 1 ? "N2" : "N1";
                registry.put(new CellRegistry.CellInfo(fingerprint, "CELULA-" + i, node,
                        "127.0.0.1", i == 1 ? 6302 : 6301, Set.of("SUM"), System.currentTimeMillis()));
            }
            for (int i = 0; i < count; i++) {
                String fingerprint = originals.get(i);
                Cloner cloner = (service, target, name) -> {
                    if (pendingBirths.incrementAndGet() != 1) overlap.incrementAndGet();
                    int index = calls.size();
                    calls.add(new CloneCall(name, target.nodeId(), registry.aliveWith(service).size()));
                    births.schedule(() -> {
                        registry.put(new CellRegistry.CellInfo("clon-" + index, name, target.nodeId(),
                                target.nodeHost(), target.nodePort(), Set.of(service), System.currentTimeMillis()));
                        pendingBirths.decrementAndGet();
                    }, 80, TimeUnit.MILLISECONDS);
                    return "/clones/" + name;
                };
                SelfHealing healing = new SelfHealing(fingerprint, registry, cloner,
                        message -> bus.forEach(cell -> cell.onClaim(message)), 3,
                        new AdsLogger("PRUEBA-" + fingerprint), () -> Set.of("SUM"), FAST);
                all.add(healing);
                bus.add(healing);
            }
        }

        void lose(int index) {
            SelfHealing healing = all.get(index);
            bus.remove(healing);
            healing.stop();
            registry.remove(originals.get(index));
        }

        void pump(long millis) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            while (System.nanoTime() < deadline) {
                bus.forEach(SelfHealing::tick);
                Thread.sleep(5);
            }
        }

        @Override
        public void close() {
            all.forEach(SelfHealing::stop);
            births.shutdownNow();
        }
    }
}
