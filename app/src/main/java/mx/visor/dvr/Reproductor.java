package mx.visor.dvr;

import android.content.SharedPreferences;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Recibe un canal y lo dibuja en una superficie con el decodificador del equipo. Reintenta solo. */
class Reproductor implements Runnable, Rtsp.Salida {
    static final int CONECTANDO = 0, VIVO = 1, SIN_SENAL = 2, ACCESO = 3, FIN = 4, LENTO = 5;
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

    /** Si alguna vez llego video, aunque no se haya podido mostrar. */
    volatile boolean llego;

    /** En que paso va, para mostrarlo cuando no hay imagen. */
    String diagnostico() {
        Rtsp r = rtsp;
        return (hd ? "HD " : "SD ") + (onvif ? "ONVIF " : "") + (r == null ? "Sin iniciar" : r.diagnostico())
            + tardo + (fallas > 0 ? "\nIntentos fallidos " + fallas + ": " + ultima : "")
            + (decodificador.isEmpty() ? "" : "\n" + decodificador + ", entran " + entradas + ", salen " + salidas
                + (saltados > 0 ? ", saltados " + saltados : ""));
    }
    private String fallo;
    // Grabaciones: null si es en vivo
    final Grabaciones.Dia grabacion;
    volatile int posicion;
    private int desdeTramo;
    private final int velocidad;
    private volatile Descarga descarga;
    private boolean atrasado, midiendo;
    private long inicioMedida;
    private static class SinVelocidad extends IOException { }
    private int[] tramo;
    private long base; // reloj con que se marca el paso: la grabacion se muestra a velocidad normal

    Reproductor(Dvr d, int canal, boolean hd, Surface s, Reproductor previo, long demora, Aviso a, Grabaciones.Dia g, int desde, int velocidad) {
        grabacion = g;
        this.velocidad = velocidad;
        posicion = desde;
        dvr = d; this.canal = canal; this.hd = hd; superficie = s; aviso = a; this.demora = demora;
        anterior = previo == null ? null : previo.hilo;
        hilo = new Thread(this, "camara" + canal);
        hilo.start();
    }

