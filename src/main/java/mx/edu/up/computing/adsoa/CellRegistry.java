package mx.edu.up.computing.adsoa;

import mx.edu.up.computing.ads.AdsMessage;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Vista local, construida solo con latidos (CELL_STATUS), de las células
 * vivas del sistema. No hay directorio central: cada célula arma la suya.
 */
public final class CellRegistry {

    /** Estado de una célula según su último latido. */
    public record CellInfo(String huella, String name, String nodeId, String nodeHost, int nodePort,
                           Set<String> activeServices, long lastSeen) {
    }

    private final Map<String, CellInfo> cells = new ConcurrentHashMap<>();
    private final long leaseMs;

    public CellRegistry(long leaseMs) {
        this.leaseMs = leaseMs;
    }

    /** Registra un latido CELL_STATUS (huella, originId, nodeId, host, port, servicios). */
    public void offer(AdsMessage status) {
        if (status.getHuella() == null) return;
        Set<String> active = new TreeSet<>();
        if (status.getServicios() != null) {
            status.getServicios().forEach((svc, state) -> {
                if (CellConfig.ACTIVO.equals(state)) active.add(svc);
            });
        }
        cells.put(status.getHuella(), new CellInfo(status.getHuella(), status.getOriginId(),
                status.getNodeId(), status.getHost(), status.getPort() == null ? 0 : status.getPort(),
                active, System.currentTimeMillis()));
    }

    /** Registra directamente (pruebas y la propia célula). */
    public void put(CellInfo info) {
        cells.put(info.huella(), info);
    }

    public void remove(String huella) {
        cells.remove(huella);
    }

    /** Células con latido vigente. */
    public List<CellInfo> alive() {
        long cutoff = System.currentTimeMillis() - leaseMs;
        cells.values().removeIf(c -> c.lastSeen() < cutoff);
        List<CellInfo> out = new ArrayList<>(cells.values());
        out.sort(Comparator.comparing(CellInfo::huella));
        return out;
    }

    /** Células vivas con el servicio activo, ordenadas por huella ascendente. */
    public List<CellInfo> aliveWith(String service) {
        List<CellInfo> out = new ArrayList<>();
        for (CellInfo c : alive()) {
            if (c.activeServices().contains(service)) out.add(c);
        }
        return out;
    }
}
