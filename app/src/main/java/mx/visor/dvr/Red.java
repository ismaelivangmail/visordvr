package mx.visor.dvr;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Ejecuta YOLOX-Nano (Megvii, licencia Apache 2.0) para reconocer personas, vehiculos y animales.
 * Motor minimo escrito para esta app: no necesita librerias. No usa nada de Android.
 */
class Red {
    static class Objeto { int clase; float seguro, x, y, w, h; } // en pixeles de la imagen que se le dio

    private static class Plano { // canales, alto, ancho
        final int c, h, w;
        final float[] d;
        Plano(int c, int h, int w) { this.c = c; this.h = h; this.w = w; d = new float[c * h * w]; }
    }

    private static class Paso {
        int tipo, salida, canales, k, salto, orilla, grupos;
        int[] entradas;
        float[] suma, peso;
    }

    private final Paso[] pasos;
    private final int[] salidas, ultimo; // en que paso se usa cada resultado por ultima vez
    private final int hilos;
    private final ExecutorService grupo;
    private final float[] tabla = new float[4097]; // x * sigmoide(x), de -10 a 10

    Red(InputStream archivo, int hilos) throws IOException {
        this.hilos = hilos;
        grupo = Executors.newFixedThreadPool(hilos);
        DataInputStream in = new DataInputStream(new BufferedInputStream(archivo, 65536));
        try {
            if (in.readInt() != 0x56524544) throw new IOException("Modelo desconocido");
            ultimo = new int[in.readUnsignedShort()];
            pasos = new Paso[in.readUnsignedShort()];
            for (int n = 0; n < pasos.length; n++) {
                Paso p = pasos[n] = new Paso();
                p.tipo = in.readUnsignedByte();
                if (p.tipo == 8) {
                    p.salida = in.readUnsignedShort();
                    p.entradas = new int[in.readUnsignedByte()];
                    for (int i = 0; i < p.entradas.length; i++) p.entradas[i] = in.readUnsignedShort();
                } else {
                    p.entradas = new int[p.tipo == 4 ? 2 : 1];
                    for (int i = 0; i < p.entradas.length; i++) p.entradas[i] = in.readUnsignedShort();
                    p.salida = in.readUnsignedShort();
                }
                if (p.tipo == 5) p.k = in.readUnsignedByte();
                if (p.tipo == 1) {
                    p.canales = in.readUnsignedShort();
                    int de = in.readUnsignedShort();
                    p.k = in.readUnsignedByte();
                    p.salto = in.readUnsignedByte();
                    p.orilla = in.readUnsignedByte();
                    p.grupos = in.readUnsignedShort();
                    float[] escala = new float[p.canales];
                    p.suma = new float[p.canales];
                    for (int i = 0; i < p.canales; i++) escala[i] = in.readFloat();
                    for (int i = 0; i < p.canales; i++) p.suma[i] = in.readFloat();
                    int porCanal = de * p.k * p.k;
                    byte[] q = new byte[p.canales * porCanal];
                    in.readFully(q);
                    p.peso = new float[q.length];
                    for (int i = 0; i < q.length; i++) p.peso[i] = q[i] * escala[i / porCanal];
                }
                for (int e : p.entradas) ultimo[e] = n;
            }
            salidas = new int[in.readUnsignedByte()];
            for (int i = 0; i < salidas.length; i++) { salidas[i] = in.readUnsignedShort(); ultimo[salidas[i]] = Integer.MAX_VALUE; }
        } finally { in.close(); }
        for (int i = 0; i < tabla.length; i++) { double x = i / 204.8 - 10; tabla[i] = (float) (x / (1 + Math.exp(-x))); }
    }

    void cerrar() { grupo.shutdownNow(); }

