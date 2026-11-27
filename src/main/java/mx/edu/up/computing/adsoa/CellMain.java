package mx.edu.up.computing.adsoa;

import mx.edu.up.computing.ads.AdsLogger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/** Punto de entrada del ejecutable independiente de cada célula. */
public final class CellMain {
    private CellMain() { }

    public static void main(String[] args) throws Exception {
        Path home = null;
        boolean init = false;
        String id = null;
        String nodeId = null;
        String nodeHost = "127.0.0.1";
        int nodePort = 0;
        int min = AdsoaConstants.DEFAULT_MIN;
        for (int i = 0; i < args.length; i++) {
            String option = args[i];
            if ("--init".equals(option)) { init = true; continue; }
            if (i + 1 >= args.length) throw new IllegalArgumentException("Falta el valor de " + option);
            String value = args[++i];
            switch (option) {
                case "--home" -> home = Path.of(value).toAbsolutePath().normalize();
                case "--id" -> id = value;
                case "--node-id" -> nodeId = value;
                case "--node-host" -> nodeHost = value;
                case "--node-port" -> nodePort = Integer.parseInt(value);
                case "--min" -> min = Integer.parseInt(value);
                default -> throw new IllegalArgumentException("Opción desconocida: " + option);
            }
        }
        if (home == null) throw new IllegalArgumentException("Uso: CellMain --home <carpeta> [--init --id N1-C1 --node-id N1 --node-port 6101]");
        if (!Files.exists(home.resolve(CellConfig.FILE)) && init) {
            if (id == null || id.isBlank() || nodeId == null || nodeId.isBlank()
                    || nodePort < 1 || nodePort > 65535 || min < 1) {
                throw new IllegalArgumentException("Para inicializar se requieren --id, --node-id y --node-port válidos");
            }
            CellConfig config = new CellConfig();
            config.id = id;
            config.nodeId = nodeId;
            config.nodeHost = nodeHost;
            config.nodePort = nodePort;
            config.minVivas = min;
            config.save(home);
        }
        CellConfig config = CellConfig.load(home);
        if (config.id == null || config.id.isBlank() || config.nodeId == null || config.nodeHost == null
                || config.nodePort < 1 || config.nodePort > 65535 || config.minVivas < 1) {
            throw new IllegalArgumentException("Configuración inválida en " + home.resolve(CellConfig.FILE));
        }
        Cell cell = new Cell(home, config);
        Path pid = home.resolve("celula.pid");
        String ownPid = Long.toString(ProcessHandle.current().pid());
        Files.writeString(pid, ownPid + "\n", StandardCharsets.UTF_8);
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                cell.stop();
                if (Files.exists(pid) && Files.readString(pid).trim().equals(ownPid)) Files.deleteIfExists(pid);
            } catch (Exception failure) {
                new AdsLogger("CELULA " + config.id).error("FIN", "No se pudo limpiar el cierre", failure);
            } finally { stopped.countDown(); }
        }, "cierre-celula"));
        cell.start();
        stopped.await();
    }
}
