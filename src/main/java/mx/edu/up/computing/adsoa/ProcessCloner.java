package mx.edu.up.computing.adsoa;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** Copia exclusivamente el ejecutable y el servicio solicitado; nunca hereda datos. */
public final class ProcessCloner implements Cloner {
    private final Path myHome;
    private final CellConfig myConfig;

    public ProcessCloner(Path myHome, CellConfig myConfig) {
        this.myHome = myHome.toAbsolutePath().normalize();
        this.myConfig = myConfig;
    }

    @Override
    public String cloneService(String service, CellRegistry.CellInfo targetNode, String cloneName)
            throws IOException {
        if (!service.matches("[A-Z][A-Z0-9_]*")
                || !cloneName.matches("[A-Za-z0-9_-]+")) {
            throw new IOException("Nombre de servicio o clon inválido");
        }
        Path home = myHome.getParent().resolve(cloneName);
        // La creación exclusiva impide reutilizar datos de un clon anterior.
        Files.createDirectory(home);
        Files.createDirectory(home.resolve("servicios"));
        Files.copy(myHome.resolve("celula.jar"), home.resolve("celula.jar"));
        Files.copy(myHome.resolve("servicios").resolve(service + ".jar"),
                home.resolve("servicios").resolve(service + ".jar"));
        CellConfig config = new CellConfig();
        config.id = cloneName;
        config.nodeId = targetNode.nodeId();
        config.nodeHost = targetNode.nodeHost();
        config.nodePort = targetNode.nodePort();
        config.minVivas = myConfig.minVivas;
        config.servicios.put(service, CellConfig.ACTIVO);
        try {
            config.versiones.put(service, ServiceRuntime.validate(home.resolve("servicios").resolve(service + ".jar"), service));
        } catch (Exception | LinkageError failure) {
            throw new IOException("No se pudo validar la versión del JAR copiado para el clon", failure);
        }
        config.save(home);
        Files.createDirectory(home.resolve("logs"));

        String java = ProcessHandle.current().info().command()
                .orElseGet(() -> Path.of(System.getProperty("java.home"), "bin", "java").toString());
        List<String> command = List.of(java, "-cp", home.resolve("celula.jar").toString(),
                "mx.edu.up.computing.adsoa.CellMain", "--home", home.toString());
        if ("1".equals(System.getenv("ADSOA_CLONE_TERMINAL"))
                && System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")) {
            String shell = "cd " + shellQuote(System.getProperty("user.dir"))
                    + " && printf '%s\\n' " + shellQuote("CLON " + cloneName) + " && exec "
                    + String.join(" ", command.stream().map(ProcessCloner::shellQuote).toList())
                    // La JVM reemplaza el shell; tee termina al cerrarse la salida de Java.
                    + " > >(tee -a " + shellQuote(home.resolve("logs/celula.log").toString()) + ") 2>&1";
            // Posición de la ventana del clon: ADSOA_CLONE_SLOTS="x,y,w,h;x,y,w,h;..." (el lanzador
            // pone los huecos de las células que se van a derribar); por defecto, la fila de abajo.
            long count;
            try (var dirs = Files.list(myHome.getParent())) {
                count = Math.max(0, dirs.filter(p -> p.getFileName().toString().contains("-CLON-")).count() - 1);
            }
            // Un valor visual inválido nunca debe impedir el arranque del clon: se usa el predeterminado.
            String defaults = "756,755,189,140;945,755,189,140;1134,755,189,140;1323,755,189,140";
            int[] box;
            try {
                String[] list = System.getenv().getOrDefault("ADSOA_CLONE_SLOTS", defaults).split(";");
                box = parseBox(list[(int) (count % list.length)]);
            } catch (RuntimeException e) {
                String[] list = defaults.split(";");
                box = parseBox(list[(int) (count % list.length)]);
            }
            int x = box[0], y = box[1], w = box[2], h = box[3];
            int font;
            try {
                font = Integer.parseInt(System.getenv().getOrDefault("ADSOA_CLONE_FONT", "9").trim());
            } catch (NumberFormatException e) {
                font = 9;
            }
            String script = "tell application \"Terminal\"\n"
                    + "set t to do script \"" + shell.replace("\\", "\\\\").replace("\"", "\\\"") + "\"\n"
                    + "set w to (first window whose selected tab is t)\n"
                    + "set custom title of w to \"ADSOA CLON " + cloneName + "\"\n"
                    + "set font size of t to " + font + "\n"
                    + "set bounds of w to {" + x + ", " + y + ", " + (x + w) + ", " + (y + h) + "}\n"
                    + "end tell";
            new ProcessBuilder("osascript", "-e", script)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(home.resolve("logs/celula.log").toFile()))
                    .start().getOutputStream().close();
        } else {
            // Sesión propia (setsid vía perl, presente en macOS y Linux): el clon no
            // comparte grupo ni sesión con la célula que lo clonó y sobrevive a su caída.
            String detached = "perl -MPOSIX -e 'setsid(); exec @ARGV' "
                    + String.join(" ", command.stream().map(ProcessCloner::shellQuote).toList())
                    + " </dev/null >>" + shellQuote(home.resolve("logs/celula.log").toString()) + " 2>&1 &";
            new ProcessBuilder("/bin/sh", "-c", detached).directory(home.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start().getOutputStream().close();
        }
        return home.toString();
    }

    /** "x,y,ancho,alto" → enteros; lanza excepción si el texto no tiene cuatro números positivos. */
    private static int[] parseBox(String text) {
        String[] p = text.split(",");
        if (p.length != 4) throw new IllegalArgumentException("Hueco inválido: " + text);
        int[] box = new int[4];
        for (int i = 0; i < 4; i++) box[i] = Integer.parseInt(p[i].trim());
        if (box[2] <= 0 || box[3] <= 0) throw new IllegalArgumentException("Hueco inválido: " + text);
        return box;
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }
}
