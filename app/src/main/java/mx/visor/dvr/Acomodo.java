package mx.visor.dvr;

import java.util.List;

/** Reparte las camaras en la cuadricula: x, y, ancho y alto en cuadros. No usa nada de Android. */
class Acomodo {
    int columnas, filas;
    int[][] celdas;

    /** vertical: girada 90 o 270; doble: ocupa dos cuadros. */
    static Acomodo de(boolean[] vertical, boolean[] doble) {
        int[][] tamanos = {{1, 1}, {2, 1}, {2, 2}, {3, 2}, {3, 3}, {4, 3}, {4, 4}, {5, 4}, {6, 5}, {8, 6}, {10, 8}, {12, 12}};
        for (int[] t : tamanos) {
            Acomodo a = new Acomodo();
            a.columnas = t[0];
            a.filas = t[1];
            if (a.empacar(vertical, doble)) return a;
        }
        throw new IllegalStateException();
    }

    private boolean empacar(boolean[] vertical, boolean[] doble) {
        int n = vertical.length;
        celdas = new int[n][];
        boolean[][] ocupado = new boolean[columnas][filas];
        int[] w = new int[n], h = new int[n];
        for (int i = 0; i < n; i++) {
            w[i] = doble[i] && !vertical[i] ? Math.min(2, columnas) : 1;
            h[i] = doble[i] && vertical[i] ? Math.min(2, filas) : 1;
        }
        for (int i = n - 1; i >= 0; i--) // las altas, a la derecha
            if (h[i] > 1) {
                for (int y = 0; y < filas && celdas[i] == null; y++)
                    for (int x = columnas - 1; x >= 0 && celdas[i] == null; x--) poner(ocupado, i, x, y, w[i], h[i]);
                if (celdas[i] == null) return false;
            }
        for (int ancho = 2; ancho > 0; ancho--)
            for (int i = 0; i < n; i++)
                if (h[i] == 1 && w[i] == ancho) {
                    for (int y = 0; y < filas && celdas[i] == null; y++)
                        for (int x = 0; x < columnas && celdas[i] == null; x++) poner(ocupado, i, x, y, w[i], 1);
                    if (celdas[i] == null) return false;
                }
        return true;
    }

    private void poner(boolean[][] o, int i, int x, int y, int w, int h) {
        if (x + w > columnas || y + h > filas) return;
        for (int a = x; a < x + w; a++) for (int b = y; b < y + h; b++) if (o[a][b]) return;
        for (int a = x; a < x + w; a++) for (int b = y; b < y + h; b++) o[a][b] = true;
        celdas[i] = new int[] {x, y, w, h};
    }

    /** Bordes de las columnas en pixeles; las que solo tienen camaras altas se ajustan a su ancho. */
    int[] bordes(int ancho, int alto, List<Float> aspectos, boolean[] vertical) {
        float[] c = new float[columnas];
        boolean[] angosta = new boolean[columnas];
        int cuantas = 0, alta = Math.min(2, filas);
        float medida = 0;
        for (int x = 0; x < columnas; x++) {
            boolean hay = false, todas = true;
            float m = 0;
            for (int i = 0; i < celdas.length; i++) {
                int[] q = celdas[i];
                if (x < q[0] || x >= q[0] + q[2]) continue;
                hay = true;
                todas &= q[2] == 1 && vertical[i] && q[3] == alta;
                m = Math.max(m, (float) alto * alta / filas * aspectos.get(i));
            }
            if (hay && todas) { angosta[x] = true; cuantas++; medida = Math.max(medida, m); }
        }
        float igual = (float) ancho / columnas, a = Math.min(igual, medida);
        for (int x = 0; x < columnas; x++)
            c[x] = cuantas == 0 || cuantas == columnas ? igual : angosta[x] ? a : (ancho - a * cuantas) / (columnas - cuantas);
        int[] r = new int[columnas + 1];
        float s = 0;
        for (int x = 0; x < columnas; x++) { s += c[x]; r[x + 1] = Math.round(s); }
        return r;
    }
}
