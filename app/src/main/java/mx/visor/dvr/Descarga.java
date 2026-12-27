package mx.visor.dvr;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.Arrays;
import java.util.Locale;

/**
 * Baja una grabacion por HTTP tan rapido como la mande el DVR y entrega sus cuadros.
 * Llega en el formato de Dahua: cada cuadro trae "DHAV", tipo, largo y su fecha exacta. No usa nada de Android.
 */
class Descarga {
    private final Dvr dvr;
    private volatile HttpURLConnection con;
    private volatile boolean fin;

    Descarga(Dvr d) { dvr = d; }

    void cerrar() {
        fin = true;
        HttpURLConnection c = con;
        if (c != null) c.disconnect();
    }

    /** Los tiempos que entrega cuentan desde el segundo "desde". Al acabar lanza EOFException; Dvr.Error si no se puede. */
    void bajar(Grabaciones.Dia dia, int desde, int hasta, Rtsp.Salida salida) throws IOException {
        String uri = "/cgi-bin/loadfile.cgi?action=startLoad&channel=" + dia.canal + "&startTime=" + fecha(dia.hora(desde))
            + "&endTime=" + fecha(dia.hora(hasta)) + "&subtype=0";
        con = dvr.pedir(uri);
        try {
            if (fin) throw new EOFException();
            int cod = con.getResponseCode();
            if (cod != 200) throw new Dvr.Error("El DVR no permite descargar (" + cod + ")");
            con.setReadTimeout(12000);
            leer(new DataInputStream(new BufferedInputStream(con.getInputStream(), 65536)), desde, salida);
        } finally { con.disconnect(); }
    }

    private static String fecha(String h) { // 2026_12_24_10_00_00
        String[] p = h.split("_");
        return p[0] + "-" + p[1] + "-" + p[2] + "%20" + p[3] + ":" + p[4] + ":" + p[5];
    }

    private static int le(byte[] b, int i, int n) { int r = 0; while (n-- > 0) r = r << 8 | b[i + n] & 255; return r; }

    private void leer(DataInputStream in, int desde, Rtsp.Salida salida) throws IOException {
        byte[] h = new byte[24];
        byte[] sps = null, pps = null, vps = null;
        boolean h265 = false, conFormato = false, hubo = false;
        long previo = -1, ms = 0, primera = 0;
        int msAntes = 0, buscados = 0;
        while (!fin) {
            // Busca la marca, por si hay algo antes o entre los cuadros
            int c = 0;
            while (c != 0x44484156) { // "DHAV"
                int x = in.read();
                if (x < 0) {
                    if (!hubo) throw new Dvr.Error("El DVR no mandó la grabación");
                    throw new EOFException("Fin de la grabación");
                }
                c = c << 8 | x;
                if (!hubo && ++buscados > 1 << 20) throw new Dvr.Error("Formato de grabación desconocido");
            }
            in.readFully(h, 4, 12);
            int tipo = h[4] & 255, largo = le(h, 12, 4);
            if (largo < 24 || largo > 16 << 20) continue; // no era un cuadro
            if (tipo == 0xF1) { saltar(in, largo - 16); continue; }
            in.readFully(h, 16, 8);
            int extra = h[22] & 255, datos = largo - 8 - 24 - extra;
            if (datos <= 0) { saltar(in, Math.max(0, largo - 24)); continue; }
            saltar(in, extra);
            if (tipo != 0xFD && tipo != 0xFC) { saltar(in, datos + 8); continue; } // audio y otros
            byte[] b = new byte[datos];
            in.readFully(b);
            saltar(in, 8); // "dhav" y el largo
            hubo = true;
            // Tiempo: segundos de la fecha, afinados con el contador de milisegundos
            int f = le(h, 16, 4), cuenta = le(h, 20, 2);
            long seg = (f >> 12 & 31) * 3600 + (f >> 6 & 63) * 60 + (f & 63);
            if (previo < 0) { primera = seg; ms = 0; }
            else {
                ms += cuenta - msAntes & 0xFFFF;
                long real = (seg - primera + 86400) % 86400 * 1000;
                if (Math.abs(ms - real) > 2000) ms = real; // hueco en la grabacion
            }
            previo = seg;
            msAntes = cuenta;
            long us = Math.max(0, ((primera - desde + 43200 + 86400) % 86400 - 43200) * 1000 + ms) * 1000;
            boolean clave = tipo == 0xFD;
            if (clave) {
                int[] n = nals(b);
                if (n.length == 0) continue;
                if (!conFormato) h265 = (b[n[0]] & 31) != 7 && (b[n[0]] & 31) != 9 && (b[n[0]] >> 1 & 63) >= 32;
                byte[] antes = sps;
                for (int i = 0; i < n.length; i += 2) {
                    int t = h265 ? b[n[i]] >> 1 & 63 : b[n[i]] & 31;
                    byte[] q = t == (h265 ? 33 : 7) || t == (h265 ? 34 : 8) || (h265 && t == 32) ? Arrays.copyOfRange(b, n[i], n[i + 1]) : null;
                    if (q == null) continue;
                    if (t == (h265 ? 33 : 7)) sps = q; else if (t == (h265 ? 34 : 8)) pps = q; else vps = q;
                }
                if (sps == null || pps == null || (h265 && vps == null)) continue;
                if (!conFormato || !Arrays.equals(antes, sps)) {
                    int[] d = Sps.medidas(sps, h265);
                    if (h265) salida.formato(true, Rtsp.unir(vps, sps, pps), null, d[0], d[1]);
                    else salida.formato(false, Rtsp.unir(sps), Rtsp.unir(pps), d[0], d[1]);
                    conFormato = true;
                }
            }
            if (conFormato) salida.cuadro(b, b.length, us, clave);
        }
        throw new EOFException();
    }

    private static void saltar(DataInputStream in, int n) throws IOException {
        while (n > 0) {
            int k = in.skipBytes(n);
            if (k <= 0) { in.readByte(); k = 1; }
            n -= k;
        }
    }

    /** Inicio y fin de cada unidad del cuadro. */
    private static int[] nals(byte[] b) {
        int[] r = new int[64];
        int k = 0;
        for (int i = 0; i + 3 < b.length && k < 62; i++)
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1) {
                if (k > 0) r[k - 1] = i > 0 && b[i - 1] == 0 ? i - 1 : i;
                r[k++] = i + 3;
                r[k++] = b.length;
                i += 2;
            }
        return Arrays.copyOf(r, k);
    }
}
