package mx.edu.up.computing.adsoa;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;

/**
 * Puerto de control local (solo 127.0.0.1) para guiar la demo grabada sin
 * tocar ratón ni teclado: cada línea de texto recibida se pasa al
 * {@code handler}, que devuelve una línea de respuesta. Es opcional
 * ({@code --control-port}); sin él las ventanas se usan solo con clics.
 */
public final class ControlPort {

    private ControlPort() {
    }

    public static void start(int port, String name, Function<String, String> handler) {
        Thread t = new Thread(() -> {
            try (ServerSocket ss = new ServerSocket(port, 10, InetAddress.getLoopbackAddress())) {
                while (!Thread.currentThread().isInterrupted()) {
                    try (Socket s = ss.accept();
                         BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                         PrintWriter out = new PrintWriter(s.getOutputStream(), true, StandardCharsets.UTF_8)) {
                        String line;
                        while ((line = in.readLine()) != null) {
                            String reply;
                            try {
                                reply = handler.apply(line.trim());
                            } catch (RuntimeException e) {
                                reply = "ERROR " + e.getMessage();
                            }
                            out.println(reply == null ? "OK" : reply);
                        }
                    } catch (IOException perClient) {
                        // cliente de control desconectado; se acepta el siguiente
                    }
                }
            } catch (IOException e) {
                System.err.println("[CONTROL] " + name + " no pudo abrir el puerto " + port + ": " + e.getMessage());
            }
        }, "adsoa-control-" + name);
        t.setDaemon(true);
        t.start();
    }
}
