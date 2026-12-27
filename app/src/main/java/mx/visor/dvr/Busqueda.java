package mx.visor.dvr;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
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
    private Analisis analisis;
    final List<Movimiento.Suceso> sucesos;
    private static Red red; // se carga una vez
    private static final Object CARGA = new Object();
    private final AssetManager archivos;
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

    Busqueda(AssetManager archivos, Dvr d, Grabaciones.Dia dia, float[] zona, int desde, int hasta, int giro, float proporcion, Aviso a) {
        dvr = d; this.dia = dia; this.zona = zona; this.desde = desde; this.hasta = hasta;
        this.giro = giro; this.proporcion = proporcion; aviso = a;
        va = desde;
        this.archivos = archivos;
        analisis = new Analisis(null);
        sucesos = analisis.movimiento.sucesos;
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
        synchronized (CARGA) {
            if (red == null) try { red = new Red(archivos.open("red.bin"), Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2))); }
            catch (Exception e) { /* sin reconocer: queda la deteccion de movimiento */ }
        }
        analisis.red(red);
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

    private void mirar(final Image m, int seg) {
        final Rect r = m.getCropRect();
        Image.Plane y = m.getPlanes()[0];
        int w = r.width(), h = r.height();
        int x0 = r.left + (int) (zona[0] * w), y0 = r.top + (int) (zona[1] * h);
        int x1 = Math.min(r.right, Math.max(x0 + 16, r.left + (int) (zona[2] * w))), y1 = Math.min(r.bottom, Math.max(y0 + 16, r.top + (int) (zona[3] * h)));
        int cols = Math.max(2, Math.min(40, (x1 - x0) / 8)), filas = Math.max(2, Math.min(40, (y1 - y0) / 8));
        Movimiento.Suceso s = analisis.imagen(seg,
            Movimiento.muestrear(y.getBuffer(), y.getRowStride(), y.getPixelStride(), x0, y0, x1, y1, cols, filas), cols,
            Movimiento.muestrear(y.getBuffer(), y.getRowStride(), y.getPixelStride(), r.left, r.top, r.right, r.bottom, Movimiento.GLOBAL, Movimiento.GLOBAL),
            new Analisis.Fuente() {
                @Override public Analisis.Vista vista() { return recortar(m, r); }
                @Override public void encontrado(Movimiento.Suceso s, Analisis.Vista v, Red.Objeto o) { s.miniatura = retrato(v, o); }
            });
        if (s == null) return;
        if (s.tipo == Analisis.OTRO && (s.miniatura == null || analisis.movimiento.fuerza > s.fuerza) && sucesos.size() < 400) {
            s.fuerza = analisis.movimiento.fuerza;
            s.miniatura = miniatura(m, r);
        }
        avisar(false);
    }

    /** La zona y lo que la rodea, derecha y con su proporcion real, para el reconocedor. */
    private Analisis.Vista recortar(Image m, Rect r) {
        float a = proporcion > 0 ? proporcion : (float) r.width() / r.height();
        if (giro % 180 != 0) a = 1 / a;
        float w = a >= 1 ? 960 : 960 * a, h = w / a; // imagen completa ya girada
        float[] z = girar(zona, giro);
        float cw = Math.min(1, Math.max(0.5f, (z[2] - z[0]) * 1.5f)), ch = Math.min(1, Math.max(0.5f, (z[3] - z[1]) * 1.5f));
        float cx = Math.max(0, Math.min(1 - cw, (z[0] + z[2] - cw) / 2)), cy = Math.max(0, Math.min(1 - ch, (z[1] + z[3] - ch) / 2));
        Analisis.Vista v = new Analisis.Vista();
        v.w = Math.round(cw * w);
        v.h = Math.round(ch * h);
        v.zx = (z[0] - cx) * w;
        v.zy = (z[1] - cy) * h;
        v.zw = (z[2] - z[0]) * w;
        v.zh = (z[3] - z[1]) * h;
        v.rgb = new int[v.w * v.h];
        Pixeles p = new Pixeles(m);
        for (int j = 0; j < v.h; j++)
            for (int i = 0; i < v.w; i++) {
                float x = cx + (i + 0.5f) / w, y = cy + (j + 0.5f) / h;
                float u = giro == 0 ? x : giro == 90 ? y : giro == 180 ? 1 - x : 1 - y;
                float t = giro == 0 ? y : giro == 90 ? 1 - x : giro == 180 ? 1 - y : x;
                v.rgb[j * v.w + i] = p.color(r.left + Math.max(0, Math.min(r.width() - 1, (int) (u * r.width()))),
                    r.top + Math.max(0, Math.min(r.height() - 1, (int) (t * r.height()))));
            }
        return v;
    }

    /** Rectangulo de la imagen sin girar, visto en la imagen girada. */
    static float[] girar(float[] z, int giro) {
        return giro == 90 ? new float[] {1 - z[3], z[0], 1 - z[1], z[2]} : giro == 180 ? new float[] {1 - z[2], 1 - z[3], 1 - z[0], 1 - z[1]}
            : giro == 270 ? new float[] {z[1], 1 - z[2], z[3], 1 - z[0]} : z;
    }

    /** Foto de lo reconocido, con un recuadro. */
    private static Bitmap retrato(Analisis.Vista v, Red.Objeto o) {
        float k = Math.min(1, 240f / Math.max(v.w, v.h));
        Bitmap a = Bitmap.createBitmap(v.rgb, v.w, v.h, Bitmap.Config.ARGB_8888);
        Bitmap b = Bitmap.createScaledBitmap(a, Math.max(1, Math.round(v.w * k)), Math.max(1, Math.round(v.h * k)), true).copy(Bitmap.Config.RGB_565, true);
        Paint p = new Paint();
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2);
        p.setColor(0xFFF0B64A);
        new Canvas(b).drawRect(o.x * k, o.y * k, (o.x + o.w) * k, (o.y + o.h) * k, p);
        return b;
    }

    private static class Pixeles {
        private final ByteBuffer y, u, v;
        private final int fy, py, fu, pu, fv, pv;
        Pixeles(Image m) {
            Image.Plane[] p = m.getPlanes();
            y = p[0].getBuffer(); fy = p[0].getRowStride(); py = p[0].getPixelStride();
            u = p[1].getBuffer(); fu = p[1].getRowStride(); pu = p[1].getPixelStride();
            v = p[2].getBuffer(); fv = p[2].getRowStride(); pv = p[2].getPixelStride();
        }
        int color(int x, int z) {
            int q = 298 * ((y.get(z * fy + x * py) & 255) - 16), b = (u.get(z / 2 * fu + x / 2 * pu) & 255) - 128, o = (v.get(z / 2 * fv + x / 2 * pv) & 255) - 128;
            return 0xFF000000 | tope((q + 409 * o) >> 8) << 16 | tope((q - 100 * b - 208 * o) >> 8) << 8 | tope((q + 516 * b) >> 8);
        }
    }

    /** Imagen chica del momento con mas movimiento, girada y con el formato de la camara. */
    private Bitmap miniatura(Image m, Rect r) {
        float a = proporcion > 0 ? proporcion : (float) r.width() / r.height();
        int w = a >= 1 ? 208 : Math.round(208 * a), h = Math.round(w / a);
        Pixeles p = new Pixeles(m);
        int[] c = new int[w * h];
        for (int j = 0; j < h; j++)
            for (int i = 0; i < w; i++) c[j * w + i] = p.color(r.left + i * r.width() / w, r.top + j * r.height() / h);
        Bitmap s = Bitmap.createBitmap(c, w, h, Bitmap.Config.RGB_565);
        if (giro == 0) return s;
        Matrix g = new Matrix();
        g.postRotate(giro);
        return Bitmap.createBitmap(s, 0, 0, w, h, g, true);
    }

    private static int tope(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }
}
