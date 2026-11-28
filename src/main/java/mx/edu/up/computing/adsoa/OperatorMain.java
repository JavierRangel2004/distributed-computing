package mx.edu.up.computing.adsoa;

import mx.edu.up.computing.ads.AdsService;

import javax.swing.SwingUtilities;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/** Arranque gráfico o sin pantalla de una célula GUI y su control local opcional. */
public final class OperatorMain {
    private OperatorMain() { }

    /** Ventana de la GUI (null sin pantalla); la usan los comandos front/back del control local. */
    private static volatile OperatorUi window;

    public static void main(String[] args) throws Exception {
        Map<String, String> options = parse(args);
        if (options.containsKey("help")) {
            System.out.println("OperatorMain --name GUI1 --node-host 127.0.0.1 --node-port 6101 "
                    + "[--min 3 | --min SUM=3,DIV=2] [--retry-ms 8000] [--control-port 7201] [--x 0 --y 0] [--headless]");
            return;
        }
        String name = options.getOrDefault("name", "GUI1");
        String host = options.getOrDefault("node-host", "127.0.0.1");
        int port = port(options.getOrDefault("node-port", "6101"));
        OperatorClient client = new OperatorClient(name, host, port);
        EnumMap<AdsService, Integer> minimums = minimums(options.getOrDefault("min", "3"));
        minimums.forEach(client::setMinimum);
        if (options.containsKey("retry-ms")) {
            client.setRetryPolicy(Long.parseLong(options.get("retry-ms")), AdsoaConstants.MAX_RETRIES);
        }
        Integer controlPort = options.containsKey("control-port") ? port(options.get("control-port")) : null;
        Integer x = options.containsKey("x") ? Integer.parseInt(options.get("x")) : null;
        Integer y = options.containsKey("y") ? Integer.parseInt(options.get("y")) : null;
        Runtime.getRuntime().addShutdownHook(new Thread(client::close, "adsoa-cierre-" + name));
        if (controlPort != null) ControlPort.start(controlPort, name, line -> control(client, line));
        if (options.containsKey("headless")) {
            client.start();
            new CountDownLatch(1).await();
        } else {
            SwingUtilities.invokeLater(() -> {
                com.formdev.flatlaf.FlatLightLaf.setup();
                OperatorUi ui = new OperatorUi(client);
                if (x != null || y != null) ui.setLocation(x == null ? 0 : x, y == null ? 0 : y);
                ui.setVisible(true);
                window = ui;
                client.start();
            });
        }
    }

    private static String control(OperatorClient client, String line) {
        String[] words = line.trim().split("\\s+");
        String command = words[0].toLowerCase(Locale.ROOT);
        if ("status".equals(command) && words.length == 1) return client.summary();
        if ("last".equals(command) && words.length == 1) return client.last();
        if (("front".equals(command) || "back".equals(command)) && words.length == 1) {
            OperatorUi ui = window;
            if (ui == null) return "ERROR sin ventana";
            boolean front = "front".equals(command);
            SwingUtilities.invokeLater(() -> {
                ui.setAlwaysOnTop(front);
                if (front) ui.toFront(); else ui.toBack();
            });
            return "OK " + command;
        }
        if ("op".equals(command) && words.length == 4) {
            return "OK evento=" + client.enqueue(service(words[1]), Double.parseDouble(words[2]), Double.parseDouble(words[3]));
        }
        if ("burst".equals(command) && words.length == 3) {
            AdsService service = service(words[1]);
            int count = Integer.parseInt(words[2]);
            if (count < 1) throw new IllegalArgumentException("Cantidad mayor que cero requerida");
            StringBuilder events = new StringBuilder("OK eventos=");
            for (int i = 0; i < count; i++) {
                if (i != 0) events.append(',');
                events.append(client.enqueue(service, 10 + i, 5 + i));
            }
            return events.toString();
        }
        if ("min".equals(command) && words.length == 3) {
            AdsService service = service(words[1]);
            client.setMinimum(service, Integer.parseInt(words[2]));
            return "OK " + service + " mínimo=" + client.minimum(service);
        }
        return "ERROR Comandos: op SUM 10 5 | burst SUM 5 | min SUM 3 | status | last | front | back";
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> options = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String option = args[i];
            if (!option.startsWith("--")) throw new IllegalArgumentException("Opción inválida: " + option);
            String key = option.substring(2);
            switch (key) {
                case "headless", "help" -> options.put(key, "true");
                case "name", "node-host", "node-port", "min", "retry-ms", "control-port", "x", "y" -> {
                    if (++i >= args.length || args[i].startsWith("--")) {
                        throw new IllegalArgumentException("Falta valor para " + option);
                    }
                    options.put(key, args[i]);
                }
                default -> throw new IllegalArgumentException("Opción desconocida: " + option);
            }
        }
        return options;
    }

    private static EnumMap<AdsService, Integer> minimums(String text) {
        EnumMap<AdsService, Integer> result = new EnumMap<>(AdsService.class);
        for (AdsService service : AdsService.values()) result.put(service, AdsoaConstants.DEFAULT_MIN);
        if (!text.contains("=")) {
            int minimum = positive(text);
            result.replaceAll((service, previous) -> minimum);
        } else {
            for (String setting : text.split(",", -1)) {
                String[] pair = setting.split("=", -1);
                if (pair.length != 2) throw new IllegalArgumentException("Mínimo inválido: " + setting);
                result.put(service(pair[0]), positive(pair[1]));
            }
        }
        return result;
    }

    private static AdsService service(String text) { return AdsService.valueOf(text.trim().toUpperCase(Locale.ROOT)); }
    private static int positive(String text) {
        int value = Integer.parseInt(text.trim());
        if (value < 1) throw new IllegalArgumentException("Se requiere un entero mayor que cero");
        return value;
    }
    private static int port(String text) {
        int value = positive(text);
        if (value > 65535) throw new IllegalArgumentException("Puerto fuera de rango: " + value);
        return value;
    }
}
