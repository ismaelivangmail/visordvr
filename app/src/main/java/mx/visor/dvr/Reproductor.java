package mx.visor.dvr;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Recibe un canal y lo dibuja en una superficie con el decodificador del equipo. Reintenta solo. */
class Reproductor implements Runnable, Rtsp.Salida {
    static final int CONECTANDO = 0, VIVO = 1, SIN_SENAL = 2, ACCESO = 3;
    interface Aviso {
        void estado(Reproductor r, int estado, String detalle);
        void medida(Reproductor r, int ancho, int alto);
    }

    private final Dvr dvr;
    private final int canal;
    private final boolean hd;
    private final Surface superficie;
    private final Aviso aviso;
    private final Thread anterior, hilo;
    private final long demora;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean fin;
    private volatile Rtsp rtsp;
    private MediaCodec codec;
    private boolean porSoftware, esperaClave, onvif;
    private volatile boolean vivo;
    private volatile String decodificador = "";
    private volatile int entradas, salidas, saltados;
    private long arranque, nacimiento;
    private volatile int fallas;
    private volatile String ultima = "", tardo = "";

    /** En que paso va, para mostrarlo cuando no hay imagen. */
    String diagnostico() {
        Rtsp r = rtsp;
        return (hd ? "HD " : "SD ") + (onvif ? "ONVIF " : "") + (r == null ? "Sin iniciar" : r.diagnostico())
            + tardo + (fallas > 0 ? "\nIntentos fallidos " + fallas + ": " + ultima : "")
            + (decodificador.isEmpty() ? "" : "\n" + decodificador + ", entran " + entradas + ", salen " + salidas
                + (saltados > 0 ? ", saltados " + saltados : ""));
    }
    private String fallo;

    Reproductor(Dvr d, int canal, boolean hd, Surface s, Reproductor previo, long demora, Aviso a) {
        dvr = d; this.canal = canal; this.hd = hd; superficie = s; aviso = a; this.demora = demora;
        anterior = previo == null ? null : previo.hilo;
        hilo = new Thread(this, "camara" + canal);
        hilo.start();
    }

    void parar() {
        fin = true;
        hilo.interrupt();
        final Rtsp r = rtsp;
        if (r != null) new Thread() { @Override public void run() { r.cerrar(); } }.start();
    }

    private void decir(final int e, final String d) {
        ui.post(new Runnable() { @Override public void run() { if (!fin) aviso.estado(Reproductor.this, e, d); } });
    }

    @Override public void run() {
        try {
            esperar(anterior);
            if (fin) return;
            Thread.sleep(demora);
            long espera = 700;
            nacimiento = System.nanoTime();
            while (!fin) {
                vivo = false;
                fallo = null;
                decodificador = "";
                String motivo;
                boolean acceso = false;
                try {
                    rtsp = new Rtsp(dvr);
                    if (fin) break;
                    rtsp.reproducir(canal, hd, onvif, this);
                    motivo = "";
                } catch (Dvr.ErrorClave e) {
                    acceso = true;
                    motivo = "El DVR negó el acceso a esta cámara";
                } catch (Dvr.Error e) {
                    motivo = e.getMessage();
                    onvif = !onvif; // la otra forma de pedir el video
                } catch (IOException e) {
                    motivo = "Se cortó la conexión";
                } catch (RuntimeException e) { // el decodificador fallo o el sistema lo reclamo
                    motivo = "Falló el decodificador " + decodificador + " (" + e.getMessage() + ")";
                    porSoftware = !porSoftware;
                } finally { soltar(); }
                if (fin) break;
                if (fallo != null) motivo = fallo;
                decir(acceso ? ACCESO : SIN_SENAL, motivo);
                if (acceso) break; // no reintentar: Dahua bloquea la cuenta
                fallas++;
                ultima = motivo;
                if (vivo) espera = 700;
                Thread.sleep(espera);
                espera = Math.min(espera * 3 / 2, 30000);
            }
        } catch (InterruptedException e) { /* parar() */
        } finally { soltar(); }
    }

    /** La superficie admite un solo decodificador: hay que esperar al anterior aunque se pida parar. */
    private static void esperar(Thread t) {
        long limite = System.nanoTime() + 8000000000L;
        while (t != null && t.isAlive() && System.nanoTime() < limite)
            try { t.join(500); } catch (InterruptedException e) { /* seguir esperando */ }
    }

