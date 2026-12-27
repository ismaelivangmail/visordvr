package mx.visor.dvr;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;

/** Recorre una grabacion buscando movimiento en una zona. Solo mira los cuadros completos, uno cada par de segundos. */
class Busqueda implements Runnable, Rtsp.Salida {
    interface Aviso { void avance(Busqueda b); }

    final Grabaciones.Dia dia;
    final float[] zona; // izquierda, arriba, derecha, abajo; de 0 a 1 sobre la imagen sin girar
    final int desde, hasta;
    final Movimiento movimiento = new Movimiento();
    volatile int va;
    volatile boolean acabo;
    volatile String error;
    private final Dvr dvr;
    private final int giro;
    private final float proporcion;
    private final Aviso aviso;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean fin;
    private volatile Descarga descarga;
    private volatile Rtsp rtsp;
    private MediaCodec codec;
    private int inicio; // segundo del dia desde el que cuentan los tiempos que llegan
    private long avisado;
    private boolean hubo;

    Busqueda(Dvr d, Grabaciones.Dia dia, float[] zona, int desde, int hasta, int giro, float proporcion, Aviso a) {
        dvr = d; this.dia = dia; this.zona = zona; this.desde = desde; this.hasta = hasta;
        this.giro = giro; this.proporcion = proporcion; aviso = a;
        va = desde;
        new Thread(this, "busqueda").start();
    }

    void parar() {
        fin = true;
        final Descarga d = descarga;
        final Rtsp r = rtsp;
        new Thread() { @Override public void run() { if (d != null) d.cerrar(); if (r != null) r.cerrar(); } }.start();
    }

    int porcentaje() { return acabo ? 100 : Math.max(0, Math.min(99, (va - desde) * 100 / Math.max(1, hasta - desde))); }

    private void avisar(boolean ya) {
        long t = System.nanoTime();
        if (!ya && t - avisado < 300000000L) return;
        avisado = t;
        ui.post(new Runnable() { @Override public void run() { if (!fin) aviso.avance(Busqueda.this); } });
    }

    @Override public void run() {
        int fallos = 0;
        try {
            while (!fin && va < hasta) {
                int[] t = dia.tramo(va);
                if (t == null || t[0] >= hasta) break;
                int antes = inicio = va = Math.max(va, t[0]), tope = Math.min(hasta, t[1]);
                try {
                    if (!dvr.sinDescarga) {
                        try { descarga = new Descarga(dvr); if (!fin) descarga.bajar(dia, inicio, tope, this); }
                        catch (Dvr.ErrorClave e) { throw e; }
                        catch (Dvr.Error e) { if (va == antes) dvr.sinDescarga = true; }
                        finally { descarga = null; }
                    }
                    if (dvr.sinDescarga && !fin) {
                        if (dvr.sinEscala) { error = "Tu DVR no permite revisar las grabaciones rápido."; break; }
                        rtsp = new Rtsp(dvr);
                        if (!fin) rtsp.grabacion(dia, inicio, tope, 8, this);
                    }
                } catch (Dvr.Error e) { error = e.getMessage();
                } catch (IOException e) { /* fin del tramo o corte: se ve abajo */
                } finally { rtsp = null; vaciar(); soltar(); }
                if (fin) return;
                int sigue = Grabaciones.siguiente(antes, va, new int[] {t[0], tope});
                if (sigue >= 0) { va = sigue; fallos = 0; error = null; }
                else if (++fallos >= 3) { if (error == null) error = "El DVR dejó de mandar la grabación."; break; }
                else Thread.sleep(700);
            }
        } catch (InterruptedException e) { return;
        } catch (RuntimeException e) { error = "Este equipo no pudo revisar el video.";
        } finally { soltar(); }
        if (!hubo && error == null) error = "No hay grabación en ese rato.";
        acabo = true;
        avisar(true);
    }

    private void soltar() {
        MediaCodec c = codec;
        codec = null;
        if (c == null) return;
        try { c.stop(); } catch (RuntimeException e) { /* ya estaba mal */ }
        c.release();
    }

