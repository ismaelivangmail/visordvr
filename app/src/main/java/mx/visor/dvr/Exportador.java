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
    private long primero = -1, ultimo = -1, llego = -1;
    private boolean cancelado;

    private Exportador(Context c, Dvr d, int giro, float proporcion, int segundos, Avance a) {
        dvr = d; this.giro = giro; this.proporcion = proporcion; duracion = segundos * 1000000L; avance = a;
        archivo = new File(c.getCacheDir(), "fragmento.mp4");
        convertido = new File(c.getCacheDir(), "convertido.mp4");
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
            boolean bien = e.cerrar();
            if (e.cancelado) return null;
            if (!bien) throw new IOException("No llegó video de ese momento.");
            Resultado r = new Resultado();
            int debia = desde; // ultimo segundo grabado dentro de lo elegido
            for (Grabaciones.Clip q : dia.clips) if (q.ini < hasta && q.fin > debia) debia = Math.min(hasta, q.fin);
            r.incompleto = dia.conocido && desde + e.llego / 1000000 < debia - 10;
            boolean hecho = false;
            if (compatible) try {
                int fps = Math.max(5, Math.min(30, Math.round(e.cuadros * 1000000f / Math.max(1, e.ultimo))));
                Conversor.convertir(e.archivo, e.convertido, giro, proporcion, fps, new Conversor.Avance() {
                    @Override public boolean sigue(int p) { return a.sigue(50 + p / 2); }
                });
                hecho = true;
            } catch (Conversor.Cancelado x) { return null;
            } catch (IOException x) { r.sinConvertir = true; } // se guarda el original
            r.video = e.publicar(c, dia.canal, dia.hora(desde), hecho);
            return r;
        } catch (RuntimeException x) {
            throw new IOException("Este equipo no pudo crear el video.");
        } finally { e.cerrar(); e.archivo.delete(); e.convertido.delete(); }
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
        if (us > duracion) throw new Listo();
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
