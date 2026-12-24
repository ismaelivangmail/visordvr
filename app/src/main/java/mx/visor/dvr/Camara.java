package mx.visor.dvr;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.TextView;

/** Un cuadro de la pantalla: el video girado y con su formato, el nombre y el estado. */
class Camara extends ViewGroup implements TextureView.SurfaceTextureListener, Reproductor.Aviso {
    final int canal;
    int estado = Reproductor.CONECTANDO;
    Runnable alMedir;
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
        boolean debe = activa && superficie != null;
        if (actual != null && (!debe || hd != hdActual || reiniciar)) {
            actual.parar();
            previo = actual;
            actual = null;
        }
        if (debe && actual == null) {
            hdActual = hd;
            estado(null, Reproductor.CONECTANDO, "");
            actual = new Reproductor(dvr, canal, hd, superficie, previo, ampliada ? 0 : orden * 150L, this);
            previo = null;
            vigilar();
        }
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
        estado = e;
        if (e == Reproductor.VIVO) huboImagen = true;
        String t = e == Reproductor.VIVO || (e == Reproductor.CONECTANDO && huboImagen) ? ""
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
        mensaje.layout(0, 0, w, h);
        nombre.layout(m, h - m - nombre.getMeasuredHeight(), m + nombre.getMeasuredWidth(), h - m);
    }

    @Override protected void dispatchDraw(Canvas c) {
        super.dispatchDraw(c);
        pincel.setStyle(Paint.Style.FILL);
        pincel.setColor(estado == Reproductor.VIVO ? 0xFF6FD09A : estado == Reproductor.CONECTANDO ? 0xFFF0B64A : 0xFFFF9384);
        c.drawCircle(nombre.getLeft() + 11 * dp, (nombre.getTop() + nombre.getBottom()) / 2f, 4 * dp, pincel);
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