    /** bgr: alto x ancho en tres planos, de 0 a 255; medidas en multiplos de 32. */
    float[][] correr(float[] bgr, int alto, int ancho) {
        Plano[] t = new Plano[ultimo.length];
        t[0] = new Plano(3, alto, ancho);
        System.arraycopy(bgr, 0, t[0].d, 0, bgr.length);
        for (int n = 0; n < pasos.length; n++) {
            Paso p = pasos[n];
            Plano a = t[p.entradas[0]];
            switch (p.tipo) {
                case 1: t[p.salida] = conv(p, a); break;
                case 2: t[p.salida] = silu(a); break;
                case 3: t[p.salida] = sigmoide(a); break;
                case 4: t[p.salida] = sumar(a, t[p.entradas[1]]); break;
                case 5: t[p.salida] = maximo(a, p.k); break;
                case 6: t[p.salida] = doble(a); break;
                case 7: t[p.salida] = foco(a); break;
                default: t[p.salida] = juntar(p, t);
            }
            for (int e : p.entradas) if (ultimo[e] == n) t[e] = null;
        }
        float[][] r = new float[salidas.length][];
        for (int i = 0; i < r.length; i++) r[i] = t[salidas[i]].d;
        return r;
    }

    private interface Parte { void hacer(int de, int a); }

