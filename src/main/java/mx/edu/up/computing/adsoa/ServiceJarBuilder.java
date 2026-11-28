package mx.edu.up.computing.adsoa;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/** Compila los fuentes externos sin incorporarlos al classpath de la célula. */
public final class ServiceJarBuilder {
    private ServiceJarBuilder() { }

    public static void main(String[] args) throws Exception {
        Path src = Path.of("servicios/src");
        Path out = Path.of("runtime/servicios-repo");
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--src" -> src = Path.of(args[++i]);
                case "--out" -> out = Path.of(args[++i]);
                default -> throw new IllegalArgumentException("Opción desconocida: " + args[i]);
            }
        }
        System.out.println("Microservicios generados en " + buildAll(src, out));
    }

    public static Path buildAll(Path src, Path out) throws Exception {
        build(src, out, "");
        Path v2 = src.resolveSibling("src-v2");
        if (Files.isDirectory(v2)) build(v2, out, "-v2");
        return out;
    }

    private static Path build(Path src, Path out, String suffix) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("Se requiere un JDK para compilar los microservicios");
        Files.createDirectories(out);
        Path classes = Files.createTempDirectory(out, ".compilacion-");
        try {
            List<Path> sources;
            try (var stream = Files.list(src.resolve("servicio"))) {
                sources = stream.filter(p -> p.toString().endsWith(".java")).sorted().toList();
            }
            if (sources.isEmpty()) throw new IOException("No hay fuentes en " + src);
            var arguments = new java.util.ArrayList<String>(List.of("-encoding", "UTF-8", "-classpath",
                    System.getProperty("java.class.path"), "-d", classes.toString()));
            sources.forEach(p -> arguments.add(p.toString()));
            int exit = compiler.run(null, System.out, System.err, arguments.toArray(String[]::new));
            if (exit != 0) throw new IOException("Falló la compilación de microservicios (código " + exit + ")");
            Set<String> built = new java.util.HashSet<>();
            try (URLClassLoader loader = new URLClassLoader(new java.net.URL[]{classes.toUri().toURL()},
                    Microservicio.class.getClassLoader())) {
                for (Path source : sources) {
                    String simple = source.getFileName().toString().replaceFirst("\\.java$", "");
                    String className = "servicio." + simple;
                    Microservicio svc = loader.loadClass(className).asSubclass(Microservicio.class)
                            .getDeclaredConstructor().newInstance();
                    String service = svc.nombre();
                    if (!Set.of("SUM", "SUB", "MUL", "DIV").contains(service) || !built.add(service)) {
                        throw new IOException("Nombre de servicio inválido o duplicado: " + service);
                    }
                    Manifest manifest = new Manifest();
                    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
                    manifest.getMainAttributes().putValue(Microservicio.MANIFEST_ATTRIBUTE, className);
                    try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(out.resolve(service + suffix + ".jar")), manifest);
                         var entries = Files.list(classes.resolve("servicio"))) {
                        for (Path entry : entries.filter(p -> {
                            String name = p.getFileName().toString();
                            return name.equals(simple + ".class") || name.startsWith(simple + "$");
                        }).sorted().toList()) {
                            jar.putNextEntry(new JarEntry("servicio/" + entry.getFileName()));
                            Files.copy(entry, jar);
                            jar.closeEntry();
                        }
                    }
                }
            }
            return out;
        } finally {
            try (var stream = Files.walk(classes)) {
                for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
