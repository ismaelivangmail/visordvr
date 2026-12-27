package mx.visor.dvr;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Cliente RTSP sobre TCP: pide un canal y entrega cuadros H.264/H.265 completos. No usa nada de Android. */
class Rtsp {
    interface Salida {
        /** csd: SPS y PPS (H.264) o VPS+SPS+PPS (H.265). */
        void formato(boolean h265, byte[] csd0, byte[] csd1, int ancho, int alto) throws IOException;
        void cuadro(byte[] datos, int largo, long us, boolean clave) throws IOException;
    }

    private static class Respuesta {
        int codigo;
        List<String> cabeceras = new ArrayList<String>();
        String cuerpo = "";
        String una(String n) { List<String> l = todas(n); return l.isEmpty() ? null : l.get(0); }
        List<String> todas(String n) {
            List<String> r = new ArrayList<String>();
            for (String c : cabeceras)
                if (c.regionMatches(true, 0, n + ":", 0, n.length() + 1)) r.add(c.substring(n.length() + 1).trim());
            return r;
        }
    }

    private final Dvr dvr;
    private volatile Socket s;
    private volatile boolean fin;
    private DataInputStream in;
    private int cseq, cuentaNonce;
    private String reto, sesion;
    private Salida salida;

    // Armado de cuadros
    private boolean h265, conFormato, clave;
    private byte[] vps, sps, pps;
    private final ByteArrayOutputStream cuadro = new ByteArrayOutputStream(65536), trozo = new ByteArrayOutputStream(65536);
    private long marca = -1, primera = -1, vueltas, entregada = -1;
    private boolean hayCorte, haySps, marcadorMalo;
    private int canalVideo;
    // Para el diagnostico
    private volatile String etapa = "Abriendo conexión", codec = "";
    private volatile int paquetes, otros, cuadros;
    private volatile long tipos;
    private long inicio;

    String diagnostico() {
        if (inicio == 0) return etapa;
        StringBuilder t = new StringBuilder();
        for (int i = 0; i < 64; i++) if ((tipos >> i & 1) != 0) t.append(t.length() > 0 ? "," : "").append(i);
        return etapa + " " + codec + ", paquetes " + paquetes + (otros > 0 ? " (+" + otros + " de otro canal)" : "")
            + ", tipos " + t + ", cuadros " + cuadros;
    }

    Rtsp(Dvr d) { dvr = d; }

    void cerrar() {
        fin = true;
        Socket q = s;
        if (q != null) try { q.close(); } catch (IOException e) { /* ya cerrado */ }
    }

    private void abrir() throws IOException {
        if (fin) throw new EOFException();
        s = new Socket();
        try {
            s.connect(new InetSocketAddress(dvr.host, dvr.rtsp), 6000);
        } catch (UnknownHostException e) {
            throw new Dvr.Error("No se encontró esa dirección. Revisa la IP del DVR.");
        } catch (ConnectException e) {
            throw new Dvr.Error("No se pudo conectar con " + dvr.host + ":" + dvr.rtsp + ". Revisa la IP y que estés en el mismo Wi-Fi.");
        } catch (IOException e) {
            if (fin) throw e;
            throw new Dvr.Error("El DVR no respondió en " + dvr.host + ":" + dvr.rtsp + ". Revisa la IP y que estés en el mismo Wi-Fi.");
        }
        s.setSoTimeout(10000);
        s.setTcpNoDelay(true);
        in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
        if (fin) { cerrar(); throw new EOFException(); }
    }

    private void enviar(String metodo, String uri, String extra) throws IOException {
        StringBuilder b = new StringBuilder(metodo + " " + uri + " RTSP/1.0\r\nCSeq: " + (++cseq) + "\r\nUser-Agent: VisorDVR\r\n");
        if (reto != null) b.append("Authorization: ").append(dvr.autorizacion(reto, metodo, uri, ++cuentaNonce)).append("\r\n");
        if (sesion != null) b.append("Session: ").append(sesion).append("\r\n");
        b.append(extra).append("\r\n");
        s.getOutputStream().write(b.toString().getBytes("UTF-8"));
    }

