package mx.visor.dvr;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.TextView;

/** Un cuadro de la pantalla: el video girado y con su formato, el nombre y el estado. */
class Camara extends ViewGroup implements TextureView.SurfaceTextureListener, Reproductor.Aviso {
    final int canal;
    int estado = Reproductor.CONECTANDO;
    Runnable alMedir, alTocar, alTerminar, alNoAcelerar;
    interface Deslizar { void hacia(int lado); }
    Deslizar alDeslizar;
    interface Zona { void elegida(float[] z); }
    private Zona alElegir; // se esta dibujando un recuadro
    private float[] zona; // izquierda, arriba, derecha, abajo; de 0 a 1 sobre la imagen sin girar
    private float zx, zy;
    private int velocidad = 1;
    private Grabaciones.Dia grabacion;
    private int desde;
    private boolean pausada, cambiando;
    private final Zoom zoom = new Zoom();
    private final GestureDetector gestos;
    private final ScaleGestureDetector pellizco;
    private final String titulo;
    private final Dvr dvr;
    private final Ajustes ajustes;
    private final TextureView video;
    private final TextView nombre, mensaje;
    private final Paint pincel = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;
    private Surface superficie;
    private Reproductor actual, previo;
    private boolean activa, ampliada, hdActual, huboImagen;
    private int anchoVideo, altoVideo, orden;
    private final Runnable reloj = new Runnable() {
        @Override public void run() {
            if (!activa || estado != Reproductor.CONECTANDO) return;
            mensaje.setVisibility(VISIBLE);
            mensaje.setText("Conectando…\n" + diagnostico());
            postDelayed(this, 1000);
        }
    };

    String diagnostico() { return superficie == null ? "Preparando la pantalla" : actual == null ? "Sin iniciar" : actual.diagnostico(); }

    /** El DVR ya mando video de este canal, aunque no se haya podido mostrar. */
    boolean conVideo() { return estado == Reproductor.VIVO || huboImagen || (actual != null && actual.llego); }

    String informe() {
        return "Canal " + canal + ": " + (estado == Reproductor.VIVO ? "con imagen" : mensaje.getText()) + "\n" + diagnostico();
    }

