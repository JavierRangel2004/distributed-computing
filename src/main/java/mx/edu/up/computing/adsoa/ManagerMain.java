package mx.edu.up.computing.adsoa;

import javax.swing.SwingUtilities;
import java.awt.GraphicsEnvironment;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;

/** Arranque del gestor Swing o del monitor sin ventana para la demostración. */
public final class ManagerMain {
    private ManagerMain() { }

    public static void main(String[] args) throws Exception {
        String host = "127.0.0.1";
        int nodePort = 6101;
        int controlPort = 0;
        Path repository = Path.of("runtime/servicios-repo");
        boolean headless = false;
        for (int i = 0; i < args.length; i++) {
            String option = args[i];
            if ("--headless".equals(option)) {
                headless = true;
                continue;
            }
            if ("--help".equals(option)) {
                System.out.println("Gestor: --node-host 127.0.0.1 --node-port 6101 [--repo runtime/servicios-repo] [--control-port 7300] [--headless]");
                System.out.println("Control: ping | status | install/remove/disable/enable SUM N1-C1,N2-C1 | distribute");
                return;
            }
            if (i + 1 >= args.length) throw new IllegalArgumentException("Falta valor para " + option);
            String value = args[++i];
            switch (option) {
                case "--node-host" -> host = value;
                case "--node-port" -> nodePort = port(value);
                case "--repo" -> repository = Path.of(value);
                case "--control-port" -> controlPort = port(value);
                default -> throw new IllegalArgumentException("Opción desconocida: " + option);
            }
        }
        ManagerClient client = new ManagerClient(host, nodePort, repository);
        Runtime.getRuntime().addShutdownHook(new Thread(client::close, "adsoa-gestor-cierre"));
        client.start();
        if (controlPort != 0) ControlPort.start(controlPort, "GESTOR", line -> control(client, line));
        if (headless || GraphicsEnvironment.isHeadless()) {
            System.out.println("[GESTOR] Monitor sin ventana · célula " + Huella.corta(client.huella()));
            try { System.out.println("[GESTOR] " + client.ping().summary()); }
            catch (IllegalStateException e) { System.err.println("[GESTOR] " + e.getMessage()); }
            new CountDownLatch(1).await();
        } else {
            SwingUtilities.invokeLater(() -> {
                com.formdev.flatlaf.FlatDarkLaf.setup();
                ManagerUi ui = new ManagerUi(client);
                ui.setVisible(true);
                ui.consult();
            });
        }
    }

    static String control(ManagerClient client, String line) {
        if (line == null || line.isBlank()) return "ERROR Indique ping, status, distribute o una orden de servicio";
        String[] parts = line.trim().split("\\s+");
        try {
            switch (parts[0].toLowerCase(Locale.ROOT)) {
                case "ping":
                    return client.ping().summary();
                case "status":
                    return client.topology().summary() + ", enlace=" + (client.isConnected() ? "ACTIVO" : "CAÍDO")
                            + ", eventos=" + client.events().size();
                case "distribute":
                    client.ping();
                    return client.distribute();
                case "replace":
                    if (parts.length != 4) return "ERROR Uso: replace SUM N1-C1,N2-C1 v2";
                    var replacementTargets = client.resolveNames(parts[2]);
                    String replacement = client.replace(parts[1], replacementTargets, parts[3]);
                    return "OK sustitución enviada a " + replacementTargets.size()
                            + " células; evento=" + replacement + "; espere SVC_RESULT por célula";
                case "install", "remove", "disable", "enable":
                    if (parts.length != 3) return "ERROR Uso: " + parts[0] + " SUM N1-C1,N2-C1";
                    var targets = client.resolveNames(parts[2]);
                    String event = switch (parts[0].toLowerCase(Locale.ROOT)) {
                        case "install" -> client.install(parts[1], targets);
                        case "remove" -> client.remove(parts[1], targets);
                        case "disable" -> client.disable(parts[1], targets);
                        case "enable" -> client.enable(parts[1], targets);
                        default -> throw new IllegalStateException("Orden inválida");
                    };
                    return "OK orden enviada a " + targets.size() + " células; evento=" + event + "; espere SVC_RESULT por célula";
                default:
                    return "ERROR Orden desconocida: " + parts[0];
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "ERROR Consulta interrumpida";
        } catch (Exception e) {
            return "ERROR " + e.getMessage();
        }
    }

    private static int port(String value) {
        int result = Integer.parseInt(value);
        if (result < 1 || result > 65535) throw new IllegalArgumentException("Puerto fuera de rango: " + value);
        return result;
    }
}
