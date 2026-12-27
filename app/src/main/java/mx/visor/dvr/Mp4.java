package mx.visor.dvr;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;

/** Copia un MP4 indicando con que proporcion debe verse, sin tocar el video. No usa nada de Android. */
class Mp4 {
    private final int sarH, sarV, anchoVisible;
    private boolean puesto;

    private Mp4(int h, int v, int ancho) { sarH = h; sarV = v; anchoVisible = ancho; }

    /** proporcion: ancho entre alto antes de girar; 0 deja el archivo como esta. */
    static void copiar(File f, OutputStream o, int ancho, int alto, float proporcion) throws IOException {
        RandomAccessFile r = new RandomAccessFile(f, "r");
        try {
            long largo = r.length(), moov = -1, mdat = -1;
            int tam = 0;
            for (long p = 0; p + 8 <= largo; ) {
                r.seek(p);
                long n = r.readInt() & 0xFFFFFFFFL;
                int tipo = r.readInt();
                if (n == 1) n = r.readLong();
                if (n == 0) n = largo - p;
                if (n < 8) break;
                if (tipo == 0x6D6F6F76 && n < 64 << 20) { moov = p; tam = (int) n; }
                if (tipo == 0x6D646174 && mdat < 0) mdat = p;
                p += n;
            }
            if (proporcion <= 0 || moov < 0) { pasar(r, o, 0, largo); return; }
            int h = Math.round(proporcion * 9) * alto, v = 9 * ancho, a = h, b = v;
            while (b != 0) { int t = a % b; a = b; b = t; }
            Mp4 m = new Mp4(h / a, v / a, Math.round(proporcion * alto));
            byte[] viejo = new byte[tam];
            r.seek(moov);
            r.readFully(viejo);
            byte[] nuevo = m.caja(viejo, 0, tam);
            if (nuevo.length != tam && moov < mdat) correr(nuevo, 8, nuevo.length, nuevo.length - tam);
            pasar(r, o, 0, moov);
            o.write(nuevo);
            pasar(r, o, moov + tam, largo);
        } finally { r.close(); }
    }

    private static void pasar(RandomAccessFile r, OutputStream o, long de, long a) throws IOException {
        byte[] b = new byte[65536];
        r.seek(de);
        while (de < a) {
            int k = r.read(b, 0, (int) Math.min(b.length, a - de));
            if (k <= 0) throw new IOException("Archivo incompleto");
            o.write(b, 0, k);
            de += k;
        }
    }

    private static int entero(byte[] b, int i) { return (b[i] & 255) << 24 | (b[i + 1] & 255) << 16 | (b[i + 2] & 255) << 8 | b[i + 3] & 255; }

    private static void entero(byte[] b, int i, int v) { b[i] = (byte) (v >> 24); b[i + 1] = (byte) (v >> 16); b[i + 2] = (byte) (v >> 8); b[i + 3] = (byte) v; }

    private static String tipo(byte[] b, int i) { return new String(new char[] {(char) b[i + 4], (char) b[i + 5], (char) b[i + 6], (char) b[i + 7]}); }

    /** Donde empiezan las cajas de adentro; 0 si no interesa. */
    private static int adentro(String t) {
        if (t.equals("moov") || t.equals("trak") || t.equals("mdia") || t.equals("minf") || t.equals("stbl")) return 8;
        if (t.equals("stsd")) return 16;
        if (t.equals("avc1") || t.equals("avc3") || t.equals("hvc1") || t.equals("hev1")) return 86;
        return 0;
    }

    private byte[] caja(byte[] b, int i, int n) throws IOException {
        String t = tipo(b, i);
        int d = adentro(t);
        ByteArrayOutputStream s = new ByteArrayOutputStream(n + 16);
        if (d == 0 || d > n) {
            s.write(b, i, n);
            byte[] r = s.toByteArray();
            if (t.equals("pasp") && n == 16) { entero(r, 8, sarH); entero(r, 12, sarV); puesto = true; }
            if (t.equals("tkhd") && entero(r, n - 8) != 0) entero(r, n - 8, anchoVisible << 16);
            return r;
        }
        boolean video = d == 86;
        if (video) puesto = false;
        s.write(b, i, d);
        int p = i + d;
        while (p + 8 <= i + n) {
            int k = entero(b, p);
            if (k < 8 || p + k > i + n) break;
            s.write(caja(b, p, k));
            p += k;
        }
        s.write(b, p, i + n - p);
        if (video && !puesto) {
            DataOutputStream o = new DataOutputStream(s);
            o.writeInt(16);
            o.writeBytes("pasp");
            o.writeInt(sarH);
            o.writeInt(sarV);
        }
        byte[] r = s.toByteArray();
        entero(r, 0, r.length);
        return r;
    }

    /** El indice crecio y esta antes del video: las posiciones se recorren lo mismo. */
    private static void correr(byte[] b, int i, int fin, int cuanto) {
        while (i + 8 <= fin) {
            int n = entero(b, i);
            if (n < 8 || i + n > fin) return;
            String t = tipo(b, i);
            if (t.equals("stco")) for (int k = 0; k < entero(b, i + 12); k++) entero(b, i + 16 + k * 4, entero(b, i + 16 + k * 4) + cuanto);
            else if (t.equals("co64")) for (int k = 0; k < entero(b, i + 12); k++) {
                int q = i + 16 + k * 8;
                long v = ((long) entero(b, q) << 32 | entero(b, q + 4) & 0xFFFFFFFFL) + cuanto;
                entero(b, q, (int) (v >> 32));
                entero(b, q + 4, (int) v);
            } else if (adentro(t) == 8) correr(b, i + 8, i + n, cuanto);
            i += n;
        }
    }
}