    Camara(Context c, Dvr d, Ajustes a, int canal, String texto, int orden) {
        super(c);
        titulo = texto;
        dvr = d; ajustes = a; this.canal = canal; this.orden = orden;
        dp = getResources().getDisplayMetrics().density;
        setBackgroundColor(0xFF090B0D);
        setClipChildren(true);
        setWillNotDraw(false);
        setFocusable(true);
        setClickable(true);
        setLongClickable(true);
        setContentDescription(texto);
        video = new TextureView(c);
        video.setSurfaceTextureListener(this);
        addView(video);
        mensaje = new TextView(c);
        mensaje.setTextColor(0xFFE8ECEE);
        mensaje.setTextSize(13);
        mensaje.setGravity(Gravity.CENTER);
        mensaje.setText("Conectando…");
        addView(mensaje);
        nombre = new TextView(c);
        nombre.setText(texto);
        nombre.setTextColor(0xFFE8ECEE);
        nombre.setTextSize(12);
        nombre.setSingleLine();
        nombre.setEllipsize(TextUtils.TruncateAt.END);
        nombre.setBackgroundColor(0xCC090B0D);
        nombre.setPadding((int) (20 * dp), (int) (3 * dp), (int) (8 * dp), (int) (3 * dp));
        addView(nombre);
        gestos = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (b.getPointerCount() > 1) return true;
                zoom.mover(-dx, -dy);
                aplicar();
                return true;
            }
            @Override public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                if (a == null || zoom.cerca() || alDeslizar == null) return false;
                float dx = b.getX() - a.getX();
                if (Math.abs(dx) < 70 * dp || Math.abs(dx) < 2 * Math.abs(b.getY() - a.getY()) || Math.abs(vx) < 300 * dp) return false;
                alDeslizar.hacia(dx < 0 ? 1 : -1);
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (zoom.cerca()) zoom.quitar();
                else zoom.hasta(3, e.getX() - getWidth() / 2f, e.getY() - getHeight() / 2f);
                aplicar();
                return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (alTocar != null) alTocar.run();
                return true;
            }
            @Override public void onLongPress(MotionEvent e) { if (!pellizco.isInProgress()) performLongClick(); }
        });
        pellizco = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private float px, py;
            @Override public boolean onScaleBegin(ScaleGestureDetector d) { px = d.getFocusX(); py = d.getFocusY(); return true; }
            @Override public boolean onScale(ScaleGestureDetector d) {
                zoom.mover(d.getFocusX() - px, d.getFocusY() - py);
                px = d.getFocusX();
                py = d.getFocusY();
                zoom.hasta(zoom.escala * d.getScaleFactor(), px - getWidth() / 2f, py - getHeight() / 2f);
                aplicar();
                return true;
            }
        });
        pellizco.setQuickScaleEnabled(false);
    }

    // ---------- Zoom: solo con la camara ampliada ----------
    @Override public boolean onTouchEvent(MotionEvent e) {
        if (!ampliada) return super.onTouchEvent(e);
        getParent().requestDisallowInterceptTouchEvent(true);
        if (alElegir != null) { trazar(e); return true; }
        pellizco.onTouchEvent(e);
        if (pellizco.isInProgress()) { // el pellizco ya mueve la imagen: que no la muevan dos a la vez
            MotionEvent c = MotionEvent.obtain(e);
            c.setAction(MotionEvent.ACTION_CANCEL);
            gestos.onTouchEvent(c);
            c.recycle();
        } else gestos.onTouchEvent(e);
        return true;
    }

    /** Deja dibujar un recuadro sobre la imagen; null termina. */
    void elegirZona(Zona z) { alElegir = z; }

    void marcarZona(float[] z) { zona = z; invalidate(); }

    private void trazar(MotionEvent e) {
        int g = ajustes.giro(canal), a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) { zx = e.getX(); zy = e.getY(); }
        float[] p = zoom.aImagen(zx, zy, video.getWidth(), video.getHeight(), g);
        float[] q = zoom.aImagen(e.getX(), e.getY(), video.getWidth(), video.getHeight(), g);
        float[] z = {Math.min(p[0], q[0]), Math.min(p[1], q[1]), Math.max(p[0], q[0]), Math.max(p[1], q[1])};
        for (int i = 0; i < 4; i++) z[i] = Math.max(0, Math.min(1, z[i]));
        zona = z;
        invalidate();
        if (a != MotionEvent.ACTION_UP) return;
        if (z[2] - z[0] < 0.03f || z[3] - z[1] < 0.03f) { zona = null; return; } // fue un toque, no un recuadro
        alElegir.elegida(z);
    }

    boolean cerca() { return ampliada && zoom.cerca(); }

    void quitarZoom() { zoom.quitar(); aplicar(); }

    /** Con el control remoto: 1x, 2x, 4x y de vuelta. */
    void acercar() {
        if (zoom.escala > 3.9f) zoom.quitar(); else zoom.hasta(zoom.escala < 1.9f ? 2 : 4, 0, 0);
        aplicar();
    }

    /** Con el control remoto: dx y dy valen -1, 0 o 1. */
    void mirar(int dx, int dy) { zoom.mover(-dx * getWidth() / 6f, -dy * getHeight() / 6f); aplicar(); }

    private void aplicar() {
        video.setScaleX(zoom.escala);
        video.setScaleY(zoom.escala);
        video.setTranslationX(zoom.x);
        video.setTranslationY(zoom.y);
        String t = zoom.cerca() ? titulo + "  " + String.format(java.util.Locale.US, "%.1fx", zoom.escala) : titulo;
        if (!t.contentEquals(nombre.getText())) nombre.setText(t);
        invalidate(); // el recuadro sigue a la imagen
    }

    /** Ancho entre alto con que se ve, ya girada. */
    float aspecto() {
        float a = sinGirar();
        return ajustes.vertical(canal) ? 1 / a : a;
    }

    private float sinGirar() {
        float a = ajustes.proporcion(canal);
        return a > 0 ? a : anchoVideo > 0 ? (float) anchoVideo / altoVideo : 16f / 9;
    }

    /** activa: debe reproducir. ampliada: ocupa toda la pantalla, siempre en HD. */
    void poner(boolean activa, boolean ampliada) {
        this.activa = activa;
        if (this.ampliada != ampliada) { quitarZoom(); alElegir = null; zona = null; }
        if (!ampliada && grabacion != null) { detener(); grabacion = null; pausada = false; velocidad = 1; cambiando = true; }
        this.ampliada = ampliada;
        revisar(false);
        vigilar();
    }

    /** Si tarda en aparecer la imagen, muestra en que paso va. */
    private void vigilar() {
        removeCallbacks(reloj);
        if (activa) postDelayed(reloj, 10000);
    }

    void revisar(boolean reiniciar) {
        boolean hd = ampliada || ajustes.hd(canal);
        boolean debe = activa && superficie != null && !(grabacion != null && pausada);
        if (actual != null && (!debe || hd != hdActual || reiniciar)) detener();
        if (debe && actual == null) {
            hdActual = hd;
            estado(null, Reproductor.CONECTANDO, "");
            actual = new Reproductor(dvr, canal, hd, superficie, previo, ampliada ? 0 : orden * 150L, this, grabacion, desde, grabacion == null ? 1 : velocidad);
            previo = null;
            vigilar();
        }
    }

    private void detener() {
        if (actual == null) return;
        if (actual.grabacion != null) desde = actual.posicion;
        actual.parar();
        previo = actual;
        actual = null;
    }

    // ---------- Grabaciones ----------
    boolean grabando() { return grabacion != null; }
    boolean pausada() { return pausada; }
    int posicion() { return actual != null && actual.grabacion != null ? actual.posicion : desde; }

    void verGrabacion(Grabaciones.Dia g, int segundo) {
        detener();
        grabacion = g;
        desde = segundo;
        pausada = false;
        cambiando = true;
        revisar(false);
    }

    int velocidad() { return velocidad; }

    /** Graba lo que llega en vivo; null deja de grabar. false si no hay imagen. */
    boolean grabar(Exportador e) {
        if (actual == null || (e != null && estado != Reproductor.VIVO)) return false;
        actual.grabadora = e;
        return true;
    }

    Grabaciones.Dia grabacion() { return grabacion; }

    void velocidad(int v) {
        if (v == velocidad) return;
        detener();
        velocidad = v;
        revisar(false);
    }

    void pausar() { detener(); pausada = true; mensaje.setVisibility(INVISIBLE); }

    void seguir() { pausada = false; revisar(false); }

    void enVivo() {
        detener();
        grabacion = null;
        pausada = false;
        velocidad = 1;
        cambiando = true; // la imagen que quedo es de la grabacion: que no parezca en vivo
        revisar(false);
    }

    Bitmap foto() {
        if (!huboImagen || anchoVideo == 0) return null;
        int h = altoVideo, w = Math.round(h * sinGirar());
        Bitmap b = video.getBitmap(w, h);
        int g = ajustes.giro(canal);
        if (b == null || g == 0) return b;
        Matrix m = new Matrix();
        m.postRotate(g);
        return Bitmap.createBitmap(b, 0, 0, w, h, m, true);
    }

    @Override public void estado(Reproductor r, int e, String detalle) {
        if (r != actual && r != null) return;
        if (e == Reproductor.LENTO) { velocidad(1); if (alNoAcelerar != null) alNoAcelerar.run(); return; }
        if (e == Reproductor.FIN) { if (alTerminar != null) alTerminar.run(); return; }
        estado = e;
        if (e == Reproductor.VIVO) { huboImagen = true; cambiando = false; }
        String t = e == Reproductor.VIVO || (e == Reproductor.CONECTANDO && huboImagen && !cambiando) ? ""
            : grabacion != null && e == Reproductor.CONECTANDO ? "Cargando grabación…"
            : grabacion != null && e == Reproductor.SIN_SENAL ? detalle
            : e == Reproductor.CONECTANDO ? "Conectando…"
            : e == Reproductor.ACCESO ? detalle : "Sin señal. Reintentando…\n" + detalle;
        mensaje.setText(t);
        mensaje.setVisibility(t.isEmpty() ? INVISIBLE : VISIBLE);
        mensaje.setBackgroundColor(huboImagen ? 0xB0090B0D : 0);
        invalidate();
    }

    @Override public void medida(Reproductor r, int w, int h) {
        if (r != actual || w <= 0 || h <= 0 || (w == anchoVideo && h == altoVideo)) return;
        anchoVideo = w;
        altoVideo = h;
        requestLayout();
        if (alMedir != null) alMedir.run();
    }

    @Override protected void onMeasure(int ms, int hs) {
        int w = MeasureSpec.getSize(ms), h = MeasureSpec.getSize(hs);
        float a = sinGirar();
        boolean v = ajustes.vertical(canal);
        float k = Math.min((v ? h : w) / a, v ? w : h); // alto del video antes de girar
        video.measure(MeasureSpec.makeMeasureSpec(Math.max(1, Math.round(k * a)), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(Math.max(1, Math.round(k)), MeasureSpec.EXACTLY));
        mensaje.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
        nombre.measure(MeasureSpec.makeMeasureSpec(Math.max(0, w - (int) (12 * dp)), MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST));
        setMeasuredDimension(w, h);
    }

    @Override protected void onLayout(boolean c, int l, int t, int r, int b) {
        int w = r - l, h = b - t, vw = video.getMeasuredWidth(), vh = video.getMeasuredHeight(), m = (int) (6 * dp);
        video.layout((w - vw) / 2, (h - vh) / 2, (w - vw) / 2 + vw, (h - vh) / 2 + vh);
        video.setPivotX(vw / 2f);
        video.setPivotY(vh / 2f);
        video.setRotation(ajustes.giro(canal));
        boolean v = ajustes.vertical(canal);
        zoom.medidas(v ? vh : vw, v ? vw : vh, w, h);
        video.setTranslationX(zoom.x);
        video.setTranslationY(zoom.y);
        mensaje.layout(0, 0, w, h);
        nombre.layout(m, h - m - nombre.getMeasuredHeight(), m + nombre.getMeasuredWidth(), h - m);
    }

    @Override protected void dispatchDraw(Canvas c) {
        super.dispatchDraw(c);
        pincel.setStyle(Paint.Style.FILL);
        pincel.setColor(estado == Reproductor.VIVO ? 0xFF6FD09A : estado == Reproductor.CONECTANDO ? 0xFFF0B64A : 0xFFFF9384);
        c.drawCircle(nombre.getLeft() + 11 * dp, (nombre.getTop() + nombre.getBottom()) / 2f, 4 * dp, pincel);
        if (zona != null) {
            int g = ajustes.giro(canal);
            float[] a = zoom.aVista(zona[0], zona[1], video.getWidth(), video.getHeight(), g);
            float[] b = zoom.aVista(zona[2], zona[3], video.getWidth(), video.getHeight(), g);
            float x0 = Math.min(a[0], b[0]), y0 = Math.min(a[1], b[1]), x1 = Math.max(a[0], b[0]), y1 = Math.max(a[1], b[1]);
            if (alElegir != null) { pincel.setColor(0x33F0B64A); c.drawRect(x0, y0, x1, y1, pincel); }
            pincel.setStyle(Paint.Style.STROKE);
            pincel.setColor(0xFFF0B64A);
            pincel.setStrokeWidth(2 * dp);
            c.drawRect(x0, y0, x1, y1, pincel);
        }
        if (isFocused() && !ampliada) { // marco para el control remoto
            pincel.setStyle(Paint.Style.STROKE);
            pincel.setColor(0xFFF0B64A);
            pincel.setStrokeWidth(4 * dp);
            c.drawRect(2 * dp, 2 * dp, getWidth() - 2 * dp, getHeight() - 2 * dp, pincel);
        }
    }

    @Override protected void onFocusChanged(boolean f, int d, android.graphics.Rect r) {
        super.onFocusChanged(f, d, r);
        invalidate();
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) {
        superficie = new Surface(s);
        huboImagen = false;
        revisar(false);
    }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture s) {
        superficie = null;
        huboImagen = false;
        revisar(false);
        return true;
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) { }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture s) { }
}
