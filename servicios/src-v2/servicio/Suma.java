package servicio;

import mx.edu.up.computing.adsoa.Microservicio;

/** Segunda versión intercambiable de la suma, con el mismo contrato aritmético. */
public final class Suma implements Microservicio {
    @Override public String nombre() { return "SUM"; }
    @Override public String version() { return "2"; }
    @Override public double ejecutar(double a, double b) { return a + b; }
}
