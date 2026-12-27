package mx.visor.dvr;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.view.Surface;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Rehace un MP4 en H.264 con la imagen ya girada y a su tamano, para que se vea igual en cualquier programa. */
class Conversor implements SurfaceTexture.OnFrameAvailableListener {
    interface Avance { boolean sigue(int porcentaje); }
    static class Cancelado extends IOException { }

    private static final int MAXIMO = 1280;
    private MediaExtractor lector;
    private MediaCodec decodifica, codifica;
    private MediaMuxer mp4;
    private boolean escribiendo;
    private Surface entrada, salida;
    private SurfaceTexture textura;
    private EGLDisplay pantalla = EGL14.EGL_NO_DISPLAY;
    private EGLContext contexto = EGL14.EGL_NO_CONTEXT;
    private EGLSurface lienzo = EGL14.EGL_NO_SURFACE;
    private final Object aviso = new Object();
    private boolean hayCuadro;
    private int programa;
    private FloatBuffer cuadrado;
    private final float[] giroM = new float[16], texM = new float[16];

    private Conversor() { }

    static void convertir(File de, File a, int giro, float proporcion, int fps, Avance av) throws IOException {
        MediaExtractor e = new MediaExtractor();
        String mime;
        try {
            e.setDataSource(de.getPath());
            mime = e.getTrackFormat(0).getString(MediaFormat.KEY_MIME);
        } finally { e.release(); }
        boolean software = Reproductor.memoria.getBoolean("hwmal " + mime, false);
        try { new Conversor().hacer(de, a, giro, proporcion, fps, software, av); }
        catch (Cancelado x) { throw x; }
        catch (Exception x) { // el otro decodificador
            a.delete();
            try { new Conversor().hacer(de, a, giro, proporcion, fps, !software, av); }
            catch (RuntimeException y) { throw new IOException(y); }
        }
    }

