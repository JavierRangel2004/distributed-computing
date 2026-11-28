package mx.edu.up.computing.adsoa;

import mx.edu.up.computing.ads.AdsLogger;
import mx.edu.up.computing.ads.AdsMessage;
import mx.edu.up.computing.ads.AdsMessageType;
import mx.edu.up.computing.ads.AdsNode;
import mx.edu.up.computing.ads.AdsPeer;
import mx.edu.up.computing.ads.AdsRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TopologyFlexTest {
    @TempDir Path temporary;

    @Test
    void fiveNodeMeshAcceptsUnconfiguredLateNodeAndBroadcastsExactlyOnce() throws Exception {
        String previousRoot = System.getProperty("ads.persistence.root");
        System.setProperty("ads.persistence.root", temporary.resolve("persistencia").toString());
        List<AdsNode> nodes = new ArrayList<>();
        List<ServerSocket> reservations = new ArrayList<>();
        List<Integer> ports = new ArrayList<>();
        try {
            // Reservar simultáneamente evita reutilizar el mismo puerto entre nodos.
            for (int i = 0; i < 6; i++) {
                ServerSocket socket = new ServerSocket(0);
                reservations.add(socket);
                ports.add(socket.getLocalPort());
            }
            for (int i = 0; i < 5; i++) {
                List<AdsPeer> peers = new ArrayList<>();
                for (int j = 0; j < 5; j++) {
                    if (i != j) peers.add(new AdsPeer("N" + (j + 1), "127.0.0.1", ports.get(j)));
                }
                reservations.get(i).close();
                AdsNode node = new AdsNode("N" + (i + 1), ports.get(i), peers);
                nodes.add(node);
                node.start();
            }
            await(() -> completeMesh(nodes));

            // Ninguno de los cinco nodos iniciales tiene N6 en su configuración.
            List<AdsPeer> latePeers = new ArrayList<>();
            for (AdsNode node : nodes) latePeers.add(new AdsPeer(node.nodeId(), "127.0.0.1", node.port()));
            reservations.get(5).close();
            AdsNode late = new AdsNode("N6", ports.get(5), latePeers);
            nodes.add(late);
            late.start();
            await(() -> completeMesh(nodes));

            String event = UUID.randomUUID().toString();
            AtomicInteger received = new AtomicInteger();
            Set<String> pongNodes = ConcurrentHashMap.newKeySet();
            try (FakeCell first = new FakeCell("PRUEBA-N1", ports.get(0), message -> {
                if (event.equals(message.getEvento()) && AdsoaCodes.SUM_REQ.equals(message.getContentCode())) {
                    received.incrementAndGet();
                }
                if (event.equals(message.getEvento()) && AdsoaCodes.PONG_NODE.equals(message.getContentCode())) {
                    pongNodes.add(message.getNodeId());
                }
            }); FakeCell sender = new FakeCell("PRUEBA-N6", ports.get(5), message -> { })) {
                first.link.start();
                sender.link.start();
                await(() -> first.link.isConnected() && sender.link.isConnected()
                        && nodes.get(0).cellCount() == 1 && late.cellCount() == 1);
                AdsMessage request = AdsMessage.create(AdsMessageType.SUM_REQ);
                request.setEvento(event);
                request.setService("SUM");
                request.setOperandA(2.0);
                request.setOperandB(3.0);
                assertTrue(sender.link.send(request));
                await(() -> received.get() == 1);

                // PING atraviesa la malla ampliada; PONG_NODE incluye al recién incorporado.
                AdsMessage ping = AdsMessage.create(AdsMessageType.PING);
                ping.setEvento(event);
                assertTrue(first.link.send(ping));
                await(() -> pongNodes.size() == 6);
                Thread.sleep(300);
                assertEquals(1, received.get(), "La malla con ciclos debe entregar una sola copia a la célula");
                assertEquals(Set.of("N1", "N2", "N3", "N4", "N5", "N6"), pongNodes);
            }
        } finally {
            for (AdsNode node : nodes) node.stop();
            for (ServerSocket reservation : reservations) reservation.close();
            if (previousRoot == null) System.clearProperty("ads.persistence.root");
            else System.setProperty("ads.persistence.root", previousRoot);
        }
    }

    private static boolean completeMesh(List<AdsNode> nodes) {
        Set<String> ids = new HashSet<>();
        for (AdsNode node : nodes) ids.add(node.nodeId());
        for (AdsNode node : nodes) {
            Set<String> expected = new HashSet<>(ids);
            expected.remove(node.nodeId());
            if (!expected.equals(new HashSet<>(node.activePeerIds()))) return false;
        }
        return true;
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(condition.getAsBoolean(), "La topología no convergió dentro del plazo");
    }

    private static final class FakeCell implements AutoCloseable {
        final CellLink link;

        FakeCell(String name, int port, java.util.function.Consumer<AdsMessage> handler) {
            link = new CellLink(name, Huella.nueva(null), AdsRole.SERVER, "127.0.0.1", port,
                    handler, new AdsLogger("PRUEBA/" + name));
        }

        @Override public void close() { link.stop(); }
    }
}
