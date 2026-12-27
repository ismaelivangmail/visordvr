package mx.visor.dvr;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/** Guarda un fragmento de grabacion como MP4 en la galeria, sin volver a comprimirlo. */
class Exportador implements Rtsp.Salida {
    interface Avance { boolean sigue(int porcentaje); }
    static class Resultado { Uri video; boolean incompleto, sinConvertir; }
    private static class Listo extends IOException { }

    private final Dvr dvr;
    private final Avance avance;
    private final int giro;
    private final float proporcion;
    private int ancho, alto;
    private final long duracion;
    private final File archivo, convertido;
    private boolean dosPasos;
    private MediaMuxer mp4;
    private int pista = -1, cuadros;
    private volatile long ultimo = -1;
    private long primero = -1, llego = -1;
    private boolean cancelado;

    private Exportador(Context c, Dvr d, int giro, float proporcion, int segundos, Avance a) {
        dvr = d; this.giro = giro; this.proporcion = proporcion; duracion = segundos * 1000000L; avance = a;
        String n = "video" + System.nanoTime(); // puede guardarse uno mientras se graba otro
        archivo = new File(c.getCacheDir(), n + ".mp4");
        convertido = new File(c.getCacheDir(), n + "b.mp4");
    }

    /** Devuelve el video guardado; null si se cancelo. Usarlo fuera del hilo de la interfaz. */
    static Resultado guardar(Context c, Dvr d, Grabaciones.Dia dia, int desde, int hasta, int giro, float proporcion, boolean compatible, final Avance a) throws IOException {
        Exportador e = new Exportador(c, d, giro, proporcion, hasta - desde, a);
        e.dosPasos = compatible;
        try {
            if (!d.sinDescarga) {
                try { new Descarga(d).bajar(dia, desde, hasta, e); }
                catch (Dvr.Error x) { if (x instanceof Dvr.ErrorClave) throw x; } // se intenta de la otra forma
                catch (IOException x) { /* termino, o se corto: abajo se ve si alcanzo */ }
            }
            if (e.cuadros == 0 && !e.cancelado) { // a velocidad normal, como si se estuviera viendo
                e.cerrar();
                try { new Rtsp(d).grabacion(dia, desde, hasta, 1, e); }
                catch (Dvr.Error x) { throw x; }
                catch (IOException x) { /* igual que arriba */ }
            }
            int debia = desde; // ultimo segundo grabado dentro de lo elegido
            for (Grabaciones.Clip q : dia.clips) if (q.ini < hasta && q.fin > debia) debia = Math.min(hasta, q.fin);
            boolean corto = dia.conocido && desde + e.llego / 1000000 < debia - 10;
            Resultado r = e.terminar(c, dia.canal, dia.hora(desde), compatible, a);
            if (r != null) r.incompleto = corto;
            return r;
        } catch (RuntimeException x) {
            throw new IOException("Este equipo no pudo crear el video.");
        } finally { e.limpiar(); }
    }

    /** Graba lo que va llegando en vivo; se le mandan los cuadros con recibir() y se acaba con terminar(). */
    static Exportador enVivo(Context c, int giro, float proporcion) {
        Exportador e = new Exportador(c, null, giro, proporcion, 3600, new Avance() { @Override public boolean sigue(int p) { return true; } });
        e.vivo = true;
        return e;
    }

    private boolean vivo, lleno;
    private byte[] cabeza;

    /** Un problema al grabar no debe cortar la imagen: solo se deja de grabar. */
    synchronized void recibir(byte[] d, int n, long us, boolean clave) {
        if (lleno || mp4 == null) return;
        try { cuadro(d, n, us, clave); } catch (IOException e) { lleno = true; } catch (RuntimeException e) { lleno = true; }
    }

    synchronized void recibirFormato(boolean h265, byte[] a, byte[] b, int w, int h) {
        if (lleno || (mp4 != null && java.util.Arrays.equals(a, cabeza))) return; // se reconecto con el mismo formato
        try { formato(h265, a, b, w, h); cabeza = a; } catch (IOException e) { lleno = true; } catch (RuntimeException e) { lleno = true; }
    }

