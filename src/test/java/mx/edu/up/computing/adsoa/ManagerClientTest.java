package mx.edu.up.computing.adsoa;

import mx.edu.up.computing.ads.AdsLogger;
import mx.edu.up.computing.ads.AdsMessage;
import mx.edu.up.computing.ads.AdsMessageType;
import mx.edu.up.computing.ads.AdsNode;
import mx.edu.up.computing.ads.AdsRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagerClientTest {
    @TempDir Path temporary;

    @Test
    void pingDiscoversNodeAndCellsAndInstallOnlyAppliesToTarget() throws Exception {
        String previousRoot = System.getProperty("ads.persistence.root");
        System.setProperty("ads.persistence.root", temporary.resolve("persistencia").toString());
        int port;
        try (ServerSocket socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        Path repo = Files.createDirectories(temporary.resolve("repo"));
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(repo.resolve("SUM.jar")), manifest)) {
            jar.flush();
        }
        AdsNode node = new AdsNode("N-PRUEBA", port, List.of());
        String guiHuella = Huella.nueva(null);
        CellLink gui = new CellLink("GUI-PRUEBA", guiHuella, AdsRole.GUI, "127.0.0.1", port,
                message -> { }, new AdsLogger("PRUEBA/GUI"));
        try (FakeCell first = new FakeCell("N1-C1", port);
             FakeCell second = new FakeCell("N1-C2", port);
             ManagerClient manager = new ManagerClient("127.0.0.1", port, repo)) {
            node.start();
            first.link.start();
            second.link.start();
            gui.start();
            manager.start();
            await(() -> first.link.isConnected() && second.link.isConnected() && manager.isConnected()
                    && gui.isConnected() && node.cellCount() == 4);

            ManagerClient.Topology topology = manager.ping();
            assertEquals(1, topology.nodes().size());
            assertEquals("N-PRUEBA", topology.nodes().getFirst().id());
            assertEquals(port, topology.nodes().getFirst().port());
            assertEquals(2, topology.cells().size());
            assertEquals(List.of("N1-C1", "N1-C2"), topology.cells().stream().map(ManagerClient.CellInfo::name).toList());
            assertTrue(topology.cells().stream().allMatch(ManagerClient.CellInfo::alive));
            assertTrue(topology.nodes().getFirst().cells().contains(guiHuella + "|GUI-PRUEBA|GUI"),
                    "La topología conserva la GUI registrada en el PONG del nodo");
            assertTrue(topology.nodes().getFirst().cells().contains(manager.huella() + "|GESTOR|GUI"),
                    "El gestor aparece en su propio nodo con rol GUI");
            assertTrue(topology.liveCounts().values().stream().allMatch(count -> count == 0),
                    "Las GUI no alteran los contadores de servicios");
            assertEquals(List.of(first.huella), manager.resolveNames("N1-C1"));

            String event = manager.install("SUM", List.of(first.huella));
            assertTrue(first.sawInstall.await(3, TimeUnit.SECONDS));
            assertTrue(second.sawInstall.await(3, TimeUnit.SECONDS));
            await(() -> manager.events().stream().anyMatch(e -> event.equals(e.evento()) && "SVC_RESULT".equals(e.type())));
            assertEquals(1, first.applied.get());
            assertEquals(0, second.applied.get(), "La difusión no autoriza aplicar una orden ajena");
            assertArrayEquals(Files.readAllBytes(repo.resolve("SUM.jar")), first.installedBytes);
            ManagerClient.Event result = manager.events().stream().filter(e -> event.equals(e.evento())).findFirst().orElseThrow();
            assertEquals("N1-C1", result.cell());
            assertEquals("SUCCESS", result.status());
            assertEquals(1, manager.topology().liveCounts().get("SUM"));

            // El latido actualiza servicios sin consultar de nuevo la topología y conserva la carpeta.
            second.heartbeat(Map.of("SUB", CellConfig.ACTIVO));
            await(() -> manager.topology().liveCounts().get("SUB") == 1);
            assertEquals("/prueba/N1-C2", manager.topology().cells().stream()
                    .filter(c -> c.huella().equals(second.huella)).findFirst().orElseThrow().home());

            first.event(AdsMessageType.ALERT, "Operación sin quórum");
            second.event(AdsMessageType.CLONE_CLAIM, "N1-C2-clon");
            await(() -> manager.events().stream().anyMatch(e -> "ALERT".equals(e.type()))
                    && manager.events().stream().anyMatch(e -> "CLONE_CLAIM".equals(e.type())));
        } finally {
            gui.stop();
            node.stop();
            if (previousRoot == null) System.clearProperty("ads.persistence.root");
            else System.setProperty("ads.persistence.root", previousRoot);
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(condition.getAsBoolean(), "La condición de red no llegó dentro del plazo");
    }

    /** Célula de prueba: recibe difusión real y solo aplica cuando su huella es destinataria. */
    private static final class FakeCell implements AutoCloseable {
        final String name;
        final String huella = Huella.nueva(null);
        final CellLink link;
        final AtomicInteger applied = new AtomicInteger();
        final CountDownLatch sawInstall = new CountDownLatch(1);
        volatile byte[] installedBytes;
        volatile Map<String, String> services = Map.of();

        FakeCell(String name, int port) {
            this.name = name;
            link = new CellLink(name, huella, AdsRole.SERVER, "127.0.0.1", port,
                    this::receive, new AdsLogger("PRUEBA/" + name));
        }

        private void receive(AdsMessage request) {
            if (AdsoaCodes.PING.equals(request.getContentCode())) {
                AdsMessage pong = AdsMessage.create(AdsMessageType.PONG_CELL);
                pong.setEvento(request.getEvento());
                pong.setHuellaDestino(request.getHuella());
                pong.setNodeId("N-PRUEBA");
                pong.setServicios(services);
                pong.setTexto("/prueba/" + name);
                link.send(pong);
            } else if (AdsoaCodes.SVC_INSTALL.equals(request.getContentCode())) {
                try {
                    if (request.getHuellasDestino() == null || !request.getHuellasDestino().contains(huella)) return;
                    installedBytes = Base64.getDecoder().decode(request.getPayload());
                    services = Map.of(request.getService(), CellConfig.ACTIVO);
                    applied.incrementAndGet();
                    AdsMessage result = AdsMessage.create(AdsMessageType.SVC_RESULT);
                    result.setEvento(request.getEvento());
                    result.setHuellaDestino(request.getHuella());
                    result.setNodeId("N-PRUEBA");
                    result.setService(request.getService());
                    result.setStatus("SUCCESS");
                    result.setTexto("Jar recibido por " + name);
                    result.setServicios(services);
                    link.send(result);
                } finally {
                    sawInstall.countDown();
                }
            }
        }

        void heartbeat(Map<String, String> newServices) {
            services = newServices;
            AdsMessage status = AdsMessage.create(AdsMessageType.CELL_STATUS);
            status.setNodeId("N-PRUEBA");
            status.setServicios(services);
            status.setExpiresAt(status.getCreatedAt() + AdsoaConstants.HEARTBEAT_LEASE_MS);
            link.send(status);
        }

        void event(AdsMessageType type, String text) {
            AdsMessage message = AdsMessage.create(type);
            message.setEvento(UUID.randomUUID().toString());
            message.setService("SUM");
            message.setTexto(text);
            link.send(message);
        }

        @Override public void close() { link.stop(); }
    }
}
