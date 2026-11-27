package mx.edu.up.computing.adsoa;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HexFormat;

/**
 * Huellas y eventos del protocolo de foliado.
 *
 * <p>La huella identifica a una célula en todo el sistema y se genera sin pedir
 * folio a nadie: SHA-256 de datos de hardware (nombre del equipo, MAC), del
 * proceso (PID, reloj de alta resolución), de la carpeta de la célula y de 16
 * bytes aleatorios seguros. Dos células, aun en el mismo equipo y carpeta,
 * difieren por PID, reloj y azar. Se compara como texto hexadecimal: «menor
 * huella» es el orden lexicográfico, que coincide con el numérico porque todas
 * miden 64 caracteres.</p>
 *
 * <p>El evento identifica una operación: SHA-256 de la huella de la GUI, un
 * consecutivo local y el reloj. Se genera una sola vez por operación y se
 * conserva en cada reintento.</p>
 */
public final class Huella {

    private static final SecureRandom RANDOM = new SecureRandom();

    private Huella() {
    }

    /** Huella nueva para una célula cuya carpeta es {@code home} (puede ser null). */
    public static String nueva(String home) {
        StringBuilder sb = new StringBuilder();
        sb.append(hostName()).append('|').append(firstMac()).append('|')
                .append(ProcessHandle.current().pid()).append('|')
                .append(System.nanoTime()).append('|')
                .append(home == null ? "-" : home).append('|');
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        sb.append(HexFormat.of().formatHex(salt));
        return sha256(sb.toString());
    }

    /** Evento único de una operación emitida por la GUI {@code guiHuella}. */
    public static String evento(String guiHuella, long consecutivo) {
        return sha256(guiHuella + "|" + consecutivo + "|" + System.nanoTime() + "|" + System.currentTimeMillis());
    }

    /** Primeros 12 caracteres, para mostrar en pantallas y bitácoras. */
    public static String corta(String huella) {
        if (huella == null) {
            return "-";
        }
        return huella.length() <= 12 ? huella : huella.substring(0, 12);
    }

    public static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 no disponible", e);
        }
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "host-desconocido";
        }
    }

    private static String firstMac() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                byte[] mac = ni.getHardwareAddress();
                if (mac != null && mac.length > 0 && !ni.isLoopback()) {
                    return HexFormat.of().formatHex(mac);
                }
            }
        } catch (Exception ignored) {
            // sin MAC visible: la huella sigue siendo única por PID, reloj y azar
        }
        return "sin-mac";
    }
}
