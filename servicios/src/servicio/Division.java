package servicio;

import mx.edu.up.computing.adsoa.Microservicio;

public final class Division implements Microservicio {
    public String nombre() { return "DIV"; }
    public double ejecutar(double a, double b) {
        if (b == 0) throw new ArithmeticException("División entre cero");
        return a / b;
    }
}
