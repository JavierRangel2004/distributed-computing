package mx.edu.up.computing.adsoa;

import java.awt.Dimension;
import java.awt.Window;

/** Posición y tamaño opcionales de una ventana: {@code -Dadsoa.bounds=x,y,ancho,alto} (lo usa el lanzador). */
final class WindowBounds {

    private WindowBounds() {
    }

    static void apply(Window window) {
        String raw = System.getProperty("adsoa.bounds");
        if (raw == null || raw.isBlank()) return;
        String[] p = raw.split(",");
        if (p.length != 4) return;
        try {
            int x = Integer.parseInt(p[0].trim()), y = Integer.parseInt(p[1].trim());
            int w = Integer.parseInt(p[2].trim()), h = Integer.parseInt(p[3].trim());
            window.setMinimumSize(new Dimension(Math.min(w, 400), Math.min(h, 300)));
            window.setBounds(x, y, w, h);
            if (Boolean.getBoolean("adsoa.ontop")) window.setAlwaysOnTop(true);
        } catch (NumberFormatException ignored) {
            // valor inválido: se conserva la posición por defecto
        }
    }
}
