package mx.edu.up.computing.adsoa;

/** Crea y arranca una célula nueva con un único servicio. */
public interface Cloner {
    String cloneService(String service, CellRegistry.CellInfo targetNode, String cloneName)
            throws java.io.IOException;
}
