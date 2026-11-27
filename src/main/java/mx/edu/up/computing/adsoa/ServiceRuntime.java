package mx.edu.up.computing.adsoa;

import java.net.URLClassLoader;
import java.net.URLConnection;
import java.nio.file.Path;
import java.util.jar.JarFile;

/** Carga aislada por ejecución: ningún objeto del servicio se conserva. */
public final class ServiceRuntime {
    private ServiceRuntime() { }

    public record Result(Double value, String error, long elapsedMs) {
        public boolean success() { return error == null; }
    }

    public static Result run(Path servicesDir, String service, double a, double b) {
        long start = System.nanoTime();
        Double value = null;
        String error = null;
        URLConnection.setDefaultUseCaches("jar", false);
        try {
            Path path = servicesDir.resolve(service + ".jar");
            String className;
            try (JarFile jar = new JarFile(path.toFile())) {
                if (jar.getManifest() == null) throw new IllegalArgumentException("Jar sin manifiesto");
                className = jar.getManifest().getMainAttributes().getValue(Microservicio.MANIFEST_ATTRIBUTE);
                if (className == null || className.isBlank()) {
                    throw new IllegalArgumentException("Falta Microservicio-Class en el manifiesto");
                }
            }
            try (URLClassLoader loader = new URLClassLoader(new java.net.URL[]{path.toUri().toURL()},
                    Microservicio.class.getClassLoader())) {
                Microservicio instance = loader.loadClass(className).asSubclass(Microservicio.class)
                        .getDeclaredConstructor().newInstance();
                if (!service.equals(instance.nombre())) {
                    throw new IllegalArgumentException("El jar no corresponde al servicio " + service);
                }
                value = instance.ejecutar(a, b);
                if (!Double.isFinite(value)) throw new ArithmeticException("Resultado no finito");
            }
        } catch (Exception | LinkageError failure) {
            value = null;
            Throwable cause = failure;
            while (cause.getCause() != null) cause = cause.getCause();
            error = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        }
        return new Result(value, error, (System.nanoTime() - start) / 1_000_000L);
    }
}
