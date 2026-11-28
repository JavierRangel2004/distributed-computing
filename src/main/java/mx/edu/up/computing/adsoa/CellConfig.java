package mx.edu.up.computing.adsoa;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.TreeMap;

/**
 * Configuración en disco de una célula ({@code <home>/cell.json}).
 *
 * <p>Declara qué servicios puede ejecutar la célula y si están activos. Una
 * célula madre arranca con {@code servicios} vacío. Se reescribe de forma
 * atómica (archivo temporal + move) en cada alta, baja o cambio de estado.</p>
 */
public final class CellConfig {

    public static final String FILE = "cell.json";
    public static final String ACTIVO = "ACTIVO";
    public static final String INACTIVO = "INACTIVO";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public String id;
    public String nodeId;
    public String nodeHost = "127.0.0.1";
    public int nodePort;
    /** Mínimo de células vivas por servicio para la autorrecuperación. */
    public int minVivas = AdsoaConstants.DEFAULT_MIN;
    /** Servicio → ACTIVO | INACTIVO. */
    public Map<String, String> servicios = new TreeMap<>();
    /** Servicio → versión validada del JAR instalado. */
    public Map<String, String> versiones = new TreeMap<>();

    public static CellConfig load(Path home) throws IOException {
        String json = Files.readString(home.resolve(FILE), StandardCharsets.UTF_8);
        CellConfig c = GSON.fromJson(json, CellConfig.class);
        if (c.servicios == null) c.servicios = new TreeMap<>();
        else c.servicios = new TreeMap<>(c.servicios);
        if (c.versiones == null) c.versiones = new TreeMap<>();
        else c.versiones = new TreeMap<>(c.versiones);
        return c;
    }

    public synchronized void save(Path home) throws IOException {
        Files.createDirectories(home);
        Path tmp = home.resolve(FILE + ".tmp");
        Files.writeString(tmp, GSON.toJson(this), StandardCharsets.UTF_8);
        Files.move(tmp, home.resolve(FILE), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public synchronized boolean isActive(String service) {
        return ACTIVO.equals(servicios.get(service));
    }

    public synchronized Map<String, String> snapshot() {
        return new TreeMap<>(servicios);
    }

    public synchronized Map<String, String> versionSnapshot() {
        return new TreeMap<>(versiones);
    }

    /** Metadatos visibles sin modificar los estados usados por la recuperación. */
    public synchronized String versionText() {
        return "versiones=" + String.join(",", versiones.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue()).toList());
    }
}