    void parar() {
        fin = true;
        hilo.interrupt();
        final Rtsp r = rtsp;
        final Descarga d = descarga;
        if (r != null || d != null) new Thread() {
            @Override public void run() { if (r != null) r.cerrar(); if (d != null) d.cerrar(); }
        }.start();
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
            if (grabacion != null) { grabado(); return; }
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

    /** Reproduce desde "posicion" y sigue con el tramo siguiente hasta que se acaba el dia. */
    private void grabado() throws InterruptedException {
        int fallos = 0;
        while (!fin) {
            tramo = grabacion.tramo(posicion);
            if (tramo == null) { decir(FIN, ""); return; }
            desdeTramo = posicion = Math.max(posicion, tramo[0]);
            base = 0;
            vivo = false;
            fallo = null;
            String motivo = "Se cortó la conexión";
            try {
                rtsp = new Rtsp(dvr);
                if (fin) return;
                if (velocidad > 1 && !dvr.sinDescarga) {
                    descarga = new Descarga(dvr);
                    if (fin) return;
                    try { descarga.bajar(grabacion, desdeTramo, tramo[1], this); }
                    catch (Dvr.Error e) { // no la ofrece este DVR: se pide por la via normal
                        if (e instanceof Dvr.ErrorClave || vivo) throw e;
                        dvr.sinDescarga = true;
                    } finally { descarga = null; }
                }
                if (fin) return;
                if (velocidad > 1 && dvr.sinEscala) throw new SinVelocidad();
                midiendo = velocidad > 1;
                inicioMedida = 0;
                rtsp.grabacion(grabacion, desdeTramo, tramo[1], velocidad, this);
            } catch (SinVelocidad e) {
                dvr.sinEscala = true;
                decir(LENTO, "");
                return;
            } catch (Dvr.ErrorClave e) {
                decir(ACCESO, "El DVR no permite ver grabaciones con este usuario");
                return;
            } catch (Dvr.Error e) {
                motivo = e.getMessage();
            } catch (IOException e) { /* asi termina tambien cuando se acaba el tramo */
            } catch (RuntimeException e) {
                motivo = "Falló el decodificador " + decodificador + " (" + e.getMessage() + ")";
                porSoftware = !porSoftware;
            } finally { soltar(); }
            if (fin) return;
            if (fallo != null) motivo = fallo;
            ultima = motivo;
            int sigue = vivo || grabacion.conocido ? Grabaciones.siguiente(desdeTramo, posicion, tramo) : -1;
            if (sigue >= 0) { posicion = sigue; fallos = 0; }
            else if (++fallos >= 3) { decir(SIN_SENAL, motivo); return; }
            Thread.sleep(300);
        }
    }

    /** Espera a que le toque a este cuadro segun su hora. */
    private void turno(long us) {
        long debe = us * 1000 / velocidad, falta = debe - (System.nanoTime() - base);
        atrasado = velocidad > 1 && base != 0 && falta < -400000000L; // saltar cuadros hasta alcanzar
        if (base == 0 || falta > 2000000000L || falta < -1500000000L) base = System.nanoTime() - debe;
        else if (falta > 1000000) try { Thread.sleep(falta / 1000000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        posicion = Math.min(tramo[1], desdeTramo + (int) (us / 1000000));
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

    /** Preferencias donde se recuerda si el decodificador de hardware de este equipo sirve. */
    static SharedPreferences memoria;
    private String mime;
    private byte[] csd0, csd1;
    private int ancho, alto;
    private boolean enSoftware;
    volatile Exportador grabadora; // si se esta grabando lo que llega en vivo
    private Exportador avisada;
    // Ultimos cuadros en vivo: al grabar se empieza desde el ultimo completo, un poco antes del toque
    private final List<byte[]> reciente = new ArrayList<byte[]>();
    private final List<Long> recienteUs = new ArrayList<Long>();
    // Cuadros desde el ultimo completo, para no perderlos si hay que cambiar de decodificador
    private final List<byte[]> grupo = new ArrayList<byte[]>();
    private final List<Long> tiempos = new ArrayList<Long>();

    @Override public void formato(boolean h265, byte[] c0, byte[] c1, int w, int h) throws IOException {
        soltar();
        mime = h265 ? "video/hevc" : "video/avc";
        csd0 = c0; csd1 = c1; ancho = w; alto = h;
        avisada = null;
        reciente.clear();
        recienteUs.clear();
        grupo.clear();
        tiempos.clear();
        abrirCodec(porSoftware || memoria.getBoolean("hwmal " + mime, false));
        medir(w, h);
    }

    private void abrirCodec(boolean software) throws IOException {
        if (software) conSoftware();
        if (codec == null) {
            enSoftware = false;
            try { crear(MediaCodec.createDecoderByType(mime), mime, csd0, csd1, ancho, alto); }
            catch (Exception e) { soltar(); }
        }
        if (codec == null && !software) conSoftware();
        if (codec == null) {
            fallo = "Este equipo no puede decodificar más cámaras a la vez";
            porSoftware = false;
            throw new IOException(fallo);
        }
        esperaClave = true;
        entradas = salidas = saltados = 0;
        arranque = System.nanoTime();
        decodificador = codec.getName() + " " + ancho + "x" + alto;
    }

    private void conSoftware() {
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            String n = i.getName().toLowerCase();
            if (i.isEncoder() || !(n.startsWith("c2.android.") || n.startsWith("omx.google."))) continue;
            for (String t : i.getSupportedTypes())
                if (codec == null && t.equalsIgnoreCase(mime))
                    try { crear(MediaCodec.createByCodecName(i.getName()), mime, csd0, csd1, ancho, alto); enSoftware = true; }
                    catch (Exception e) { soltar(); }
        }
    }

    /** El hardware no entrega imagen: sigue por software sin volver a conectar. */
    private void cambiarASoftware() throws IOException {
        if (salidas == 0 && !memoria.getBoolean("hwbien " + mime, false))
            memoria.edit().putBoolean("hwmal " + mime, true).apply(); // la proxima vez, directo por software
        porSoftware = true;
        soltar();
        abrirCodec(true);
        for (int i = 0; i < grupo.size() && !fin; i++) meter(grupo.get(i), tiempos.get(i), i == 0);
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
        llego = true;
        Exportador e = grabadora;
        if (e != null) {
            if (e != avisada) {
                e.recibirFormato(mime.equals("video/hevc"), csd0, csd1, ancho, alto);
                avisada = e;
                if (!clave) for (int i = 0; i < reciente.size(); i++) e.recibir(reciente.get(i), reciente.get(i).length, recienteUs.get(i), i == 0);
            }
            e.recibir(b, n, us, clave);
        }
        if (hd && grabacion == null) {
            if (clave || reciente.size() > 300) { reciente.clear(); recienteUs.clear(); }
            if (clave || !reciente.isEmpty()) { reciente.add(b); recienteUs.add(us); }
        }
        if (grabacion != null && desdeTramo + us / 1000000 > tramo[1] + 2) { posicion = tramo[1]; throw new IOException("Fin del tramo"); }
        if (midiendo) { // si el DVR ignora la velocidad pedida, los cuadros llegan al paso normal
            long ya = System.nanoTime();
            if (inicioMedida == 0) inicioMedida = ya;
            else if (ya - inicioMedida > 5000000000L) {
                midiendo = false;
                if (us * 1000 < (ya - inicioMedida) * 14 / 10) throw new SinVelocidad();
            }
        }
        if (atrasado) {
            if (!clave) { saltados++; return; }
            atrasado = false;
        }
        if (fin) throw new IOException("fin");
        if (salidas > 0) { grupo.clear(); tiempos.clear(); }
        else {
            if (clave || grupo.size() > 300) { grupo.clear(); tiempos.clear(); }
            if (clave || !grupo.isEmpty()) { grupo.add(b); tiempos.add(us); }
        }
        double s = (System.nanoTime() - arranque) / 1e9;
        if (enSoftware) {
            if (salidas == 0 && entradas > 40 && s > 15) throw new IllegalStateException("no entregó imagen");
            meter(b, us, clave);
            return;
        }
        try {
            meter(b, us, clave);
            if (salidas > 0 || entradas < 20 || s < 1.5) return;
        } catch (IllegalStateException x) { // el sistema le quito el decodificador
            if (fin) throw new IOException("fin");
        }
        cambiarASoftware();
    }

    private void meter(byte[] b, long us, boolean clave) {
        if (esperaClave && !clave) { saltados++; sacar(); return; }
        int i = -1;
        for (int k = 0; k < 20 && i < 0 && !fin; k++) {
            sacar();
            i = codec.dequeueInputBuffer(10000);
        }
        if (i < 0) { esperaClave = true; return; } // va atrasado: saltar al siguiente cuadro completo
        ByteBuffer e = codec.getInputBuffer(i);
        e.clear();
        if (b.length > e.capacity()) {
            codec.queueInputBuffer(i, 0, 0, us, 0);
            esperaClave = true;
            return;
        }
        e.put(b);
        codec.queueInputBuffer(i, 0, b.length, us, clave ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        esperaClave = false;
        entradas++;
        sacar();
    }

    private void sacar() {
        MediaCodec.BufferInfo d = new MediaCodec.BufferInfo();
        while (true) {
            int i = codec.dequeueOutputBuffer(d, 0);
            if (i >= 0) {
                if (grabacion != null) turno(d.presentationTimeUs);
                codec.releaseOutputBuffer(i, true);
                if (salidas++ == 0 && !enSoftware && !memoria.getBoolean("hwbien " + mime, false))
                    memoria.edit().putBoolean("hwbien " + mime, true).remove("hwmal " + mime).apply();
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
