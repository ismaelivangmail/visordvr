package mx.visor.dvr;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;

/** Regla de 24 horas que se arrastra bajo una marca fija. Dedo, pellizco o control remoto. */
class LineaTiempo extends View {
    interface Aviso { void moviendo(int segundo); void elegido(int segundo); }

    private final Aviso aviso;
    private final float dp;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ScaleGestureDetector pellizco;
    private Grabaciones.Dia dia;
    private float centro, ventana = 3 * 3600, xAntes, xInicio;
    private boolean tocando, arrastrando, pellizcado;
    private int limite = Grabaciones.DIA;
    private final Runnable confirmar = new Runnable() { @Override public void run() { teclas = false; aviso.elegido((int) centro); } };
    private boolean teclas;
    private int marcaA = -1, marcaB = -1;

    private java.util.List<Movimiento.Suceso> sucesos;
    static final int[] COLORES = {0xFFA3ADB3, 0xFFFF6B5E, 0xFF5FB0FF, 0xFFC79BFF}; // otro, persona, vehiculo, animal

    /** Momentos con movimiento encontrados; null los quita. */
    void sucesos(java.util.List<Movimiento.Suceso> l) { sucesos = l; invalidate(); }

    /** Fragmento elegido para guardar; -1 quita la marca. */
    void marcas(int a, int b) {
        if (a == marcaA && b == marcaB) return;
        marcaA = a;
        marcaB = b;
        invalidate();
    }

