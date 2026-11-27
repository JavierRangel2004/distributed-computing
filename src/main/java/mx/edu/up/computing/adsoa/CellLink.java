package mx.edu.up.computing.adsoa;

import mx.edu.up.computing.ads.AdsConnection;
import mx.edu.up.computing.ads.AdsLogger;
import mx.edu.up.computing.ads.AdsMessage;
import mx.edu.up.computing.ads.AdsMessageType;
import mx.edu.up.computing.ads.AdsRole;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Enlace de una célula ADSOA (de servicios, GUI o gestor) con su nodo del Campo de Datos.
 *
 * <p>Abre el socket, se presenta con HELLO ({@code instanceId} = huella,
 * {@code originId} = nombre legible), entrega cada mensaje recibido al
 * {@code handler} y reconecta con backoff si el nodo cae. Toda célula comparte
 * este único camino de transporte; la lógica de cada célula vive en su handler.</p>
 */
public final class CellLink {

    private final String name;
    private final String huella;
    private final AdsRole role;
    private final String nodeHost;
    private final int nodePort;
    private final Consumer<AdsMessage> handler;
    private final AdsLogger logger;
    private final Object lifecycle = new Object();

    private volatile AdsConnection connection;
    private volatile boolean running;
    private volatile Runnable onConnected = () -> { };
    private ExecutorService io;

    public CellLink(String name, String huella, AdsRole role, String nodeHost, int nodePort,
                    Consumer<AdsMessage> handler, AdsLogger logger) {
        this.name = name;
        this.huella = huella;
        this.role = role;
        this.nodeHost = nodeHost;
        this.nodePort = nodePort;
        this.handler = handler;
        this.logger = logger;
    }

    public String nodeHost() { return nodeHost; }
    public int nodePort() { return nodePort; }

    /** Acción a correr cada vez que el enlace (re)conecta. */
    public void onConnected(Runnable action) {
        this.onConnected = action == null ? () -> { } : action;
    }

    public boolean isConnected() {
        AdsConnection c = connection;
        return c != null && c.isOpen();
    }

    public void start() {
        synchronized (lifecycle) {
            if (running) return;
            running = true;
            io = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "adsoa-link-" + name);
                t.setDaemon(true);
                return t;
            });
            io.submit(this::connectLoop);
        }
    }

    public void stop() {
        synchronized (lifecycle) {
            running = false;
            AdsConnection c = connection;
            connection = null;
            if (c != null) c.close();
            if (io != null) {
                io.shutdownNow();
                io = null;
            }
        }
    }

    /**
     * Envía un mensaje al Campo de Datos. Completa {@code senderId},
     * {@code senderRole}, {@code huella} y {@code contentCode} si faltan.
     *
     * @return false si no hay conexión con el nodo
     */
    public boolean send(AdsMessage msg) {
        if (msg.getSenderId() == null) msg.setSenderId(huella);
        if (msg.getSenderRole() == null) msg.setSenderRole(role.name());
        if (msg.getHuella() == null) msg.setHuella(huella);
        if (msg.getOriginId() == null) msg.setOriginId(name);
        if (msg.getContentCode() == null && msg.getTypeEnum() != null) {
            msg.setContentCode(AdsoaCodes.codeOf(msg.getTypeEnum()));
        }
        AdsConnection c = connection;
        if (c == null || !c.isOpen()) {
            return false;
        }
        c.send(msg);
        return true;
    }

    private void connectLoop() {
        long backoff = 500L;
        while (running) {
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(nodeHost, nodePort), 2_000);
                AdsConnection conn = new AdsConnection(s, "node@" + nodeHost + ":" + nodePort);
                AdsMessage hello = AdsMessage.create(role == AdsRole.GUI
                        ? AdsMessageType.HELLO_GUI : AdsMessageType.HELLO_SERVER);
                hello.setOriginId(name);
                hello.setInstanceId(huella);
                hello.setSenderId(huella);
                hello.setSenderRole(role.name());
                hello.setHuella(huella);
                conn.send(hello);
                connection = conn;
                logger.event("NODE_LINK", "Conectado a nodo " + nodeHost + ":" + nodePort);
                onConnected.run();
                readLoop(conn);
                if (!running) return;
                backoff = 500L;
            } catch (IOException e) {
                if (!running) return;
                logger.warn("NODE_LINK", "Nodo " + nodeHost + ":" + nodePort + " no disponible: " + e.getMessage());
            }
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
            backoff = Math.min(backoff * 2, 5_000L);
        }
    }

    private void readLoop(AdsConnection conn) {
        try {
            String line;
            while (running && (line = conn.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    AdsMessage msg = AdsMessage.fromJson(line);
                    if (msg == null || msg.getTypeEnum() == null) continue;
                    if (msg.isExpired()) continue;
                    handler.accept(msg);
                } catch (Throwable perLine) {
                    logger.error("READ_PARSE", "Línea descartada: " + perLine.getMessage(), perLine);
                }
            }
        } catch (IOException e) {
            if (running) logger.warn("NODE_LINK", "Conexión con el nodo cerrada: " + e.getMessage());
        } catch (IllegalArgumentException e) {
            // tipo desconocido en getTypeEnum: se ignora la línea y se sigue leyendo
        } finally {
            conn.close();
            if (connection == conn) connection = null;
        }
    }
}