    @Override public void formato(boolean h265, byte[] a, byte[] b, int w, int h) throws IOException {
        soltar();
        String mime = h265 ? "video/hevc" : "video/avc";
        MediaFormat f = MediaFormat.createVideoFormat(mime, w, h);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(a));
        if (b != null) f.setByteBuffer("csd-1", ByteBuffer.wrap(b));
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(512 * 1024, w * h * 3 / 4));
        // Primero por software: entrega la imagen para leerla y no le quita el de hardware a lo que se esta viendo
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            String n = i.getName().toLowerCase();
            if (codec != null || i.isEncoder() || !(n.startsWith("c2.android.") || n.startsWith("omx.google."))) continue;
            for (String t : i.getSupportedTypes()) if (codec == null && t.equalsIgnoreCase(mime)) abrir(i.getName(), null, f);
        }
        if (codec == null) abrir(null, mime, f);
        if (codec == null) throw new IllegalStateException("sin decodificador");
    }

    private void abrir(String nombre, String mime, MediaFormat f) {
        try {
            codec = nombre != null ? MediaCodec.createByCodecName(nombre) : MediaCodec.createDecoderByType(mime);
            codec.configure(f, null, null, 0);
            codec.start();
        } catch (Exception e) { soltar(); }
    }

    @Override public void cuadro(byte[] d, int n, long us, boolean clave) throws IOException {
        if (fin) throw new EOFException();
        int seg = inicio + (int) (us / 1000000);
        if (seg > hasta + 2) { va = hasta; throw new EOFException(); }
        va = Math.max(va, seg);
        hubo = true;
        avisar(false);
        if (!clave) return;
        int i = -1;
        for (int k = 0; k < 100 && i < 0 && !fin; k++) { sacar(0); i = codec.dequeueInputBuffer(10000); }
        if (i < 0) return;
        ByteBuffer e = codec.getInputBuffer(i);
        e.clear();
        boolean cabe = n <= e.capacity();
        if (cabe) e.put(d, 0, n);
        codec.queueInputBuffer(i, 0, cabe ? n : 0, seg * 1000000L, 0);
        sacar(0);
    }

    /** Al acabar un tramo, lo que quedo dentro del decodificador. */
    private void vaciar() {
        if (codec == null || fin) return;
        try {
            int i = codec.dequeueInputBuffer(100000);
            if (i < 0) return;
            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            for (int k = 0; k < 40 && !sacar(20000); k++) { /* hasta el final */ }
        } catch (RuntimeException e) { /* se pierden un par de cuadros */ }
    }

    private boolean sacar(long espera) {
        MediaCodec.BufferInfo b = new MediaCodec.BufferInfo();
        while (true) {
            int i = codec.dequeueOutputBuffer(b, espera);
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
            if (i < 0) continue;
            try {
                if (b.size > 0) {
                    Image m = codec.getOutputImage(i);
                    if (m == null) throw new IllegalStateException("sin imagen");
                    mirar(m, (int) (b.presentationTimeUs / 1000000));
                    m.close();
                }
            } finally { codec.releaseOutputBuffer(i, false); }
            if ((b.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true;
        }
    }

    private void mirar(Image m, int seg) {
        Rect r = m.getCropRect();
        Image.Plane y = m.getPlanes()[0];
        int w = r.width(), h = r.height();
        int x0 = r.left + (int) (zona[0] * w), y0 = r.top + (int) (zona[1] * h);
        int x1 = Math.min(r.right, Math.max(x0 + 16, r.left + (int) (zona[2] * w))), y1 = Math.min(r.bottom, Math.max(y0 + 16, r.top + (int) (zona[3] * h)));
        int cols = Math.max(2, Math.min(40, (x1 - x0) / 8)), filas = Math.max(2, Math.min(40, (y1 - y0) / 8));
        float antes = movimiento.sucesos.isEmpty() ? 0 : movimiento.sucesos.get(movimiento.sucesos.size() - 1).fuerza;
        int cuantos = movimiento.sucesos.size();
        Movimiento.Suceso s = movimiento.cuadro(seg,
            Movimiento.muestrear(y.getBuffer(), y.getRowStride(), y.getPixelStride(), x0, y0, x1, y1, cols, filas), cols,
            Movimiento.muestrear(y.getBuffer(), y.getRowStride(), y.getPixelStride(), r.left, r.top, r.right, r.bottom, Movimiento.GLOBAL, Movimiento.GLOBAL));
        if (s == null) return;
        if (movimiento.sucesos.size() > cuantos) antes = 0;
        if (movimiento.fuerza > antes && cuantos < 400) { s.fuerza = movimiento.fuerza; s.miniatura = miniatura(m, r); }
        avisar(false);
    }

    /** Imagen chica del momento con mas movimiento, girada y con el formato de la camara. */
    private Bitmap miniatura(Image m, Rect r) {
        float a = proporcion > 0 ? proporcion : (float) r.width() / r.height();
        int w = a >= 1 ? 208 : Math.round(208 * a), h = Math.round(w / a);
        Image.Plane[] p = m.getPlanes();
        ByteBuffer y = p[0].getBuffer(), u = p[1].getBuffer(), v = p[2].getBuffer();
        int[] c = new int[w * h];
        for (int j = 0; j < h; j++)
            for (int i = 0; i < w; i++) {
                int x = r.left + i * r.width() / w, z = r.top + j * r.height() / h;
                int q = (y.get(z * p[0].getRowStride() + x * p[0].getPixelStride()) & 255) - 16;
                int k = z / 2 * p[1].getRowStride() + x / 2 * p[1].getPixelStride(), l = z / 2 * p[2].getRowStride() + x / 2 * p[2].getPixelStride();
                int b = (u.get(k) & 255) - 128, o = (v.get(l) & 255) - 128;
                c[j * w + i] = 0xFF000000 | tope((298 * q + 409 * o) >> 8) << 16 | tope((298 * q - 100 * b - 208 * o) >> 8) << 8 | tope((298 * q + 516 * b) >> 8);
            }
        Bitmap s = Bitmap.createBitmap(c, w, h, Bitmap.Config.RGB_565);
        if (giro == 0) return s;
        Matrix g = new Matrix();
        g.postRotate(giro);
        return Bitmap.createBitmap(s, 0, 0, w, h, g, true);
    }

    private static int tope(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }
}
