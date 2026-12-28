package mx.visor.dvr;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Set;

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

    /** Acepta la direccion como se copia del navegador: http://192.168.1.108/ */
    static String limpiar(String s) { return s.trim().replaceFirst("^(?i)[a-z]+://", "").replaceFirst("[/:?].*$", ""); }
}
