package mx.edu.up.computing.adsoa;

import mx.edu.up.computing.ads.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class OperatorClientTest {
    @TempDir Path history;

    @Test
    void completaConTresHuellasYLaOtraGuiIgnoraRespuestasAjenas() throws Exception {
        try (Scenario scenario = new Scenario(3)) {
            OperatorClient gui = scenario.gui("GUI1", history);
            OperatorClient other = scenario.gui("GUI2", history);
            await(() -> gui.isConnected() && other.isConnected() && scenario.connected());
            String evento = gui.enqueue(AdsService.SUM, 10, 5);
            await(() -> gui.operation(evento).state() == OperatorClient.State.COMPLETADA);
            OperatorClient.OperationView view = gui.operation(evento);
            assertEquals(3, view.acks());
            assertEquals(15.0, view.result());
            assertEquals("SUCCESS", view.status());
            await(() -> other.foreignMessages() >= 6);
            assertTrue(other.operations().isEmpty());
            assertNotEquals(gui.huella(), other.huella());
            assertTrue(java.nio.file.Files.readString(history.resolve("GUI1.jsonl")).contains(evento));
            scenario.assertResultAcknowledgement(evento, gui.huella(), view.resolvingCellHuella());
        }
    }

    @Test
    void reintentaConElMismoEventoCuandoSoloHayDosAcuses() throws Exception {
        try (Scenario scenario = new Scenario(2)) {
            OperatorClient gui = scenario.gui("GUI_REINTENTO", history);
            gui.setRetryPolicy(300, 3);
            await(() -> gui.isConnected() && scenario.connected());
            String evento = gui.enqueue(AdsService.SUM, 10, 5);
            await(() -> scenario.requests.stream().anyMatch(m -> Integer.valueOf(1).equals(m.getIntento())));
            assertTrue(scenario.requests.stream().allMatch(m -> evento.equals(m.getEvento())));
            assertEquals(2, gui.operation(evento).acks());
            assertTrue(gui.operation(evento).intento() >= 1);
            assertNotEquals(OperatorClient.State.COMPLETADA, gui.operation(evento).state());
            assertTrue(scenario.requests.stream().map(AdsMessage::getMessageId).distinct().count() >= 2);
            await(() -> gui.operation(evento).state() == OperatorClient.State.FALLIDA);
            assertEquals(3, gui.operation(evento).intento());
            assertTrue(gui.duplicateMessages() > 0);
            scenario.assertResultAcknowledgement(evento, gui.huella(),
                    gui.operation(evento).resolvingCellHuella());
        }
    }
    @Test
    void identificaCelulaSinAckYExponeEmisoresYVersion() throws Exception {
        try (Scenario scenario = new Scenario(4, 3)) {
            OperatorClient gui = scenario.gui("GUI_AUSENCIA", history);
            await(() -> gui.isConnected() && scenario.connected());
            scenario.heartbeat();
            await(() -> gui.aliveCells() == 4);
            String evento = gui.enqueue(AdsService.SUM, 10, 5);
            await(() -> gui.operation(evento).state() == OperatorClient.State.COMPLETADA);
            assertFalse(gui.operation(evento).absencesFinalized());
            assertTrue(gui.last().contains("faltaron=(esperando 1.5 s)"));
            assertEquals(0, gui.detectedAbsences());
            await(() -> gui.operation(evento).absencesFinalized());
            OperatorClient.OperationView view = gui.operation(evento);
            assertEquals(3, view.acks());
            assertEquals(java.util.Set.of("N1-SUM", "N2-SUM", "N3-SUM"),
                    view.ackSenders().stream().map(OperatorClient.AckSender::name).collect(java.util.stream.Collectors.toSet()));
            assertEquals(List.of(new OperatorClient.AckSender("N4-SUM", scenario.cellHuellas.get(3))),
                    view.missingAckSenders());
            assertTrue(view.missingDescriptions().getFirst().contains("sin ACK (latido vigente)"));
            assertEquals("1", view.requestCode());
            assertEquals("99", view.resultCode());
            assertEquals("2.7", view.version());
            assertEquals(15.0, view.result());
            assertEquals(1, gui.detectedAbsences());
            assertTrue(gui.last().contains("N4-SUM"));
            assertTrue(gui.last().contains("versión=2.7"));
            assertTrue(gui.summary().contains("ausencias detectadas 1"));
        }
    }

    @Test
    void admiteCuartoAckTardioSinFalsaAusenciaNiBloquearLaCola() throws Exception {
        try (Scenario scenario = new Scenario(4, 4, 300)) {
            OperatorClient gui = scenario.gui("GUI_GRACIA", history);
            await(() -> gui.isConnected() && scenario.connected());
            scenario.heartbeat();
            await(() -> gui.aliveCells() == 4);
            String first = gui.enqueue(AdsService.SUM, 10, 5);
            String second = gui.enqueue(AdsService.SUM, 20, 5);
            await(() -> gui.operation(second).state() == OperatorClient.State.COMPLETADA);
            assertTrue(gui.operation(second).sentAt() < gui.operation(first).completedAt() + OperatorClient.ACK_GRACE_MS,
                    "La siguiente operación no debe esperar el cierre de acuses");
            await(() -> gui.operation(first).acks() == 4);
            assertEquals(OperatorClient.State.COMPLETADA, gui.operation(first).state());
            await(() -> gui.operation(first).absencesFinalized() && gui.operation(second).absencesFinalized());
            assertTrue(gui.operation(first).missingAckSenders().isEmpty());
            assertTrue(gui.operation(second).missingAckSenders().isEmpty());
            assertEquals(0, gui.detectedAbsences());
            assertTrue(gui.last().contains("faltaron=[]"));
        }
    }

    @Test
    void conservaProveedorSinLatidoPeroExcluyeInactivosYDadosDeBaja() throws Exception {
        try (Scenario scenario = new Scenario(6, 3)) {
            OperatorClient gui = scenario.gui("GUI_SIN_LATIDO", history);
            await(() -> gui.isConnected() && scenario.connected());
            scenario.heartbeat();
            await(() -> gui.aliveCells() == 6);
            scenario.cells.get(3).stop();
            scenario.heartbeat(4, java.util.Map.of("SUM", CellConfig.INACTIVO));
            scenario.heartbeat(5, java.util.Map.of());
            await(() -> gui.aliveCells() == 0);
            for (int i = 0; i < 3; i++) scenario.heartbeat(i, java.util.Map.of("SUM", CellConfig.ACTIVO));
            await(() -> gui.aliveCells() == 3);
            String evento = gui.enqueue(AdsService.SUM, 10, 5);
            await(() -> gui.operation(evento).absencesFinalized());
            OperatorClient.OperationView view = gui.operation(evento);
            assertEquals(OperatorClient.State.COMPLETADA, view.state());
            assertEquals(List.of(new OperatorClient.AckSender("N4-SUM", scenario.cellHuellas.get(3))),
                    view.missingAckSenders());
            assertTrue(view.missingDescriptions().getFirst().contains("sin latido desde hace "));
            assertTrue(gui.last().contains("sin latido desde hace "));
            assertEquals(1, gui.detectedAbsences());
        }
    }


    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(15);
        assertTrue(condition.getAsBoolean(), "No se alcanzó el estado esperado");
    }

    private static final class Scenario implements AutoCloseable {
        final AdsNode node;
        final int port;
        final List<CellLink> cells = new ArrayList<>();
        final List<OperatorClient> guis = new ArrayList<>();
        final List<AdsMessage> requests = new CopyOnWriteArrayList<>();
        final List<String> cellHuellas = new ArrayList<>();
        final List<List<AdsMessage>> resultAcknowledgements = new ArrayList<>();
        final java.util.concurrent.ScheduledExecutorService delayedAcks =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor();

        Scenario(int count) throws Exception {
            this(count, count);
        }

        Scenario(int count, int responders) throws Exception {
            this(count, responders, 0);
        }

        Scenario(int count, int responders, long lastAckDelayMs) throws Exception {
            try (ServerSocket socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
            node = new AdsNode("T1", port, List.of());
            node.start();
            for (int i = 0; i < count; i++) {
                String name = "N" + (i + 1) + "-SUM";
                boolean responds = i < responders;
                long ackDelayMs = i == count - 1 ? lastAckDelayMs : 0;
                CellLink[] holder = new CellLink[1];
                String cellHuella = Huella.nueva(null);
                List<AdsMessage> received = new CopyOnWriteArrayList<>();
                cellHuellas.add(cellHuella);
                resultAcknowledgements.add(received);
                holder[0] = new CellLink(name, cellHuella, AdsRole.SERVER, "127.0.0.1", port, request -> {
                    if (request.getTypeEnum() == AdsMessageType.RESULT_ACK) {
                        received.add(request);
                        return;
                    }
                    AdsService service = AdsoaCodes.serviceOfRequestCode(request.getContentCode());
                    if (service != AdsService.SUM) return;
                    requests.add(request);
                    if (!responds) return;
                    AdsMessage ack = AdsMessage.create(AdsMessageType.ACK);
                    ack.setEvento(request.getEvento());
                    ack.setHuellaDestino(request.getHuella());
                    ack.setService(service.name());
                    ack.setNodeId("T1");
                    if (ackDelayMs == 0) holder[0].send(ack);
                    AdsMessage result = AdsMessage.create(AdsMessageType.SUM_RES);
                    result.setEvento(request.getEvento());
                    result.setHuellaDestino(request.getHuella());
                    result.setService(service.name());
                    result.setOperandA(request.getOperandA());
                    result.setOperandB(request.getOperandB());
                    result.setResult(request.getOperandA() + request.getOperandB());
                    result.setStatus("SUCCESS");
                    result.setVersion("2.7");
                    holder[0].send(result);
                    if (ackDelayMs > 0) delayedAcks.schedule(() -> holder[0].send(ack),
                            ackDelayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                }, new AdsLogger(name));
                cells.add(holder[0]);
                holder[0].start();
            }
        }

        OperatorClient gui(String name, Path history) {
            OperatorClient gui = new OperatorClient(name, "127.0.0.1", port, history);
            guis.add(gui);
            gui.start();
            return gui;
        }

        void heartbeat() {
            for (int i = 0; i < cells.size(); i++) heartbeat(i, java.util.Map.of("SUM", CellConfig.ACTIVO));
        }

        void heartbeat(int index, java.util.Map<String, String> services) {
            AdsMessage heartbeat = AdsMessage.create(AdsMessageType.CELL_STATUS);
            heartbeat.setNodeId("T1");
            heartbeat.setServicios(services);
            cells.get(index).send(heartbeat);
        }

        boolean connected() { return cells.stream().allMatch(CellLink::isConnected); }

        void assertResultAcknowledgement(String evento, String guiHuella, String acceptedHuella) throws Exception {
            await(() -> resultAcknowledgements.stream().allMatch(messages ->
                    messages.stream().anyMatch(message -> evento.equals(message.getEvento()))));
            for (int i = 0; i < cells.size(); i++) {
                String cellHuella = cellHuellas.get(i);
                List<AdsMessage> messages = resultAcknowledgements.get(i).stream()
                        .filter(message -> evento.equals(message.getEvento())).toList();
                assertEquals(1, messages.size(), "Una sola confirmación difundida por evento");
                AdsMessage acknowledgement = messages.getFirst();
                assertEquals("97", acknowledgement.getContentCode());
                assertEquals(guiHuella, acknowledgement.getHuella());
                assertEquals(acceptedHuella, acknowledgement.getHuellaDestino());
                assertEquals("SUM", acknowledgement.getService());
                long addressed = messages.stream()
                        .filter(message -> cellHuella.equals(message.getHuellaDestino())).count();
                assertEquals(cellHuella.equals(acceptedHuella) ? 1L : 0L, addressed,
                        "Solo la célula cuyo resultado fue aceptado recibe una confirmación dirigida a ella");
            }
        }

        @Override public void close() {
            delayedAcks.shutdownNow();
            guis.forEach(OperatorClient::close);
            cells.forEach(CellLink::stop);
            node.stop();
        }
    }
}
