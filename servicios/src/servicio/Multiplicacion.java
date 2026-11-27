package servicio;

import mx.edu.up.computing.adsoa.Microservicio;

public final class Multiplicacion implements Microservicio {
    public String nombre() { return "MUL"; }
    public double ejecutar(double a, double b) { return a * b; }
}
