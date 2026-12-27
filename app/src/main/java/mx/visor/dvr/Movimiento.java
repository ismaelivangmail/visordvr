package mx.visor.dvr;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Decide si algo se movio en una zona comparando imagenes separadas por un par de segundos.
 * Trabaja con el brillo promedio de celdas pequenas. No usa nada de Android.
 */
class Movimiento {
    static class Suceso {
        int ini, fin;
        float fuerza;
        Object miniatura;
    }

    static final int GLOBAL = 24; // la imagen completa se resume en GLOBAL x GLOBAL celdas
    private static final int UNION = 12; // segundos de calma que separan un suceso de otro

    final List<Suceso> sucesos = new ArrayList<Suceso>();
    private int[] zonaAntes, todoAntes;
    private float[] frecuencia; // que tan seguido cambia cada celda: un reloj o una rama no cuentan
    private float ruido = 3;
    private int vistos, segAntes = -1;
    float fuerza; // parte de la zona que cambio en la ultima imagen

    /** Brillo promedio de cada celda de un rectangulo de la imagen. */
    static int[] muestrear(ByteBuffer y, int fila, int paso, int x0, int y0, int x1, int y1, int cols, int filas) {
        int[] r = new int[cols * filas];
        int base = y.position();
        for (int j = 0; j < filas; j++)
            for (int i = 0; i < cols; i++) {
                int a = x0 + (x1 - x0) * i / cols, b = Math.max(a + 1, x0 + (x1 - x0) * (i + 1) / cols);
                int c = y0 + (y1 - y0) * j / filas, d = Math.max(c + 1, y0 + (y1 - y0) * (j + 1) / filas);
                int px = Math.max(1, (b - a) / 6), py = Math.max(1, (d - c) / 6), suma = 0, n = 0;
                for (int v = c; v < d; v += py) for (int u = a; u < b; u += px) { suma += y.get(base + v * fila + u * paso) & 255; n++; }
                r[j * cols + i] = suma * 4 / n; // con dos bits mas de precision
            }
        return r;
    }

    /** Cuantas celdas cambiaron, descontando el cambio de luz parejo. */
    private static float[] diferencias(int[] a, int[] b) {
        int n = a.length;
        int[] orden = new int[n];
        for (int i = 0; i < n; i++) orden[i] = b[i] - a[i];
        java.util.Arrays.sort(orden);
        int luz = orden[n / 2];
        float[] d = new float[n];
        for (int i = 0; i < n; i++) d[i] = Math.abs(b[i] - a[i] - luz) / 4f;
        return d;
    }

    /** Procesa una imagen. Devuelve el suceso en curso si hubo movimiento, o null. */
    Suceso cuadro(int seg, int[] zona, int cols, int[] todo) {
        Suceso r = null;
        if (zonaAntes != null && zonaAntes.length == zona.length && seg - segAntes < 30) {
            float[] d = diferencias(zonaAntes, zona), g = diferencias(todoAntes, todo);
            if (frecuencia == null) frecuencia = new float[d.length];
            float umbral = Math.max(9, ruido * 4);
            int cambio = 0, utiles = 0;
            for (int i = 0; i < d.length; i++) {
                boolean c = d[i] > umbral;
                if (!inquieta(i, cols)) { utiles++; if (c) cambio++; }
                frecuencia[i] += ((c ? 1 : 0) - frecuencia[i]) * (vistos < 12 ? 0.15f : 0.04f);
            }
            int global = 0;
            for (float x : g) if (x > umbral) global++;
            boolean deLuz = global > g.length * 0.55f; // cambio toda la imagen: luz, vision nocturna o corte
            float parte = utiles == 0 ? 0 : (float) cambio / utiles;
            fuerza = parte;
            if (!deLuz && cambio >= 3 && parte > 0.03f) r = anotar(seg, parte);
            if (!deLuz && parte < 0.02f) { // aprende cuanto varia la imagen sin que pase nada
                float[] o = d.clone();
                java.util.Arrays.sort(o);
                ruido += (Math.min(12, o[o.length * 9 / 10]) - ruido) * 0.05f;
            }
            vistos++;
        }
        zonaAntes = zona;
        todoAntes = todo;
        segAntes = seg;
        return r;
    }

    /** Celda que cambia casi siempre, o que esta junto a una: los numeros vecinos de un reloj tambien cambian. */
    private boolean inquieta(int i, int cols) {
        int x = i % cols, y = i / cols, filas = frecuencia.length / cols;
        for (int b = Math.max(0, y - 1); b <= Math.min(filas - 1, y + 1); b++)
            for (int a = Math.max(0, x - 2); a <= Math.min(cols - 1, x + 2); a++) if (frecuencia[b * cols + a] >= 0.45f) return true;
        return false;
    }

    private Suceso anotar(int seg, float fuerza) {
        Suceso u = sucesos.isEmpty() ? null : sucesos.get(sucesos.size() - 1);
        if (u == null || seg - u.fin > UNION) {
            u = new Suceso();
            u.ini = Math.max(0, segAntes);
            synchronized (sucesos) { sucesos.add(u); }
        }
        u.fin = seg;
        return u;
    }
}
