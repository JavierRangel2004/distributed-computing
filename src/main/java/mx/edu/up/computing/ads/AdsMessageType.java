package mx.edu.up.computing.ads;

/**
 * Tipos de mensaje del protocolo ADS.
 * HELLO_*: declaración de rol (NODE, GUI, SERVER) y metadatos de identidad.
 * ADVERTISE: anuncio periódico del servicio prestado por una célula servidor
 *   con UUID único de instancia por arranque y expiración original.
 * SUM_REQ/SUM_RES, SUB_*, MUL_*, DIV_*: códigos de contenido del PDF oficial.
 * GOODBYE: cierre ordenado de una conexión.
 *
 * Proyecto final (ADSOA, paquete {@code mx.edu.up.computing.adsoa}); el código de
 * contenido numérico de cada tipo vive en {@code AdsoaCodes}:
 * ACK: acuse de recibido de una célula (persistió el evento antes de acusar).
 * CELL_STATUS: latido de una célula con su huella y sus servicios.
 * CLONE_CLAIM: una célula reclama clonar un servicio caído (autorrecuperación).
 * PING / PONG_NODE / PONG_CELL: consulta de topología del gestor.
 * SVC_INSTALL / SVC_REMOVE / SVC_DISABLE / SVC_ENABLE / SVC_RESULT: gestión de microservicios.
 * ALERT: alerta de una GUI al monitor tras agotar reintentos.
 * RESULT_ACK: la GUI confirma a la célula que aceptó su primer resultado.
 */
public enum AdsMessageType {
    HELLO_NODE,
    HELLO_GUI,
    HELLO_SERVER,
    HELLO_ACK,
    ADVERTISE,
    SUM_REQ,
    SUM_RES,
    SUB_REQ,
    SUB_RES,
    MUL_REQ,
    MUL_RES,
    DIV_REQ,
    DIV_RES,
    GOODBYE,
    ERROR,
    ACK,
    CELL_STATUS,
    CLONE_CLAIM,
    PING,
    PONG_NODE,
    PONG_CELL,
    SVC_INSTALL,
    SVC_REMOVE,
    SVC_DISABLE,
    SVC_ENABLE,
    SVC_RESULT,
    ALERT,
    RESULT_ACK;

    public static AdsMessageType fromString(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Tipo nulo");
        }
        try {
            return AdsMessageType.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Tipo no reconocido: " + raw, e);
        }
    }
}