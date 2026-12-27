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
        float fuerza, seguro;
        int tipo, revisadas; // que se reconocio (ver Analisis) y en cuantas imagenes se busco
        Object miniatura;
    }

    static final int GLOBAL = 24; // la imagen completa se resume en GLOBAL x GLOBAL celdas
    private static final int UNION = 12; // segundos de calma que separan un suceso de otro

    final List<Suceso> sucesos = new ArrayList<Suceso>();
    private int[] zonaAntes, todoAntes;
    private float[] frecuencia; // que tan seguido cambia cada celda: un reloj o una rama no cuentan
    private float ruido = 3;
    private int vistos, segAntes = -1;
    float bruto; // parte de la zona que cambio, contando luces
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
        fuerza = bruto = 0;
        if (zonaAntes != null && zonaAntes.length == zona.length && seg - segAntes < 30) {
            float[] d = diferencias(zonaAntes, zona), g = diferencias(todoAntes, todo);
            if (frecuencia == null) frecuencia = new float[d.length];
            float umbral = Math.max(9, ruido * 4);
            int cambio = 0, utiles = 0, todoCambio = 0;
            boolean[] cosa = objetos(d, umbral, zonaAntes, zona, cols);
            for (int i = 0; i < d.length; i++) {
                boolean c = cosa[i];
                if (!inquieta(i, cols)) { utiles++; if (c) cambio++; if (d[i] > umbral) todoCambio++; }
                frecuencia[i] += ((c ? 1 : 0) - frecuencia[i]) * (vistos < 12 ? 0.15f : 0.04f);
            }
            int global = 0;
            for (float x : g) if (x > umbral) global++;
            boolean deLuz = global > g.length * 0.55f; // cambio toda la imagen: luz, vision nocturna o corte
            float parte = utiles == 0 ? 0 : (float) cambio / utiles;
            fuerza = parte;
            bruto = utiles == 0 ? 0 : (float) todoCambio / utiles;
            if (!deLuz && cambio >= 3 && parte > 0.03f) r = anotar(seg);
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

    /** De lo que cambio, solo las manchas con borde definido: las luces se desvanecen poco a poco. */
    private boolean[] objetos(float[] d, float umbral, int[] a, int[] b, int cols) {
        int n = d.length, filas = n / cols;
        boolean[] r = new boolean[n], visto = new boolean[n];
        int[] pila = new int[n];
        for (int k = 0; k < n; k++) {
            if (visto[k] || d[k] <= umbral) continue;
            int hay = 0, borde = 0, firme = 0;
            visto[k] = true;
            pila[hay++] = k;
            for (int q = 0; q < hay; q++) { // pila guarda toda la mancha
                int i = pila[q], x = i % cols, y = i / cols;
                boolean orilla = false;
                for (int v = 0; v < 4; v++) {
                    int u = x + (v == 0 ? 1 : v == 1 ? -1 : 0), w = y + (v == 2 ? 1 : v == 3 ? -1 : 0);
                    if (u < 0 || w < 0 || u >= cols || w >= filas) continue; // la orilla de la zona no dice nada
                    int j = w * cols + u;
                    if (d[j] <= umbral) orilla = true;
                    else if (!visto[j]) { visto[j] = true; pila[hay++] = j; }
                }
                if (orilla) { borde++; if (!soloLuz(a, b, i, cols)) firme++; }
            }
            // Si llena la zona y no se le ve borde, se juzga por dentro
            boolean si = borde >= 6 ? firme >= borde * 0.4f : false;
            if (!si && hay > n * 0.5f) {
                int dentro = 0;
                for (int q = 0; q < hay; q++) if (!soloLuz(a, b, pila[q], cols)) dentro++;
                si = dentro > hay * 0.4f;
            }
            if (si) for (int q = 0; q < hay; q++) r[pila[q]] = true;
        }
        return r;
    }

    /**
     * Una luz aclara u oscurece pero conserva la textura; algo que pasa enfrente la tapa. Se ajusta el brillo
     * de antes al de ahora alrededor de la celda y se ve cuanto queda sin explicar.
     */
    private boolean soloLuz(int[] a, int[] b, int i, int cols) {
        return explica(a, b, i, cols) && explica(b, a, i, cols); // que llegue algo y que se vaya cuentan igual
    }

    private boolean explica(int[] a, int[] b, int i, int cols) {
        if (Math.max(a[i], b[i]) > 244 * 4) return true; // deslumbrada: no hay textura que comparar
        int x = i % cols, y = i / cols, filas = a.length / cols;
        int x0 = Math.max(0, x - 2), x1 = Math.min(cols - 1, x + 2), y0 = Math.max(0, y - 2), y1 = Math.min(filas - 1, y + 2);
        int w = x1 - x0 + 1, h = y1 - y0 + 1, n = w * h;
        float cu = (x0 + x1) / 2f, cv = (y0 + y1) / 2f, ma = 0, mb = 0, au = 0, av = 0, bu = 0, bv = 0, uu = 0, vv = 0;
        for (int v = y0; v <= y1; v++)
            for (int u = x0; u <= x1; u++) {
                float p = a[v * cols + u] / 4f, q = b[v * cols + u] / 4f, du = u - cu, dv = v - cv;
                ma += p; mb += q; au += p * du; av += p * dv; bu += q * du; bv += q * dv; uu += du * du; vv += dv * dv;
            }
        ma /= n; mb /= n;
        au /= Math.max(1, uu); bu /= Math.max(1, uu); av /= Math.max(1, vv); bv /= Math.max(1, vv);
        // Sin la inclinacion suave de la luz queda la textura del piso, la pared o lo que haya
        float saa = 0, sbb = 0, sab = 0;
        for (int v = y0; v <= y1; v++)
            for (int u = x0; u <= x1; u++) {
                float p = a[v * cols + u] / 4f - ma - au * (u - cu) - av * (v - cv), q = b[v * cols + u] / 4f - mb - bu * (u - cu) - bv * (v - cv);
                saa += p * p; sbb += q * q; sab += p * q;
            }
        saa /= n; sbb /= n; sab /= n;
        float g = saa < 0.5f ? 1 : Math.max(0.2f, Math.min(5, sab / saa)); // cuanto se aclaro
        float resto = sbb - 2 * g * sab + g * g * saa; // lo que la luz no explica
        float limite = Math.max(4, ruido * 1.5f) * Math.max(1, Math.min(2.5f, Math.max(g, (mb + 8) / (ma + 8))));
        return resto < limite * limite;
    }

    /** Celda que cambia casi siempre, o que esta junto a una: los numeros vecinos de un reloj tambien cambian. */
    private boolean inquieta(int i, int cols) {
        int x = i % cols, y = i / cols, filas = frecuencia.length / cols;
        for (int b = Math.max(0, y - 1); b <= Math.min(filas - 1, y + 1); b++)
            for (int a = Math.max(0, x - 2); a <= Math.min(cols - 1, x + 2); a++) if (frecuencia[b * cols + a] >= 0.45f) return true;
        return false;
    }

    Suceso anotar(int seg) {
        Suceso u = sucesos.isEmpty() ? null : sucesos.get(sucesos.size() - 1);
        if (u == null || seg - u.fin > UNION) {
            u = new Suceso();
            u.ini = segAntes >= 0 && segAntes <= seg ? segAntes : seg;
            synchronized (sucesos) { sucesos.add(u); }
        }
        u.fin = seg;
        return u;
    }
}