    private String linea() throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) throw new EOFException("El DVR cerró la conexión");
            if (c != '\r') b.append((char) c);
            if (b.length() > 8192) throw new Dvr.Error("El puerto " + dvr.rtsp + " respondió, pero no es RTSP.");
        }
        return b.toString();
    }

    /** Lee lo siguiente: un paquete de video (lo procesa y devuelve null) o una respuesta. */
    private Respuesta leer() throws IOException {
        int c = in.read();
        if (c < 0) throw new EOFException("El DVR cerró la conexión");
        if (c == '$') {
            int canal = in.readUnsignedByte(), n = in.readUnsignedShort();
            byte[] p = new byte[n];
            in.readFully(p);
            if (canal == canalVideo) { paquetes++; rtp(p, n); }
            else { otros++; if (grabado && canal == canalVideo + 1 && despedida(p)) throw new EOFException("Fin de la grabación"); }
            return null;
        }
        if (c == '\r' || c == '\n') return null;
        String l = (char) c + linea();
        Respuesta r = new Respuesta();
        if (l.startsWith("RTSP/")) {
            Matcher m = Pattern.compile("^RTSP/\\S+ (\\d+)").matcher(l);
            if (m.find()) r.codigo = Integer.parseInt(m.group(1));
        } else if (cseq <= 1) throw new Dvr.Error("El puerto " + dvr.rtsp + " respondió, pero no es RTSP. Revisa el puerto.");
        while (!(l = linea()).isEmpty()) r.cabeceras.add(l);
        String n = r.una("Content-Length");
        if (n != null) {
            byte[] b = new byte[Math.min(Integer.parseInt(n), 1 << 20)];
            in.readFully(b);
            r.cuerpo = new String(b, "UTF-8");
        }
        return r.codigo == 0 ? null : r; // las peticiones del servidor se ignoran
    }

    /** RTCP BYE: el DVR avisa que termino. */
    private static boolean despedida(byte[] p) {
        for (int i = 0; i + 4 <= p.length; i += 4 + ((p[i + 2] & 255) << 8 | p[i + 3] & 255) * 4)
            if ((p[i + 1] & 255) == 203) return true;
        return false;
    }

    private Respuesta pedir(String metodo, String uri, String extra) throws IOException {
        for (int intento = 0; ; intento++) {
            Respuesta r = null;
            try {
                enviar(metodo, uri, extra);
                while (r == null) r = leer();
            } catch (EOFException e) { // algunos equipos cierran tras el 401
                if (intento == 0 || reto == null || sesion != null || fin) throw e;
                s.close();
                abrir();
                enviar(metodo, uri, extra);
                while (r == null) r = leer();
            }
            if (r.codigo == 401 && intento == 0 && reto == null) {
                reto = Dvr.elegir(r.todas("WWW-Authenticate"));
                cuentaNonce = 0;
                if (reto != null) continue;
            }
            if (r.codigo == 401 || r.codigo == 403)
                throw new Dvr.ErrorClave("El DVR no aceptó el usuario o la contraseña. No insistas muchas veces: Dahua bloquea la cuenta por unos minutos.");
            return r;
        }
    }

    /** Comprueba el acceso con un solo intento de clave. */
    void probar() throws IOException {
        try {
            abrir();
            pedir("DESCRIBE", dvr.url(1, false), "Accept: application/sdp\r\n");
        } catch (SocketTimeoutException e) {
            throw new Dvr.Error("El DVR tardó demasiado en responder. Intenta otra vez.");
        } catch (Dvr.Error e) {
            throw e;
        } catch (IOException e) {
            throw new Dvr.Error("El DVR cortó la conexión. Intenta otra vez.");
        } finally { cerrar(); }
    }

    private boolean soloProbar;

    /** Si el canal manda video de verdad. Espera pocos segundos. */
    boolean tieneVideo(int canal) {
        soloProbar = true;
        Thread limite = new Thread() {
            @Override public void run() {
                try { Thread.sleep(6000); cerrar(); } catch (InterruptedException e) { /* ya termino */ }
            }
        };
        limite.start();
        try {
            reproducir(canal, false, false, new Salida() {
                @Override public void formato(boolean h, byte[] a, byte[] b, int w, int al) { }
                @Override public void cuadro(byte[] d, int n, long us, boolean k) { }
            });
        } catch (IOException e) { /* sin video */ }
        limite.interrupt();
        return paquetes >= 3;
    }

    /** Reproduce hasta que se cierre o falle. */
    void reproducir(int canal, boolean hd, boolean onvif, Salida destino) throws IOException {
        reproducir(dvr.url(canal, hd) + (onvif ? "&unicast=true&proto=Onvif" : ""), destino);
    }

    private boolean grabado, corto;
    private int escala = 1;

    /** Reproduce lo grabado entre dos segundos del dia. Al terminar lanza EOFException o SocketTimeoutException. */
    void grabacion(Grabaciones.Dia d, int desde, int hasta, int velocidad, Salida destino) throws IOException {
        grabado = true;
        escala = velocidad;
        reproducir("rtsp://" + dvr.host + ":" + dvr.rtsp + "/cam/playback?channel=" + d.canal + "&starttime=" + d.hora(desde)
            + "&endtime=" + d.hora(hasta), destino);
    }

    private void reproducir(String url, Salida destino) throws IOException {
        salida = destino;
        try {
            abrir();
            etapa = "Pidiendo el canal";
            Respuesta r = pedir("DESCRIBE", url, "Accept: application/sdp\r\n");
            if (r.codigo != 200) throw new Dvr.Error((grabado ? "No hay grabación en ese momento (" : "El DVR no entrega este canal (") + r.codigo + ")");
            String base = r.una("Content-Base");
            if (base == null) base = url;
            String control = sdp(r.cuerpo);
            String pista = control == null || control.equals("*") ? base
                : control.toLowerCase().startsWith("rtsp://") ? control : base + (base.endsWith("/") ? "" : "/") + control;
            r = pedir("SETUP", pista, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n");
            if (r.codigo != 200) throw new Dvr.Error("El DVR rechazó el video (" + r.codigo + ")");
            String via = r.una("Transport");
            if (via != null) {
                Matcher m = Pattern.compile("interleaved=(\\d+)").matcher(via);
                if (m.find()) canalVideo = Integer.parseInt(m.group(1)); // el DVR puede elegir otro
            }
            String ses = r.una("Session");
            int espera = 60;
            if (ses != null) {
                Matcher m = Pattern.compile("timeout=(\\d+)").matcher(ses);
                if (m.find()) espera = Math.max(10, Integer.parseInt(m.group(1)));
                sesion = ses.split(";")[0].trim();
            }
            r = pedir("PLAY", base, "Range: npt=0.000-\r\n" + (escala > 1 ? "Scale: " + escala + ".0\r\n" : ""));
            if (r.codigo != 200) throw new Dvr.Error("El DVR no inició el video (" + r.codigo + ")");
            long aviso = System.nanoTime();
            inicio = aviso;
            etapa = "Recibiendo";
            while (!fin) {
                r = leer();
                if (soloProbar && paquetes >= 3) break;
                if (r != null && r.codigo == 401) { // el DVR renovo el nonce
                    String n = Dvr.elegir(r.todas("WWW-Authenticate"));
                    if (n != null) { reto = n; cuentaNonce = 0; }
                }
                if (cuadros == 0 && System.nanoTime() - inicio > (grabado ? 12 : 40) * 1000000000L)
                    throw new Dvr.Error((grabado ? "No llegó la grabación. " : "Sin video reconocible. ") + diagnostico());
                if (grabado && !corto && cuadros > 0) { corto = true; s.setSoTimeout(4000); } // al acabar, algunos solo callan
                if (System.nanoTime() - aviso > espera * 400000000L) {
                    aviso = System.nanoTime();
                    enviar("GET_PARAMETER", base, "");
                }
            }
        } finally {
            Socket q = s;
            if (q != null && !q.isClosed()) {
                try { if (sesion != null) enviar("TEARDOWN", url, ""); } catch (IOException e) { /* da igual */ }
                try { q.close(); } catch (IOException e) { /* da igual */ }
            }
        }
    }

    private String sdp(String t) throws IOException {
        boolean video = false;
        String control = null, codec = null;
        for (String l : t.split("\r?\n")) {
            if (l.startsWith("m=")) {
                if (video) break;
                video = l.startsWith("m=video");
            }
            if (!video) continue;
            if (l.startsWith("a=control:")) control = l.substring(10).trim();
            if (l.startsWith("a=rtpmap:")) codec = l.substring(l.indexOf(' ') + 1).split("/")[0].trim().toUpperCase();
            if (l.startsWith("a=fmtp:")) {
                Matcher m = Pattern.compile("sprop-parameter-sets=([^;\\s]+)").matcher(l);
                if (m.find()) for (String q : m.group(1).split(",")) parametro(Dvr.deBase64(q), 0, false);
                m = Pattern.compile("sprop-(?:vps|sps|pps)=([^;\\s]+)").matcher(l);
                while (m.find()) parametro(Dvr.deBase64(m.group(1)), 0, true);
            }
        }
        if (!video) throw new Dvr.Error("Este canal no tiene video");
        if (codec == null || !(codec.equals("H264") || codec.equals("H265") || codec.equals("HEVC")))
            throw new Dvr.Error("Formato de video no compatible: " + codec);
        this.codec = codec;
        h265 = !codec.equals("H264");
        return control;
    }

    // ---------- RTP ----------
    private void rtp(byte[] p, int n) throws IOException {
        if (n < 13 || (p[0] & 0xC0) != 0x80) return;
        int i = 12 + (p[0] & 15) * 4;
        if ((p[0] & 0x10) != 0 && i + 4 <= n) i += 4 + ((p[i + 2] & 255) << 8 | p[i + 3] & 255) * 4;
        if ((p[0] & 0x20) != 0) n -= p[n - 1] & 255;
        if (i >= n) return;
        long t = (p[4] & 255L) << 24 | (p[5] & 255) << 16 | (p[6] & 255) << 8 | p[7] & 255;
        if (marca >= 0 && t != marca) entregar();
        else if (t == entregada) marcadorMalo = true; // marca el fin en cada parte, no en cada cuadro
        if (marca >= 0 && t < marca && marca - t > 0x80000000L) vueltas += 0x100000000L;
        marca = t;
        if (h265) {
            int tipo = p[i] >> 1 & 63;
            if (tipo == 48) agrupado(p, i + 2, n);
            else if (tipo == 49) {
                if (i + 3 > n) return;
                int f = p[i + 2];
                if ((f & 0x80) != 0) { trozo.reset(); trozo.write(p[i] & 0x81 | (f & 63) << 1); trozo.write(p[i + 1]); }
                fragmento(p, i + 3, n, (f & 0x40) != 0);
            } else nal(p, i, n - i);
        } else {
            int tipo = p[i] & 31;
            if (tipo == 24) agrupado(p, i + 1, n);
            else if (tipo == 28) {
                if (i + 2 > n) return;
                int f = p[i + 1];
                if ((f & 0x80) != 0) { trozo.reset(); trozo.write(p[i] & 0xE0 | f & 31); }
                fragmento(p, i + 2, n, (f & 0x40) != 0);
            } else if (tipo < 24) nal(p, i, n - i);
        }
        if ((p[1] & 0x80) != 0 && !marcadorMalo && hayCorte) { entregar(); entregada = t; }
    }

    private void agrupado(byte[] p, int i, int n) {
        while (i + 2 <= n) {
            int k = (p[i] & 255) << 8 | p[i + 1] & 255;
            i += 2;
            if (k == 0 || i + k > n) return;
            nal(p, i, k);
            i += k;
        }
    }

    private void fragmento(byte[] p, int i, int n, boolean ultimo) {
        if (trozo.size() == 0) return; // se perdio el inicio
        trozo.write(p, i, n - i);
        if (ultimo) {
            byte[] b = trozo.toByteArray();
            trozo.reset();
            nal(b, 0, b.length);
        }
    }

    private static final byte[] INICIO = {0, 0, 0, 1};

    private void nal(byte[] p, int i, int n) {
        if (n < 2) return;
        int tipo = h265 ? p[i] >> 1 & 63 : p[i] & 31;
        if (h265 ? tipo >= 32 && tipo <= 34 : tipo == 7 || tipo == 8) {
            byte[] b = new byte[n];
            System.arraycopy(p, i, b, 0, n);
            parametro(b, tipo, h265);
        }
        tipos |= 1L << tipo;
        if (h265 ? tipo >= 16 && tipo <= 21 : tipo == 5) clave = true;
        if (!h265 && tipo == 7) haySps = true;
        if (h265 ? tipo < 32 : tipo >= 1 && tipo <= 5) hayCorte = true;
        cuadro.write(INICIO, 0, 4);
        cuadro.write(p, i, n);
    }

    private void parametro(byte[] b, int tipo, boolean hevc) {
        if (b.length < 4) return;
        tipo = hevc ? b[0] >> 1 & 63 : b[0] & 31;
        if (hevc ? tipo == 33 : tipo == 7) {
            if (sps != null && !java.util.Arrays.equals(sps, b)) conFormato = false; // cambio de resolucion
            sps = b;
        } else if (hevc ? tipo == 34 : tipo == 8) pps = b;
        else if (hevc && tipo == 32) vps = b;
    }

    private void entregar() throws IOException {
        if (cuadro.size() == 0 || !hayCorte) return; // los encabezados sueltos van con el cuadro siguiente
        byte[] b = cuadro.toByteArray();
        boolean k = clave || haySps;
        cuadro.reset();
        clave = haySps = hayCorte = false;
        if (!conFormato) {
            if (!k || sps == null || pps == null || (h265 && vps == null)) return;
            int[] d = Sps.medidas(sps, h265);
            if (h265) salida.formato(true, unir(vps, sps, pps), null, d[0], d[1]);
            else salida.formato(false, unir(sps), unir(pps), d[0], d[1]);
            conFormato = true;
        }
        long t = marca + vueltas;
        if (primera < 0) primera = t;
        cuadros++;
        salida.cuadro(b, b.length, Math.max(0, (t - primera) * 100 / 9), k);
    }

    static byte[] unir(byte[]... l) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] b : l) { o.write(INICIO, 0, 4); o.write(b, 0, b.length); }
        return o.toByteArray();
    }
}