    LineaTiempo(Context c, Aviso a) {
        super(c);
        aviso = a;
        dp = getResources().getDisplayMetrics().density;
        setFocusable(true);
        setContentDescription("Línea de tiempo");
        pellizco = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                ventana = Math.max(600, Math.min(Grabaciones.DIA, ventana / d.getScaleFactor()));
                pellizcado = true;
                invalidate();
                return true;
            }
        });
        pellizco.setQuickScaleEnabled(false);
    }

    /** limite: segundo actual si es hoy; despues de el no hay nada que ver. */
    void dia(Grabaciones.Dia d, int limite) { dia = d; this.limite = limite; invalidate(); }

    void posicion(int s) {
        if (ocupada() || s == (int) centro) return;
        centro = s;
        invalidate();
    }

    void limite(int s) { limite = s; }

    boolean ocupada() { return tocando || teclas; }

    void soltar() { removeCallbacks(confirmar); tocando = teclas = false; }

    private float segundosPorPixel() { return ventana / Math.max(1, getWidth()); }

    private void mover(float a) {
        centro = Math.max(0, Math.min(Math.min(limite, Grabaciones.DIA - 1), a));
        aviso.moviendo((int) centro);
        invalidate();
    }

    @Override protected void onMeasure(int w, int h) { setMeasuredDimension(MeasureSpec.getSize(w), Math.round(64 * dp)); }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), x0 = w / 2, k = 1 / segundosPorPixel(), arriba = 22 * dp, abajo = h - 6 * dp;
        p.setStyle(Paint.Style.FILL);
        float a = x0 - centro * k, b = x0 + (Grabaciones.DIA - centro) * k;
        p.setColor(0xFF1B2126);
        c.drawRect(Math.max(0, a), arriba, Math.min(w, b), abajo, p);
        if (dia != null && dia.conocido)
            for (int vuelta = 0; vuelta < 2; vuelta++) // los eventos encima de lo continuo
                for (Grabaciones.Clip q : dia.clips) {
                    if (q.evento != (vuelta == 1)) continue;
                    float i = x0 + (q.ini - centro) * k, f = Math.max(i + dp, x0 + (q.fin - centro) * k);
                    if (f < 0 || i > w) continue;
                    p.setColor(q.evento ? 0xFFF0B64A : 0xFF3F8F96);
                    c.drawRect(Math.max(0, i), arriba, Math.min(w, f), abajo, p);
                }
        if (sucesos != null) synchronized (sucesos) {
            for (int v = 0; v < 2 * sucesos.size(); v++) { // primero lo no reconocido, encima lo demas
                Movimiento.Suceso q = sucesos.get(v % sucesos.size());
                if ((q.tipo == Analisis.OTRO) != (v < sucesos.size())) continue;
                p.setColor(COLORES[q.tipo]);
                float i = x0 + (q.ini - centro) * k, f = Math.max(i + 3 * dp, x0 + (q.fin - centro) * k);
                if (f >= 0 && i <= w) c.drawRect(i, q.tipo == Analisis.OTRO ? abajo - 7 * dp : (arriba + abajo) / 2, f, abajo, p);
            }
        }
        if (marcaA >= 0) {
            float i = x0 + (Math.min(marcaA, marcaB) - centro) * k, f = x0 + (Math.max(marcaA, marcaB) - centro) * k;
            p.setColor(0x66FFFFFF);
            c.drawRect(Math.max(0, i), arriba, Math.min(w, Math.max(f, i + dp)), abajo, p);
            p.setColor(0xFFFF9384);
            c.drawRect(i - dp, arriba, i + dp, abajo, p);
            c.drawRect(f - dp, arriba, f + dp, abajo, p);
        }
        int[] pasos = {60, 300, 600, 1800, 3600, 7200, 10800, 21600};
        int paso = pasos[pasos.length - 1];
        for (int i = pasos.length - 1; i >= 0; i--) if (pasos[i] * k >= 52 * dp) paso = pasos[i];
        p.setTextSize(11 * getResources().getDisplayMetrics().scaledDensity);
        p.setTextAlign(Paint.Align.CENTER);
        for (int s = 0; s <= Grabaciones.DIA; s += paso) {
            float x = x0 + (s - centro) * k;
            if (x < -40 * dp || x > w + 40 * dp) continue;
            p.setColor(0xFF9EAAB1);
            c.drawText(String.format(java.util.Locale.US, "%d:%02d", s / 3600, s / 60 % 60), x, 14 * dp, p);
            p.setColor(0x809EAAB1);
            c.drawRect(x - dp / 2, arriba, x + dp / 2, arriba + 7 * dp, p);
        }
        p.setColor(0xFFFFFFFF);
        c.drawRect(x0 - dp, arriba - 4 * dp, x0 + dp, h, p);
        if (isFocused()) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2 * dp);
            p.setColor(0xFFF0B64A);
            c.drawRect(dp, dp, w - dp, h - dp, p);
        }
    }

    @Override protected void onFocusChanged(boolean f, int d, android.graphics.Rect r) { super.onFocusChanged(f, d, r); invalidate(); }

    @Override public boolean onTouchEvent(MotionEvent e) {
        pellizco.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                removeCallbacks(confirmar);
                teclas = arrastrando = pellizcado = false;
                tocando = true;
                xInicio = xAntes = e.getX();
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (e.getPointerCount() > 1 || pellizcado) return true;
                if (!arrastrando && Math.abs(e.getX() - xInicio) > ViewConfiguration.get(getContext()).getScaledTouchSlop()) {
                    arrastrando = true;
                    xAntes = e.getX();
                }
                if (arrastrando) mover(centro - (e.getX() - xAntes) * segundosPorPixel());
                xAntes = e.getX();
                return true;
            case MotionEvent.ACTION_UP:
                tocando = false;
                if (pellizcado && !arrastrando) return true;
                if (!arrastrando) mover(centro + (e.getX() - getWidth() / 2f) * segundosPorPixel()); // tocar un punto va a el
                aviso.elegido((int) centro);
                return true;
            case MotionEvent.ACTION_CANCEL:
                tocando = false;
                return true;
        }
        return true;
    }

    @Override public boolean onKeyDown(int k, KeyEvent e) {
        if (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT) {
            int n = e.getRepeatCount(), paso = n > 25 ? 600 : n > 8 ? 180 : 60;
            teclas = true;
            mover(centro + (k == KeyEvent.KEYCODE_DPAD_LEFT ? -paso : paso));
            removeCallbacks(confirmar);
            postDelayed(confirmar, 900);
            return true;
        }
        if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER) {
            if (teclas) { removeCallbacks(confirmar); confirmar.run(); }
            return true;
        }
        return super.onKeyDown(k, e);
    }
}
