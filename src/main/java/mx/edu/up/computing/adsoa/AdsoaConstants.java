package mx.edu.up.computing.adsoa;

/** Parámetros de diseño del proyecto final; todos se pueden sobrescribir por CLI. */
public final class AdsoaConstants {

    /** Mínimo de acuses por operación (foliado) y de células vivas por servicio (autorrecuperación). */
    public static final int DEFAULT_MIN = 3;

    /** Espera de acuses y resultado antes de reintentar la misma operación (mismo evento). */
    public static final long RETRY_TIMEOUT_MS = 8_000L;

    /** Reintentos antes de enviar la alerta al monitor. */
    public static final int MAX_RETRIES = 3;

    /** Latido de cada célula y vigencia del latido. */
    public static final long HEARTBEAT_MS = 1_000L;
    public static final long HEARTBEAT_LEASE_MS = 4_000L;

    /** Autorrecuperación: retraso base, ventana aleatoria (sembrada por la huella) y paso por rango. */
    public static final long HEAL_BASE_DELAY_MS = 1_500L;
    public static final long HEAL_RANDOM_WINDOW_MS = 2_000L;
    public static final long HEAL_RANK_STEP_MS = 2_500L;

    /** Tras emitir un reclamo, espera antes de clonar por si llega uno de huella menor. */
    public static final long CLONE_CLAIM_GRACE_MS = 800L;

    /** Vigencia de un reclamo: si el clon no late en este tiempo, el hueco vuelve a contar. */
    public static final long CLONE_CLAIM_TTL_MS = 20_000L;

    private AdsoaConstants() {
    }
}
