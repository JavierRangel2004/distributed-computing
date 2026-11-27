package servicio;

import mx.edu.up.computing.adsoa.Microservicio;

public final class Suma implements Microservicio {
    public String nombre() { return "SUM"; }
    public double ejecutar(double a, double b) { return a + b; }
}