    int segundos() { return ultimo < 0 ? 0 : (int) (ultimo / 1000000); }
    boolean lleno() { return lleno; }

    synchronized void limpiar() { lleno = true; cerrar(); archivo.delete(); convertido.delete(); }

    /** Cierra el archivo, lo convierte si hace falta y lo pone en la galeria. null si se cancelo. */
    synchronized Resultado terminar(Context c, int canal, String hora, boolean compatible, final Avance a) throws IOException {
        lleno = true;
        final boolean mitad = dosPasos;
        boolean bien = cerrar();
        if (cancelado) return null;
        if (!bien) throw new IOException("No llegó video de ese momento.");
        Resultado r = new Resultado();
        boolean hecho = false;
        if (compatible) try {
            int fps = Math.max(5, Math.min(30, Math.round(cuadros * 1000000f / Math.max(1, ultimo))));
            Conversor.convertir(archivo, convertido, giro, proporcion, fps, new Conversor.Avance() {
                @Override public boolean sigue(int p) { return a.sigue(mitad ? 50 + p / 2 : p); }
            });
            hecho = true;
        } catch (Conversor.Cancelado x) { return null;
        } catch (IOException x) { r.sinConvertir = true; } // se guarda el original
        r.video = publicar(c, canal, hora, hecho);
        return r;
    }

    @Override public void formato(boolean h265, byte[] a, byte[] b, int w, int h) throws IOException {
        if (mp4 != null) throw new Listo(); // cambio la resolucion: un MP4 no admite dos
        MediaFormat f = MediaFormat.createVideoFormat(h265 ? "video/hevc" : "video/avc", w, h);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(a));
        if (b != null) f.setByteBuffer("csd-1", ByteBuffer.wrap(b));
        mp4 = new MediaMuxer(archivo.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        mp4.setOrientationHint(giro);
        ancho = w;
        alto = h;
        pista = mp4.addTrack(f);
        mp4.start();
    }

    @Override public void cuadro(byte[] d, int n, long us, boolean clave) throws IOException {
        if (primero < 0) { if (!clave) return; primero = us; }
        if (vivo ? ultimo > duracion : us > duracion) throw new Listo();
        // Donde no hubo grabacion no se deja la imagen congelada: se une con lo que sigue
        long t = ultimo < 0 ? 0 : ultimo + Math.max(1000, us - llego > 2000000 ? 500000 : us - llego);
        llego = us;
        MediaCodec.BufferInfo i = new MediaCodec.BufferInfo();
        i.set(0, n, t, clave ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        mp4.writeSampleData(pista, ByteBuffer.wrap(d, 0, n), i);
        ultimo = t;
        cuadros++;
        if (cuadros % 10 == 0 && !avance.sigue((int) Math.min(99, us * 100 / duracion) / (dosPasos ? 2 : 1))) { cancelado = true; throw new Listo(); }
    }

    private boolean cerrar() {
        MediaMuxer m = mp4;
        mp4 = null;
        if (m == null) return false;
        boolean bien = cuadros > 1;
        try { m.stop(); } catch (RuntimeException e) { bien = false; }
        m.release();
        return bien;
    }

    private Uri publicar(Context c, int canal, String hora, boolean hecho) throws IOException {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, "camara-" + canal + "_" + hora + ".mp4");
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put("relative_path", "Movies/Visor DVR");
        v.put("is_pending", 1);
        ContentResolver r = c.getContentResolver();
        Uri u = r.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
        if (u == null) throw new IOException("No se pudo guardar en la galería.");
        try {
            OutputStream o = r.openOutputStream(u);
            try { Mp4.copiar(hecho ? convertido : archivo, o, ancho, alto, hecho ? 0 : proporcion); } finally { o.close(); }
            v.clear();
            v.put("is_pending", 0);
            r.update(u, v, null, null);
            return u;
        } catch (IOException e) { r.delete(u, null, null); throw new IOException("No hay espacio para guardar el video."); }
    }
}
