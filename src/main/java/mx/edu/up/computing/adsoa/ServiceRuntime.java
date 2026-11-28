package mx.edu.up.computing.adsoa;

import java.net.URLClassLoader;
import java.net.URLConnection;
import java.nio.file.Path;
import java.util.jar.JarFile;

/** Carga aislada por ejecución: ningún objeto del servicio se conserva. */
public final class ServiceRuntime {
    private ServiceRuntime() { }

    public record Result(Double value, String error, long elapsedMs, String version, String steps) {
        public boolean success() { return error == null; }
    }

    /** Valida el candidato sin ejecutar aritmética ni conservar su cargador. */
    public static String validate(Path path, String service) throws Exception {
        URLConnection.setDefaultUseCaches("jar", false);
        String className = serviceClass(path);
        try (URLClassLoader loader = loader(path)) {
            Microservicio instance = load(loader, className, service);
            return instance.version();
        }
    }

    private static String serviceClass(Path path) throws Exception {
        try (JarFile jar = new JarFile(path.toFile())) {
            if (jar.getManifest() == null) throw new IllegalArgumentException("Jar sin manifiesto");
            String name = jar.getManifest().getMainAttributes().getValue(Microservicio.MANIFEST_ATTRIBUTE);
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Falta Microservicio-Class en el manifiesto");
            }
            return name;
        }
    }

    private static URLClassLoader loader(Path path) throws Exception {
        return new URLClassLoader(new java.net.URL[]{path.toUri().toURL()},
                Microservicio.class.getClassLoader());
    }

    private static Microservicio load(URLClassLoader loader, String className, String service) throws Exception {
        Microservicio instance = loader.loadClass(className).asSubclass(Microservicio.class)
                .getDeclaredConstructor().newInstance();
        if (!service.equals(instance.nombre())) {
            throw new IllegalArgumentException("El jar no corresponde al servicio " + service);
        }
        if (instance.version() == null || !instance.version().matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("Versión del microservicio inválida");
        }
        return instance;
    }

    public static Result run(Path servicesDir, String service, double a, double b) {
        long start = System.nanoTime();
        Double value = null;
        String error = null;
        String version = null;
        StringBuilder steps = new StringBuilder("LOCALIZA ").append(service).append(".jar");
        URLConnection.setDefaultUseCaches("jar", false);
        try {
            Path path = servicesDir.resolve(service + ".jar");
            steps.append(" → VALIDA");
            String className = serviceClass(path);
            try (URLClassLoader loader = loader(path)) {
                Microservicio instance = load(loader, className, service);
                version = instance.version();
                steps.append(" → CARGA ").append(service).append(" v").append(version);
                steps.append(" → EJECUTA");
                value = instance.ejecutar(a, b);
                if (!Double.isFinite(value)) throw new ArithmeticException("Resultado no finito");
            } finally {
                steps.append(" → DESCARGA ").append(service);
                if (version != null) steps.append(" v").append(version);
            }
        } catch (Exception | LinkageError failure) {
            value = null;
            Throwable cause = failure;
            while (cause.getCause() != null) cause = cause.getCause();
            error = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        }
        return new Result(value, error, (System.nanoTime() - start) / 1_000_000L, version, steps.toString());
    }
}
