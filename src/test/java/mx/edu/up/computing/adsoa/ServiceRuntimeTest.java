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
        assertEquals("1", result.version());
        assertEquals("LOCALIZA SUM.jar → VALIDA → CARGA SUM v1 → EJECUTA → DESCARGA SUM v1", result.steps());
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

    @Test
    void sustituyeSumaPorVersionDosSinCambiarClase() throws Exception {
        Path repo = ServiceJarBuilder.buildAll(Path.of("servicios/src"), temp.resolve("repo"));
        assertEquals("2", ServiceRuntime.validate(repo.resolve("SUM-v2.jar"), "SUM"));
        java.nio.file.Files.copy(repo.resolve("SUM-v2.jar"), repo.resolve("SUM.jar"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        ServiceRuntime.Result result = ServiceRuntime.run(repo, "SUM", 10, 5);
        assertTrue(result.success(), result.error());
        assertEquals("2", result.version());
        assertEquals(15.0, result.value());
    }

    @Test
    void rechazaNombreDistintoYManifiestoSinClase() throws Exception {
        Path repo = ServiceJarBuilder.buildAll(Path.of("servicios/src"), temp.resolve("repo"));
        assertThrows(IllegalArgumentException.class,
                () -> ServiceRuntime.validate(repo.resolve("SUB.jar"), "SUM"));
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        Path invalid = temp.resolve("invalido.jar");
        try (var jar = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(invalid), manifest)) {
            jar.flush();
        }
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> ServiceRuntime.validate(invalid, "SUM"));
        assertTrue(failure.getMessage().contains("Microservicio-Class"));
    }
}
