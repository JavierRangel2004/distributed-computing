package mx.edu.up.computing.adsoa;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ServiceRuntimeTest {
    @TempDir Path temp;

    @Test
    void cargaSumaDesdeJarExterno() throws Exception {
        Path repo = ServiceJarBuilder.buildAll(Path.of("servicios/src"), temp.resolve("repo"));
        ServiceRuntime.Result result = ServiceRuntime.run(repo, "SUM", 10, 5);
        assertTrue(result.success(), result.error());
        assertEquals(15.0, result.value().doubleValue());
    }

    @Test
    void informaDivisionEntreCero() throws Exception {
        Path repo = ServiceJarBuilder.buildAll(Path.of("servicios/src"), temp.resolve("repo"));
        ServiceRuntime.Result result = ServiceRuntime.run(repo, "DIV", 10, 0);
        assertFalse(result.success());
        assertNull(result.value());
        assertEquals("División entre cero", result.error());
    }

    @Test
    void servicioNoEstaEnClasspathDeLaCelula() throws Exception {
        ServiceJarBuilder.buildAll(Path.of("servicios/src"), temp.resolve("repo"));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("servicio.Suma"));
    }
}