    private void repartir(int total, final Parte p) {
        List<Callable<Void>> l = new ArrayList<Callable<Void>>();
        for (int i = 0; i < hilos; i++) {
            final int de = total * i / hilos, a = total * (i + 1) / hilos;
            if (a > de) l.add(new Callable<Void>() { @Override public Void call() { p.hacer(de, a); return null; } });
        }
        try { for (Future<Void> f : grupo.invokeAll(l)) f.get(); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private Plano conv(final Paso p, final Plano a) {
        final int h = (a.h + 2 * p.orilla - p.k) / p.salto + 1, w = (a.w + 2 * p.orilla - p.k) / p.salto + 1;
        final Plano r = new Plano(p.canales, h, w);
        repartir(p.canales, new Parte() {
            @Override public void hacer(int de, int hasta) {
                for (int c = de; c < hasta; c++) {
                    Arrays.fill(r.d, c * h * w, (c + 1) * h * w, p.suma[c]);
                    if (p.grupos > 1) espacial(a, c, p.peso, c * p.k * p.k, p, r, c);
                    else if (p.k == 1) punto(a, p.peso, c * a.c, r, c);
                    else for (int i = 0; i < a.c; i++) espacial(a, i, p.peso, (c * a.c + i) * p.k * p.k, p, r, c);
                }
            }
        });
        return r;
    }

    /** Convolucion de 1 x 1: suma pesada de todos los canales, de cuatro en cuatro. */
    private static void punto(Plano a, float[] peso, int q, Plano r, int c) {
        int n = a.h * a.w, o = c * n, i = 0;
        float[] s = a.d, d = r.d;
        for (; i + 4 <= a.c; i += 4) {
            float w0 = peso[q + i], w1 = peso[q + i + 1], w2 = peso[q + i + 2], w3 = peso[q + i + 3];
            int p0 = i * n, p1 = p0 + n, p2 = p1 + n, p3 = p2 + n;
            for (int j = 0; j < n; j++) d[o + j] += w0 * s[p0 + j] + w1 * s[p1 + j] + w2 * s[p2 + j] + w3 * s[p3 + j];
        }
        for (; i < a.c; i++) {
            float w0 = peso[q + i];
            int p0 = i * n;
            for (int j = 0; j < n; j++) d[o + j] += w0 * s[p0 + j];
        }
    }

    private static void espacial(Plano a, int ca, float[] peso, int q, Paso p, Plano r, int cr) {
        float[] s = a.d, d = r.d;
        int base = ca * a.h * a.w, o = cr * r.h * r.w;
        for (int y = 0; y < r.h; y++)
            for (int ky = 0; ky < p.k; ky++) {
                int sy = y * p.salto - p.orilla + ky;
                if (sy < 0 || sy >= a.h) continue;
                for (int kx = 0; kx < p.k; kx++) {
                    float f = peso[q + ky * p.k + kx];
                    int corre = kx - p.orilla, x0 = 0, x1 = r.w;
                    while (x0 * p.salto + corre < 0) x0++;
                    while (x1 > x0 && (x1 - 1) * p.salto + corre >= a.w) x1--;
                    int e = base + sy * a.w + corre, g = o + y * r.w;
                    if (p.salto == 1) for (int x = x0; x < x1; x++) d[g + x] += f * s[e + x];
                    else for (int x = x0; x < x1; x++) d[g + x] += f * s[e + x * p.salto];
                }
            }
    }

    private Plano silu(final Plano a) {
        final Plano r = new Plano(a.c, a.h, a.w);
        repartir(a.d.length, new Parte() {
            @Override public void hacer(int de, int hasta) {
                for (int i = de; i < hasta; i++) {
                    float x = a.d[i];
                    if (x >= 9.99f) r.d[i] = x;
                    else if (x <= -9.99f) r.d[i] = 0;
                    else {
                        float p = (x + 10) * 204.8f;
                        int k = (int) p;
                        r.d[i] = tabla[k] + (tabla[k + 1] - tabla[k]) * (p - k);
                    }
                }
            }
        });
        return r;
    }

    private static Plano sigmoide(Plano a) {
        Plano r = new Plano(a.c, a.h, a.w);
        for (int i = 0; i < a.d.length; i++) r.d[i] = (float) (1 / (1 + Math.exp(-a.d[i])));
        return r;
    }

    private static Plano sumar(Plano a, Plano b) {
        Plano r = new Plano(a.c, a.h, a.w);
        for (int i = 0; i < a.d.length; i++) r.d[i] = a.d[i] + b.d[i];
        return r;
    }

    private static Plano maximo(Plano a, int k) {
        Plano m = new Plano(a.c, a.h, a.w), r = new Plano(a.c, a.h, a.w);
        int o = k / 2;
        for (int c = 0; c < a.c; c++)
            for (int y = 0; y < a.h; y++)
                for (int x = 0; x < a.w; x++) {
                    int b = (c * a.h + y) * a.w;
                    float v = -1e30f;
                    for (int i = Math.max(0, x - o); i <= Math.min(a.w - 1, x + o); i++) v = Math.max(v, a.d[b + i]);
                    m.d[b + x] = v;
                }
        for (int c = 0; c < a.c; c++)
            for (int y = 0; y < a.h; y++)
                for (int x = 0; x < a.w; x++) {
                    float v = -1e30f;
                    for (int i = Math.max(0, y - o); i <= Math.min(a.h - 1, y + o); i++) v = Math.max(v, m.d[(c * a.h + i) * a.w + x]);
                    r.d[(c * a.h + y) * a.w + x] = v;
                }
        return r;
    }

    private static Plano doble(Plano a) {
        Plano r = new Plano(a.c, a.h * 2, a.w * 2);
        for (int c = 0; c < a.c; c++)
            for (int y = 0; y < r.h; y++)
                for (int x = 0; x < r.w; x++) r.d[(c * r.h + y) * r.w + x] = a.d[(c * a.h + y / 2) * a.w + x / 2];
        return r;
    }

    /** Parte la imagen en cuatro de la mitad de tamano. */
    private static Plano foco(Plano a) {
        Plano r = new Plano(12, a.h / 2, a.w / 2);
        for (int c = 0; c < 12; c++) {
            int dy = c / 3 % 2, dx = c / 6; // arriba-izq, abajo-izq, arriba-der, abajo-der
            for (int y = 0; y < r.h; y++)
                for (int x = 0; x < r.w; x++) r.d[(c * r.h + y) * r.w + x] = a.d[(c % 3 * a.h + y * 2 + dy) * a.w + x * 2 + dx];
        }
        return r;
    }

    private static Plano juntar(Paso p, Plano[] t) {
        int c = 0;
        for (int e : p.entradas) c += t[e].c;
        Plano a = t[p.entradas[0]], r = new Plano(c, a.h, a.w);
        int o = 0;
        for (int e : p.entradas) { System.arraycopy(t[e].d, 0, r.d, o, t[e].d.length); o += t[e].d.length; }
        return r;
    }

    /** Que hay en la imagen. rgb: 0xRRGGBB por pixel. lado: medida a la que se reduce, multiplo de 32. */
    List<Objeto> reconocer(int[] rgb, int w, int h, int lado, float minimo) {
        float k = Math.min((float) lado / w, (float) lado / h);
        int nw = Math.max(1, Math.round(w * k)), nh = Math.max(1, Math.round(h * k));
        int aw = (nw + 31) / 32 * 32, ah = (nh + 31) / 32 * 32; // solo lo necesario: ahorra tiempo
        float[] e = new float[3 * aw * ah];
        Arrays.fill(e, 114);
        for (int y = 0; y < nh; y++) {
            float fy = Math.max(0, Math.min(h - 1, (y + 0.5f) / k - 0.5f));
            int y0 = (int) fy, y1 = Math.min(h - 1, y0 + 1);
            fy -= y0;
            for (int x = 0; x < nw; x++) {
                float fx = Math.max(0, Math.min(w - 1, (x + 0.5f) / k - 0.5f));
                int x0 = (int) fx, x1 = Math.min(w - 1, x0 + 1);
                fx -= x0;
                int a = rgb[y0 * w + x0], b = rgb[y0 * w + x1], c = rgb[y1 * w + x0], d = rgb[y1 * w + x1];
                for (int q = 0; q < 3; q++) {
                    int s = q * 8;
                    e[(q * ah + y) * aw + x] = ((a >> s & 255) * (1 - fx) + (b >> s & 255) * fx) * (1 - fy) + ((c >> s & 255) * (1 - fx) + (d >> s & 255) * fx) * fy;
                }
            }
        }
        float[][] r = correr(e, ah, aw);
        List<Objeto> l = new ArrayList<Objeto>();
        for (int i = 0; i < r.length; i++) {
            int paso = 8 << i, gw = aw / paso, gh = ah / paso, n = gw * gh;
            for (int j = 0; j < n; j++) {
                float hay = r[i][4 * n + j];
                if (hay < minimo) continue;
                int mejor = 0;
                for (int c = 1; c < 80; c++) if (r[i][(5 + c) * n + j] > r[i][(5 + mejor) * n + j]) mejor = c;
                float s = hay * r[i][(5 + mejor) * n + j];
                if (s < minimo) continue;
                Objeto o = new Objeto();
                o.clase = mejor;
                o.seguro = s;
                o.w = (float) Math.exp(r[i][2 * n + j]) * paso / k;
                o.h = (float) Math.exp(r[i][3 * n + j]) * paso / k;
                o.x = (r[i][j] + j % gw) * paso / k - o.w / 2;
                o.y = (r[i][n + j] + j / gw) * paso / k - o.h / 2;
                l.add(o);
            }
        }
        java.util.Collections.sort(l, new java.util.Comparator<Objeto>() {
            @Override public int compare(Objeto a, Objeto b) { return Float.compare(b.seguro, a.seguro); }
        });
        List<Objeto> f = new ArrayList<Objeto>();
        for (Objeto o : l) {
            boolean repetido = false;
            for (Objeto q : f) repetido |= comun(o, q.x, q.y, q.w, q.h) > 0.5f * (o.w * o.h + q.w * q.h) / 1.5f;
            if (!repetido) f.add(o);
        }
        return f;
    }

    /** Area que comparten un objeto y un rectangulo. */
    static float comun(Objeto o, float x, float y, float w, float h) {
        return Math.max(0, Math.min(o.x + o.w, x + w) - Math.max(o.x, x)) * Math.max(0, Math.min(o.y + o.h, y + h) - Math.max(o.y, y));
    }
}
