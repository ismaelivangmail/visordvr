package mx.visor.dvr;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/** Encuentra cual de los DVR guardados esta en esta red. No usa nada de Android. */
class Buscador {
    static boolean responde(Dvr d, int ms) {
        Socket s = new Socket();
        try { s.connect(new InetSocketAddress(d.host, d.rtsp), ms); return true; }
        catch (IOException e) { return false; }
        finally { try { s.close(); } catch (IOException e) { /* da igual */ } }
    }

    /**
     * Prueba en el orden dado y devuelve el primero que acepta la cuenta. Pregunta a todos a la vez quien esta,
     * para no esperar al que quedo en otra casa. A los que rechazan la clave los agrega a "rechazados" y no insiste.
     */
    static Dvr elegir(final List<Dvr> l, Set<String> rechazados, final int ms) throws IOException {
        final boolean[] esta = new boolean[l.size()];
        Thread[] h = new Thread[l.size()];
        for (int i = 0; i < h.length; i++) {
            final int n = i;
            h[i] = new Thread() { @Override public void run() { esta[n] = responde(l.get(n), ms); } };
            h[i].start();
        }
        IOException mal = null;
        for (int i = 0; i < h.length; i++) {
            Dvr d = l.get(i);
            if (rechazados.contains(d.host)) continue;
            try { h[i].join(); } catch (InterruptedException e) { throw new Dvr.Error("Cancelado"); }
            if (!esta[i]) continue;
            try { new Rtsp(d).probar(); return d; }
            catch (Dvr.ErrorClave e) {
                rechazados.add(d.host);
                mal = new Dvr.ErrorClave(d.titulo() + ": " + e.getMessage());
            } catch (IOException e) { if (!(mal instanceof Dvr.ErrorClave)) mal = e; }
        }
        if (mal != null) throw mal;
        throw new Dvr.Error(l.size() == 1 ? "No encontré tu DVR (" + l.get(0).host + ") en esta red. Revisa que estés en su Wi-Fi."
            : "No encontré ninguno de tus DVR en esta red. Revisa que estés en el Wi-Fi de uno de ellos.");
    }

    // ---------- Buscar en la red ----------
    static class Hallado { String host; boolean dahua, rtsp; }
    interface Avance { boolean sigue(int porcentaje); }

    /** Direccion de este equipo en el Wi-Fi o cable; null si solo hay datos moviles. */
    static Inet4Address miDireccion() {
        Inet4Address r = null;
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback()) continue;
                String s = n.getName();
                if (!s.startsWith("wlan") && !s.startsWith("eth") && !s.startsWith("en")) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress() && (r == null || s.startsWith("wlan"))) r = (Inet4Address) a;
            }
        } catch (IOException e) { /* sin red */ }
        return r;
    }

    /** Recorre las 254 direcciones vecinas de "yo". Un DVR Dahua atiende el puerto 37777; el video, el RTSP. */
    static List<Hallado> enRed(Inet4Address yo, final int rtsp, final Avance av) {
        final byte[] b = yo.getAddress();
        final String base = (b[0] & 255) + "." + (b[1] & 255) + "." + (b[2] & 255) + ".";
        final int propio = b[3] & 255;
        final AtomicInteger sigue = new AtomicInteger(1), hechos = new AtomicInteger();
        final Hallado[] r = new Hallado[255];
        Thread[] h = new Thread[48];
        for (int i = 0; i < h.length; i++) {
            h[i] = new Thread() {
                @Override public void run() {
                    int n;
                    while ((n = sigue.getAndIncrement()) < 255) {
                        if (n != propio) r[n] = mirar(base + n, rtsp);
                        if (!av.sigue(hechos.incrementAndGet() * 100 / 254)) return;
                    }
                }
            };
            h[i].start();
        }
        for (Thread t : h) try { t.join(); } catch (InterruptedException e) { break; }
        List<Hallado> l = new ArrayList<Hallado>();
        for (int v = 0; v < 2; v++) for (Hallado q : r) if (q != null && q.dahua == (v == 0)) l.add(q); // primero los Dahua
        return l;
    }

    private static boolean abierto(String host, int puerto) {
        Socket s = new Socket();
        try { s.connect(new InetSocketAddress(host, puerto), 900); return true; }
        catch (IOException e) { return false; }
        finally { try { s.close(); } catch (IOException e) { /* da igual */ } }
    }

    private static Hallado mirar(String host, int rtsp) {
        Hallado q = new Hallado();
        q.host = host;
        q.rtsp = abierto(host, rtsp);
        q.dahua = abierto(host, 37777) || (q.rtsp && saludo(host, rtsp));
        return q.rtsp || q.dahua ? q : null;
    }

    /** Pregunta sin dar usuario ni clave: Dahua se presenta con "Login to ..." */
    private static boolean saludo(String host, int rtsp) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, rtsp), 1500);
            s.setSoTimeout(1500);
            s.getOutputStream().write(("DESCRIBE rtsp://" + host + ":" + rtsp + "/cam/realmonitor?channel=1&subtype=1 RTSP/1.0\r\nCSeq: 1\r\nAccept: application/sdp\r\n\r\n").getBytes("US-ASCII"));
            byte[] b = new byte[2048];
            int n = 0, k;
            while (n < b.length && (k = s.getInputStream().read(b, n, b.length - n)) > 0) {
                n += k;
                if (new String(b, 0, n, "ISO-8859-1").contains("\r\n\r\n")) break;
            }
            return new String(b, 0, n, "ISO-8859-1").contains("\"Login to ");
        } catch (IOException e) { return false; }
        finally { try { s.close(); } catch (IOException e) { /* da igual */ } }
    }

    /** Acepta la direccion como se copia del navegador: http://192.168.1.108/ */
    static String limpiar(String s) { return s.trim().replaceFirst("^(?i)[a-z]+://", "").replaceFirst("[/:?].*$", ""); }
}