    private static MediaCodec decodificador(String mime, boolean software) throws IOException {
        if (software)
            for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                String n = i.getName().toLowerCase();
                if (i.isEncoder() || !(n.startsWith("c2.android.") || n.startsWith("omx.google."))) continue;
                for (String t : i.getSupportedTypes()) if (t.equalsIgnoreCase(mime)) return MediaCodec.createByCodecName(i.getName());
            }
        return MediaCodec.createDecoderByType(mime);
    }

    private void hacer(File de, File a, int giro, float proporcion, int fps, boolean software, Avance av) throws IOException {
        try {
            lector = new MediaExtractor();
            lector.setDataSource(de.getPath());
            lector.selectTrack(0);
            MediaFormat f = lector.getTrackFormat(0);
            String mime = f.getString(MediaFormat.KEY_MIME);
            int w = f.getInteger(MediaFormat.KEY_WIDTH), h = f.getInteger(MediaFormat.KEY_HEIGHT);
            long duracion = Math.max(1, f.getLong(MediaFormat.KEY_DURATION));
            int[] m = medidas(w, h, proporcion, giro);

            MediaFormat s = MediaFormat.createVideoFormat("video/avc", m[0], m[1]);
            s.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            s.setInteger(MediaFormat.KEY_BIT_RATE, Math.max(1500000, m[0] * m[1] * 4));
            s.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            s.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            codifica = MediaCodec.createEncoderByType("video/avc");
            codifica.configure(s, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            salida = codifica.createInputSurface();
            codifica.start();
            preparar(giro, m[0], m[1]);

            // Formato nuevo: el del archivo trae el giro anotado y se aplicaria dos veces
            MediaFormat d = MediaFormat.createVideoFormat(mime, w, h);
            for (String k : new String[] {"csd-0", "csd-1"}) if (f.containsKey(k)) d.setByteBuffer(k, f.getByteBuffer(k));
            d.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(512 * 1024, w * h * 3 / 4));
            decodifica = decodificador(mime, software);
            decodifica.configure(d, entrada, null, 0);
            decodifica.start();
            mp4 = new MediaMuxer(a.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            pasar(duracion, av);
        } finally { cerrar(); }
    }

    /** Ancho y alto finales: ya girados, sin pasar de MAXIMO y en multiplos de 16, que todos los equipos aceptan. */
    static int[] medidas(int w, int h, float proporcion, int giro) {
        float a = proporcion > 0 ? proporcion : (float) w / h, alto = Math.max(h, w / a), ancho = alto * a;
        float k = Math.min(1, MAXIMO / Math.max(ancho, alto));
        int x = Math.max(16, Math.round(ancho * k / 16) * 16), y = Math.max(16, Math.round(alto * k / 16) * 16);
        return giro % 180 == 0 ? new int[] {x, y} : new int[] {y, x};
    }

    private void pasar(long duracion, Avance av) throws IOException {
        MediaCodec.BufferInfo i = new MediaCodec.BufferInfo();
        boolean leido = false, decodificado = false, listo = false;
        int pista = -1, metidos = 0, dibujados = 0;
        long movimiento = System.nanoTime();
        while (!listo) {
            if (System.nanoTime() - movimiento > 6000000000L) throw new IOException("El decodificador no entregó imagen");
            if (!leido) {
                int k = decodifica.dequeueInputBuffer(2000);
                if (k >= 0) {
                    ByteBuffer b = decodifica.getInputBuffer(k);
                    int n = lector.readSampleData(b, 0);
                    if (n < 0) { decodifica.queueInputBuffer(k, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); leido = true; }
                    else {
                        decodifica.queueInputBuffer(k, 0, n, lector.getSampleTime(), 0);
                        lector.advance();
                        metidos++;
                    }
                }
            }
            // Lo que ya comprimio el codificador va al archivo
            while (true) {
                int k = codifica.dequeueOutputBuffer(i, decodificado ? 5000 : 0);
                if (k == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                if (k == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    pista = mp4.addTrack(codifica.getOutputFormat());
                    mp4.start();
                    escribiendo = true;
                }
                if (k < 0) continue;
                movimiento = System.nanoTime();
                ByteBuffer b = codifica.getOutputBuffer(k);
                if (i.size > 0 && (i.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && escribiendo) {
                    b.position(i.offset);
                    b.limit(i.offset + i.size);
                    mp4.writeSampleData(pista, b, i);
                }
                boolean fin = (i.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                codifica.releaseOutputBuffer(k, false);
                if (fin) { listo = true; break; }
            }
            if (decodificado || listo) continue;
            int k = decodifica.dequeueOutputBuffer(i, 2000);
            if (k < 0) continue;
            boolean fin = (i.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0, imagen = i.size > 0 || !fin;
            long us = i.presentationTimeUs;
            decodifica.releaseOutputBuffer(k, imagen);
            if (imagen) {
                esperarCuadro();
                dibujar();
                EGLExt.eglPresentationTimeANDROID(pantalla, lienzo, us * 1000);
                if (!EGL14.eglSwapBuffers(pantalla, lienzo)) throw new IOException("No se pudo dibujar");
                movimiento = System.nanoTime();
                if (++dibujados % 5 == 0 && !av.sigue((int) Math.min(99, us * 100 / duracion))) throw new Cancelado();
            }
            if (fin) { codifica.signalEndOfInputStream(); decodificado = true; }
        }
        if (dibujados < 2 || dibujados < metidos / 2) throw new IOException("El video quedó incompleto");
        escribiendo = false;
        mp4.stop();
    }

    // ---------- Dibujo ----------
    private static void bien(boolean b, String m) throws IOException { if (!b) throw new IOException("No se pudo preparar " + m); }

    private static int sombra(int tipo, String t) throws IOException {
        int s = GLES20.glCreateShader(tipo);
        GLES20.glShaderSource(s, t);
        GLES20.glCompileShader(s);
        int[] r = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, r, 0);
        bien(r[0] != 0, "el dibujo");
        return s;
    }

    private void preparar(int giro, int w, int h) throws IOException {
        pantalla = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        bien(EGL14.eglInitialize(pantalla, v, 0, v, 1), "la pantalla");
        int[] pide = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, 0x3142, 1, EGL14.EGL_NONE}; // 0x3142: EGL_RECORDABLE_ANDROID
        EGLConfig[] c = new EGLConfig[1];
        int[] n = new int[1];
        bien(EGL14.eglChooseConfig(pantalla, pide, 0, c, 0, 1, n, 0) && n[0] > 0, "los gráficos");
        contexto = EGL14.eglCreateContext(pantalla, c[0], EGL14.EGL_NO_CONTEXT, new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        lienzo = EGL14.eglCreateWindowSurface(pantalla, c[0], salida, new int[] {EGL14.EGL_NONE}, 0);
        bien(contexto != EGL14.EGL_NO_CONTEXT && lienzo != EGL14.EGL_NO_SURFACE
            && EGL14.eglMakeCurrent(pantalla, lienzo, lienzo, contexto), "el lienzo");
        programa = GLES20.glCreateProgram();
        GLES20.glAttachShader(programa, sombra(GLES20.GL_VERTEX_SHADER, "attribute vec4 p; attribute vec4 t; uniform mat4 g; uniform mat4 m; "
            + "varying vec2 v; void main() { gl_Position = g * p; v = (m * t).xy; }"));
        GLES20.glAttachShader(programa, sombra(GLES20.GL_FRAGMENT_SHADER, "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float; varying vec2 v; uniform samplerExternalOES s; void main() { gl_FragColor = texture2D(s, v); }"));
        GLES20.glLinkProgram(programa);
        GLES20.glGetProgramiv(programa, GLES20.GL_LINK_STATUS, v, 0);
        bien(v[0] != 0, "el dibujo");
        float[] q = {-1, -1, 0, 0, 1, -1, 1, 0, -1, 1, 0, 1, 1, 1, 1, 1}; // x, y, y su punto en la imagen
        cuadrado = ByteBuffer.allocateDirect(q.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        cuadrado.put(q);
        Matrix.setRotateM(giroM, 0, -giro, 0, 0, 1); // en OpenGL los grados van al reves del reloj
        int[] id = new int[1];
        GLES20.glGenTextures(1, id, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id[0]);
        for (int k : new int[] {GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER})
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, k, GLES20.GL_LINEAR);
        for (int k : new int[] {GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T})
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, k, GLES20.GL_CLAMP_TO_EDGE);
        textura = new SurfaceTexture(id[0]);
        textura.setOnFrameAvailableListener(this);
        entrada = new Surface(textura);
        GLES20.glViewport(0, 0, w, h);
    }

    @Override public void onFrameAvailable(SurfaceTexture s) { synchronized (aviso) { hayCuadro = true; aviso.notifyAll(); } }

    private void esperarCuadro() throws IOException {
        long limite = System.nanoTime() + 3000000000L;
        synchronized (aviso) {
            while (!hayCuadro) {
                long falta = (limite - System.nanoTime()) / 1000000;
                if (falta <= 0) throw new IOException("No llegó la imagen");
                try { aviso.wait(falta); } catch (InterruptedException e) { throw new Cancelado(); }
            }
            hayCuadro = false;
        }
        textura.updateTexImage();
        textura.getTransformMatrix(texM);
    }

    private void dibujar() {
        GLES20.glUseProgram(programa);
        int p = GLES20.glGetAttribLocation(programa, "p"), t = GLES20.glGetAttribLocation(programa, "t");
        cuadrado.position(0);
        GLES20.glVertexAttribPointer(p, 2, GLES20.GL_FLOAT, false, 16, cuadrado);
        GLES20.glEnableVertexAttribArray(p);
        cuadrado.position(2);
        GLES20.glVertexAttribPointer(t, 2, GLES20.GL_FLOAT, false, 16, cuadrado);
        GLES20.glEnableVertexAttribArray(t);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(programa, "g"), 1, false, giroM, 0);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(programa, "m"), 1, false, texM, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private void cerrar() {
        for (MediaCodec c : new MediaCodec[] {decodifica, codifica}) if (c != null) {
            try { c.stop(); } catch (RuntimeException e) { /* ya estaba mal */ }
            c.release();
        }
        if (mp4 != null) {
            try { if (escribiendo) mp4.stop(); } catch (RuntimeException e) { /* se descarta */ }
            mp4.release();
        }
        if (lector != null) lector.release();
        if (entrada != null) entrada.release();
        if (textura != null) textura.release();
        if (pantalla != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(pantalla, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (lienzo != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(pantalla, lienzo);
            if (contexto != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(pantalla, contexto);
            EGL14.eglReleaseThread(); // sin eglTerminate: la interfaz usa la misma pantalla
        }
        if (salida != null) salida.release();
    }
}