    private void soltar() {
        MediaCodec c = codec;
        codec = null;
        if (c == null) return;
        try { c.stop(); } catch (RuntimeException e) { /* ya estaba mal */ }
        c.release();
    }

    @Override public void formato(boolean h265, byte[] csd0, byte[] csd1, int w, int h) throws IOException {
        soltar();
        String mime = h265 ? "video/hevc" : "video/avc";
        if (!porSoftware) {
            try { crear(MediaCodec.createDecoderByType(mime), mime, csd0, csd1, w, h); }
            catch (Exception e) { soltar(); }
        }
        if (codec == null) { // sin decodificador de hardware libre: se usa el de software
            for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                String n = i.getName().toLowerCase();
                if (i.isEncoder() || !(n.startsWith("c2.android.") || n.startsWith("omx.google."))) continue;
                for (String t : i.getSupportedTypes())
                    if (codec == null && t.equalsIgnoreCase(mime))
                        try { crear(MediaCodec.createByCodecName(i.getName()), mime, csd0, csd1, w, h); }
                        catch (Exception e) { soltar(); }
            }
        }
        if (codec == null) {
            fallo = "Este equipo no puede decodificar más cámaras a la vez";
            porSoftware = false;
            throw new IOException(fallo);
        }
        esperaClave = true;
        entradas = salidas = saltados = 0;
        arranque = System.nanoTime();
        decodificador = codec.getName() + " " + w + "x" + h;
        medir(w, h);
    }

    private void crear(MediaCodec c, String mime, byte[] csd0, byte[] csd1, int w, int h) {
        codec = c;
        MediaFormat f = MediaFormat.createVideoFormat(mime, w, h);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(csd0));
        if (csd1 != null) f.setByteBuffer("csd-1", ByteBuffer.wrap(csd1));
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(512 * 1024, w * h * 3 / 4));
        c.configure(f, superficie, null, 0);
        c.start();
    }

    private void medir(final int w, final int h) {
        ui.post(new Runnable() { @Override public void run() { if (!fin) aviso.medida(Reproductor.this, w, h); } });
    }

    @Override public void cuadro(byte[] b, int n, long us, boolean clave) throws IOException {
        if (fin) throw new IOException("fin");
        if (salidas == 0 && entradas > 40 && System.nanoTime() - arranque > 15000000000L)
            throw new IllegalStateException("no entregó imagen");
        if (esperaClave && !clave) { saltados++; sacar(); return; }
        int i = -1;
        for (int k = 0; k < 20 && i < 0 && !fin; k++) {
            sacar();
            i = codec.dequeueInputBuffer(10000);
        }
        if (i < 0) { esperaClave = true; return; } // va atrasado: saltar al siguiente cuadro completo
        ByteBuffer e = codec.getInputBuffer(i);
        e.clear();
        if (n > e.capacity()) {
            codec.queueInputBuffer(i, 0, 0, us, 0);
            esperaClave = true;
            return;
        }
        e.put(b, 0, n);
        codec.queueInputBuffer(i, 0, n, us, clave ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        esperaClave = false;
        entradas++;
        sacar();
    }

    private void sacar() {
        MediaCodec.BufferInfo d = new MediaCodec.BufferInfo();
        while (true) {
            int i = codec.dequeueOutputBuffer(d, 0);
            if (i >= 0) {
                codec.releaseOutputBuffer(i, true);
                salidas++;
                if (tardo.isEmpty()) tardo = String.format(", imagen en %.1f s (%.1f s hasta el primer cuadro completo)",
                    (System.nanoTime() - nacimiento) / 1e9, (arranque - nacimiento) / 1e9);
                if (!vivo) { vivo = true; decir(VIVO, ""); }
            } else if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = codec.getOutputFormat();
                int w = f.getInteger(MediaFormat.KEY_WIDTH), h = f.getInteger(MediaFormat.KEY_HEIGHT);
                if (f.containsKey("crop-right") && f.containsKey("crop-left")) w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1;
                if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1;
                medir(w, h);
            } else if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return;
        }
    }
}
