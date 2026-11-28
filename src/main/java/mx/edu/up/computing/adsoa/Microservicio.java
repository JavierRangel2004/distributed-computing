package mx.edu.up.computing.adsoa;

/**
 * Contrato de un microservicio ADSOA (protocolo 4).
 *
 * <p>Cada operación vive fuera del ejecutable de la célula, en un {@code .jar}
 * propio dentro de la carpeta {@code servicios/} de esa célula. El manifiesto
 * del jar declara la clase con el atributo {@value #MANIFEST_ATTRIBUTE}. La
 * célula carga el jar con un cargador de clases nuevo al recibir el código de
 * contenido, ejecuta, cierra el cargador y suelta toda referencia, de modo que
 * la clase queda descargable y nada del servicio permanece en memoria.</p>
 */
public interface Microservicio {

    /** Atributo del manifiesto con el nombre completo de la clase del servicio. */
    String MANIFEST_ATTRIBUTE = "Microservicio-Class";

    /** Nombre del servicio (SUM, SUB, MUL, DIV). */
    String nombre();

    /** Versión del gen activo; los servicios originales son versión 1. */
    default String version() { return "1"; }

    /**
     * Ejecuta la operación.
     *
     * @throws ArithmeticException si la operación no está definida (p. ej. división entre cero)
     */
    double ejecutar(double a, double b);
}
