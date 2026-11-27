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

        Scenario(int count) throws Exception {
            try (ServerSocket socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
            node = new AdsNode("T1", port, List.of());
            node.start();
            for (int i = 0; i < count; i++) {
                String name = "SERVIDOR" + i;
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
                    AdsMessage ack = AdsMessage.create(AdsMessageType.ACK);
                    ack.setEvento(request.getEvento());
                    ack.setHuellaDestino(request.getHuella());
                    ack.setService(service.name());
                    ack.setNodeId("T1");
                    holder[0].send(ack);
                    AdsMessage result = AdsMessage.create(AdsMessageType.SUM_RES);
                    result.setEvento(request.getEvento());
                    result.setHuellaDestino(request.getHuella());
                    result.setService(service.name());
                    result.setOperandA(request.getOperandA());
                    result.setOperandB(request.getOperandB());
                    result.setResult(request.getOperandA() + request.getOperandB());
                    result.setStatus("SUCCESS");
                    holder[0].send(result);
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
            guis.forEach(OperatorClient::close);
            cells.forEach(CellLink::stop);
            node.stop();
        }
    }
}
