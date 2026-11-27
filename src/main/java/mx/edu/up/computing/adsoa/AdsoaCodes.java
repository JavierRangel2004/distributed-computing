package mx.edu.up.computing.adsoa;

import mx.edu.up.computing.ads.AdsMessageType;
import mx.edu.up.computing.ads.AdsService;

/**
 * Tabla de códigos de contenido numéricos del proyecto final (ADSOA).
 *
 * Las células deciden qué hacer con un mensaje solo por su código de contenido
 * (campo {@code contentCode}); el nodo nunca lo abre. El tipo
 * {@link AdsMessageType} viaja junto para la bitácora humana.
 *
 * <table>
 *   <tr><th>Código</th><th>Significado</th></tr>
 *   <tr><td>1–4</td><td>Solicitud SUM, SUB, MUL, DIV</td></tr>
 *   <tr><td>97</td><td>Confirmación de entrega del resultado (RESULT_ACK)</td></tr>
 *   <tr><td>98</td><td>Acuse de recibido (ACK)</td></tr>
 *   <tr><td>99</td><td>Resultado de una operación</td></tr>
 *   <tr><td>100 / 101 / 102</td><td>PING de topología / PONG de nodo / PONG de célula</td></tr>
 *   <tr><td>110</td><td>Latido de célula (CELL_STATUS)</td></tr>
 *   <tr><td>200–204</td><td>Alta, baja, desactivar, reactivar servicio; resultado de gestión</td></tr>
 *   <tr><td>300</td><td>Reclamo de clonación (autorrecuperación)</td></tr>
 *   <tr><td>900</td><td>Alerta al monitor</td></tr>
 * </table>
 */
public final class AdsoaCodes {

    public static final String SUM_REQ = "1";
    public static final String SUB_REQ = "2";
    public static final String MUL_REQ = "3";
    public static final String DIV_REQ = "4";
    public static final String RESULT_ACK = "97";
    public static final String ACK = "98";
    public static final String RESULT = "99";
    public static final String PING = "100";
    public static final String PONG_NODE = "101";
    public static final String PONG_CELL = "102";
    public static final String CELL_STATUS = "110";
    public static final String SVC_INSTALL = "200";
    public static final String SVC_REMOVE = "201";
    public static final String SVC_DISABLE = "202";
    public static final String SVC_ENABLE = "203";
    public static final String SVC_RESULT = "204";
    public static final String CLONE_CLAIM = "300";
    public static final String ALERT = "900";

    private AdsoaCodes() {
    }

    /** Código de contenido de la solicitud de un servicio aritmético. */
    public static String requestCode(AdsService service) {
        return switch (service) {
            case SUM -> SUM_REQ;
            case SUB -> SUB_REQ;
            case MUL -> MUL_REQ;
            case DIV -> DIV_REQ;
        };
    }

    /** Servicio de un código de solicitud, o {@code null} si no es solicitud. */
    public static AdsService serviceOfRequestCode(String code) {
        if (code == null) {
            return null;
        }
        return switch (code) {
            case SUM_REQ -> AdsService.SUM;
            case SUB_REQ -> AdsService.SUB;
            case MUL_REQ -> AdsService.MUL;
            case DIV_REQ -> AdsService.DIV;
            default -> null;
        };
    }

    /** Código de contenido numérico que corresponde a un tipo ADSOA. */
    public static String codeOf(AdsMessageType type) {
        return switch (type) {
            case SUM_REQ -> SUM_REQ;
            case SUB_REQ -> SUB_REQ;
            case MUL_REQ -> MUL_REQ;
            case DIV_REQ -> DIV_REQ;
            case SUM_RES, SUB_RES, MUL_RES, DIV_RES -> RESULT;
            case RESULT_ACK -> RESULT_ACK;
            case ACK -> ACK;
            case PING -> PING;
            case PONG_NODE -> PONG_NODE;
            case PONG_CELL -> PONG_CELL;
            case CELL_STATUS -> CELL_STATUS;
            case SVC_INSTALL -> SVC_INSTALL;
            case SVC_REMOVE -> SVC_REMOVE;
            case SVC_DISABLE -> SVC_DISABLE;
            case SVC_ENABLE -> SVC_ENABLE;
            case SVC_RESULT -> SVC_RESULT;
            case CLONE_CLAIM -> CLONE_CLAIM;
            case ALERT -> ALERT;
            default -> type.name();
        };
    }
}
