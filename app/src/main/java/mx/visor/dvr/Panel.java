package mx.visor.dvr;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;
import java.util.Calendar;
import java.util.Locale;

/** Controles de la camara ampliada: calendario, linea de tiempo y reproduccion. */
class Panel extends LinearLayout implements LineaTiempo.Aviso {
    private static final String[] MESES = {"enero", "febrero", "marzo", "abril", "mayo", "junio", "julio", "agosto",
        "septiembre", "octubre", "noviembre", "diciembre"};
    private final Principal app;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Grabaciones grabaciones;
    private final LinearLayout arriba, abajo, extra;
    private final TextView hora;
    private final Button fecha, menos, pausa, mas, vivo, antes, luego, rapido, guardar;
    private final Dvr dvr;
    private int marca = -1; // inicio del fragmento a guardar
    private boolean guardando;
    private final LineaTiempo linea;
    private Camara camara;
    private Grabaciones.Dia dia;
    private long desfase, cargado;
    private boolean conDesfase, flotante;
    private int consulta; // descarta respuestas de una camara o un dia que ya no se ve
    private int pendiente = -1; // salto elegido que aun no se pide

    private final Runnable reloj = new Runnable() {
        @Override public void run() { mostrar(); ui.postDelayed(this, 500); }
    };
    private final Runnable esconder = new Runnable() {
        @Override public void run() {
            if (linea.ocupada()) { tocado(); return; }
            ocultar();
        }
    };
    private final Runnable saltar = new Runnable() {
        @Override public void run() { int s = pendiente; pendiente = -1; if (s >= 0) ir(s, true); }
    };

    Panel(Principal a, Dvr d) {
        super(a);
        app = a;
        dvr = d;
        grabaciones = new Grabaciones(d);
        setOrientation(VERTICAL);
        setPadding(a.px(8), a.px(6), a.px(8), a.px(6));
        setClickable(true); // que los toques no pasen a la camara
        arriba = new LinearLayout(a);
        arriba.setGravity(Gravity.CENTER_VERTICAL);
        abajo = new LinearLayout(a);
        abajo.setGravity(Gravity.CENTER);
        extra = new LinearLayout(a);
        extra.setGravity(Gravity.CENTER);
        fecha = boton("Hoy ▾", "Elegir fecha", new Runnable() { @Override public void run() { calendario(); } });
        hora = a.texto("", 17, 0xFFE8ECEE);
        hora.setGravity(Gravity.CENTER);
        hora.setSingleLine();
        vivo = boton("En vivo", "Ver en vivo", new Runnable() { @Override public void run() { enVivo(); } });
        menos = boton("−30", "Retroceder treinta segundos", new Runnable() { @Override public void run() { brincar(-30); } });
        antes = boton("|◀", "Evento anterior", new Runnable() { @Override public void run() { evento(false); } });
        luego = boton("▶|", "Evento siguiente", new Runnable() { @Override public void run() { evento(true); } });
        rapido = boton("1x", "Velocidad", new Runnable() { @Override public void run() { acelerar(); } });
        guardar = boton("Guardar video", "Guardar un fragmento", new Runnable() { @Override public void run() { marcar(); } });
        pausa = boton("❚❚", "Pausa", new Runnable() { @Override public void run() { pausar(); } });
        mas = boton("+30", "Adelantar treinta segundos", new Runnable() { @Override public void run() { brincar(30); } });
        linea = new LineaTiempo(a, this);
        setVisibility(GONE);
        acomodar(false);
    }

    private Button boton(String t, String descripcion, final Runnable r) {
        Button b = app.boton(t, false);
        b.setPadding(app.px(10), 0, app.px(10), 0);
        b.setContentDescription(descripcion);
        b.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) { r.run(); } });
        return b;
    }

    /** ancha: encima del video y en una sola fila, para telefonos acostados y teles. */
    void acomodar(boolean ancha) {
        flotante = ancha;
        View foco = findFocus();
        removeAllViews();
        arriba.removeAllViews();
        abajo.removeAllViews();
        extra.removeAllViews();
        setBackgroundColor(ancha ? 0xD912161A : 0xFF12161A);
        LayoutParams crece = new LayoutParams(0, -2, 1);
        LinearLayout medio = ancha ? arriba : abajo;
        arriba.addView(fecha);
        if (!ancha) arriba.addView(hora, crece);
        for (Button b : new Button[] {antes, menos, pausa, mas, luego}) {
            LayoutParams q = new LayoutParams(-2, -2);
            q.setMargins(app.px(3), 0, app.px(3), 0);
            medio.addView(b, q);
        }
        if (ancha) arriba.addView(hora, crece);
        LinearLayout otro = ancha ? arriba : extra;
        for (Button b : new Button[] {rapido, guardar}) {
            LayoutParams q = new LayoutParams(-2, -2);
            q.setMargins(app.px(3), 0, app.px(3), 0);
            otro.addView(b, q);
        }
        arriba.addView(vivo);
        addView(arriba, new LayoutParams(-1, -2));
        LayoutParams l = new LayoutParams(-1, -2);
        l.setMargins(0, app.px(4), 0, app.px(4));
        addView(linea, l);
        if (!ancha) {
            addView(abajo, new LayoutParams(-1, -2));
            LayoutParams q = new LayoutParams(-1, -2);
            q.setMargins(0, app.px(6), 0, 0);
            addView(extra, q);
        }
        if (foco != null) foco.requestFocus();
        tocado();
    }

    // ---------- Abrir y cerrar ----------
    /** Dia y segundo que se esta viendo; null si es en vivo. */
    long[] punto() { return camara != null && camara.grabando() ? new long[] {camara.grabacion().fecha, camara.posicion()} : null; }

    /** punto: momento que se estaba viendo en otra camara, para seguir en el mismo. */
    void abrir(Camara c, long[] punto) {
        cancelar();
        marca = -1;
        camara = c;
        dia = null;
        linea.dia(null, segundo());
        setVisibility(VISIBLE);
        ui.removeCallbacks(reloj);
        ui.post(reloj);
        tocado();
        if (punto != null) { cargar(punto[0], (int) punto[1], false); if (conDesfase) return; }
        else if (conDesfase) { cargar(hoy(), -1, false); return; }
        desfase = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis());
        final int n = ++consulta;
        new Thread() {
            @Override public void run() {
                final long d = grabaciones.desfase();
                ui.post(new Runnable() {
                    @Override public void run() {
                        desfase = d;
                        conDesfase = true;
                        if (n == consulta && camara != null && !camara.grabando()) cargar(hoy(), -1, false);
                    }
                });
            }
        }.start();
    }

    void cerrar() {
        cancelar();
        camara = null;
        consulta++;
        ui.removeCallbacksAndMessages(null);
        setVisibility(GONE);
    }

    private void cancelar() {
        linea.soltar();
        ui.removeCallbacks(saltar);
        pendiente = -1;
    }

    boolean abierto() { return camara != null && getVisibility() == VISIBLE; }

    void alternar() { if (abierto()) ocultar(); else aparecer(); }

    void aparecer() {
        if (camara == null) return;
        setVisibility(VISIBLE);
        tocado();
    }

    void ocultar() {
        if (camara == null) return;
        boolean f = hasFocus();
        setVisibility(GONE);
        if (f) camara.requestFocus();
    }

    /** Encima del video se esconde solo; abajo de el no estorba. */
    private void tocado() {
        ui.removeCallbacks(esconder);
        if (flotante && camara != null) ui.postDelayed(esconder, 7000);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent e) { tocado(); return super.dispatchTouchEvent(e); }
    @Override public boolean dispatchKeyEvent(KeyEvent e) { tocado(); return super.dispatchKeyEvent(e); }

    void enfocar() { aparecer(); linea.requestFocus(); }

    // ---------- Reproduccion ----------
    private long ahora() { return System.currentTimeMillis() + desfase; }
    private long hoy() { return Grabaciones.medianoche(ahora()); }
    private int segundo() { return (int) ((ahora() - hoy()) / 1000); }
    private boolean esHoy() { return dia == null || dia.fecha == hoy(); }

    /** Busca lo grabado ese dia; si reproducir es 0 o mas, empieza en ese segundo (o al inicio, si despues no hay nada). */
    private void cargar(final long f, final int reproducir, final boolean oDesdeElInicio) {
        final int n = ++consulta, canal = camara.canal;
        new Thread() {
            @Override public void run() {
                final Grabaciones.Dia d = grabaciones.dia(canal, f);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (n != consulta || camara == null) return;
                        dia = d;
                        cargado = System.currentTimeMillis();
                        linea.dia(d, esHoy() ? segundo() : Grabaciones.DIA);
                        if (reproducir >= 0) {
                            if (d.tramos.isEmpty()) app.aviso("No hay grabaciones de ese día.");
                            else ir(oDesdeElInicio && d.tramo(reproducir) == null ? d.tramos.get(0)[0] : reproducir, false);
                        }
                        mostrar();
                    }
                });
            }
        }.start();
    }

    private void ir(int s, boolean recargar) {
        if (camara == null) return;
        if (dia == null) { app.aviso("Un momento, estoy buscando las grabaciones."); return; }
        if (esHoy() && s >= segundo() - 3) { enVivo(); return; }
        int[] t = dia.tramo(s);
        if (t == null) {
            // Lo de hoy crece: volver a preguntar antes de decir que no hay
            if (recargar && esHoy() && System.currentTimeMillis() - cargado > 20000) { cargar(dia.fecha, s, false); return; }
            app.aviso(dia.tramos.isEmpty() ? "No hay grabaciones de ese día." : "No hay grabaciones después de esa hora.");
            return;
        }
        s = Math.max(s, t[0]);
        camara.verGrabacion(dia, s);
        linea.posicion(s);
        mostrar();
    }

    private void enVivo() {
        cancelar();
        if (camara == null) return;
        marca = -1;
        if (camara.grabando()) camara.enVivo();
        if (!esHoy()) { dia = null; linea.dia(null, segundo()); cargar(hoy(), -1, false); }
        mostrar();
    }

    private void brincar(int cuanto) {
        if (camara == null) return;
        int s = pendiente >= 0 ? pendiente : camara.grabando() ? camara.posicion() : segundo();
        pendiente = Math.max(0, Math.min(Grabaciones.DIA - 1, s + cuanto));
        ui.removeCallbacks(saltar);
        ui.postDelayed(saltar, 500); // varios toques seguidos se suman
        mostrar();
    }

    private void evento(boolean adelante) {
        if (camara == null) return;
        if (dia == null) { app.aviso("Un momento, estoy buscando las grabaciones."); return; }
        int s = dia.salto(pendiente >= 0 ? pendiente : camara.grabando() ? camara.posicion() : segundo(), adelante);
        if (s < 0) { app.aviso(!dia.conocido ? "El DVR no informó los eventos." : adelante ? "No hay más eventos ese día." : "No hay eventos antes."); return; }
        pendiente = s;
        ui.removeCallbacks(saltar);
        ui.postDelayed(saltar, 400);
        mostrar();
    }

    private void acelerar() {
        if (camara == null || !camara.grabando()) return;
        if (dvr.sinDescarga && dvr.sinEscala) { noAcelera(); return; }
        int v = camara.velocidad();
        camara.velocidad(v >= 8 ? 1 : v * 2);
        if (camara.pausada()) camara.seguir();
        mostrar();
    }

    void noAcelera() { app.aviso("Tu DVR no permite ver las grabaciones más rápido."); mostrar(); }

    /** Primer toque: inicio del fragmento. Segundo: fin, y se guarda. */
    private void marcar() {
        if (camara == null || !camara.grabando() || guardando) return;
        int s = camara.posicion();
        if (marca < 0) {
            marca = s;
            app.aviso("Inicio marcado. Avanza hasta el final y toca «Guardar hasta aquí».");
            mostrar();
            return;
        }
        final int a = Math.min(marca, s), b = Math.max(marca, s);
        if (b - a < 2) { marca = -1; app.aviso("Cancelado: el inicio y el final son el mismo momento."); mostrar(); return; }
        if (b - a > 3600) { app.aviso("El máximo es una hora. Acerca el final al inicio."); return; }
        final Grabaciones.Dia d = camara.grabacion();
        camara.pausar();
        new AlertDialog.Builder(app).setTitle("Guardar video")
            .setMessage("De " + reloj(a) + " a " + reloj(b) + " (" + ((b - a) / 60 > 0 ? (b - a) / 60 + " min " : "") + (b - a) % 60 + " s).")
            .setPositiveButton("Guardar", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface x, int i) { marca = -1; exportar(d, a, b); }
            })
            .setNeutralButton("Quitar marca", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface x, int i) { marca = -1; mostrar(); }
            })
            .setNegativeButton("Seguir eligiendo", null).show();
        mostrar();
    }

    private void exportar(final Grabaciones.Dia d, final int a, final int b) {
        guardando = true;
        final AlertDialog v = new AlertDialog.Builder(app).setTitle("Guardando video").setMessage("Empezando…")
            .setNegativeButton("Cancelar", null).setCancelable(false).show();
        final int giro = app.giro(d.canal);
        final float proporcion = app.proporcion(d.canal);
        final Handler principal = new Handler(Looper.getMainLooper()); // aunque se cierre el panel, avisa
        new Thread() {
            @Override public void run() {
                Exportador.Resultado u = null;
                String mal = null;
                try {
                    u = Exportador.guardar(app.getApplicationContext(), dvr, d, a, b, giro, proporcion, new Exportador.Avance() {
                        @Override public boolean sigue(final int p) {
                            principal.post(new Runnable() { @Override public void run() { if (v.isShowing()) v.setMessage(p + " %"); } });
                            return v.isShowing();
                        }
                    });
                } catch (IOException e) { mal = e.getMessage(); }
                final Exportador.Resultado listo = u;
                final String m = mal;
                principal.post(new Runnable() {
                    @Override public void run() {
                        guardando = false;
                        if (app.isDestroyed()) return;
                        boolean cancelado = !v.isShowing();
                        v.dismiss();
                        if (listo != null) app.guardado(listo.video, listo.incompleto);
                        else if (!cancelado) app.aviso("No se guardó el video. " + (m == null ? "" : m));
                    }
                });
            }
        }.start();
    }

    private void pausar() {
        if (camara == null || !camara.grabando()) return;
        if (camara.pausada()) camara.seguir(); else camara.pausar();
        mostrar();
    }

    /** La grabacion llego al final del dia. */
    void termino() {
        if (camara == null) return;
        if (esHoy()) { app.aviso("Se acabó lo grabado. De vuelta en vivo."); enVivo(); }
        else { camara.pausar(); app.aviso("Fin de las grabaciones de ese día."); mostrar(); }
    }

    @Override public void moviendo(int s) { ui.removeCallbacks(saltar); pendiente = -1; texto(s); }
    @Override public void elegido(int s) { ir(s, true); }

    private static String reloj(int s) { return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60); }

    private void texto(int s) { hora.setText(reloj(s)); if (marca >= 0) linea.marcas(marca, s); }

    private void mostrar() {
        if (camara == null) return;
        boolean g = camara.grabando();
        if (esHoy()) linea.limite(segundo());
        if (!linea.ocupada()) {
            int s = pendiente >= 0 ? pendiente : g ? camara.posicion() : segundo();
            linea.posicion(s);
            texto(s);
        }
        long f = dia == null ? hoy() : dia.fecha;
        Calendar c = Grabaciones.calendario(f);
        String t = (f == hoy() ? "Hoy" : f == hoy() - 86400000L ? "Ayer"
            : c.get(Calendar.DAY_OF_MONTH) + " " + MESES[c.get(Calendar.MONTH)].substring(0, 3)) + " ▾";
        if (!t.contentEquals(fecha.getText())) fecha.setText(t);
        String p = g && camara.pausada() ? "▶" : "❚❚";
        if (!p.contentEquals(pausa.getText())) { pausa.setText(p); pausa.setContentDescription(p.equals("▶") ? "Reproducir" : "Pausa"); }
        pausa.setEnabled(g);
        pausa.setAlpha(g ? 1 : 0.4f);
        String x = camara.velocidad() + "x", q = marca < 0 ? "Guardar video" : "Guardar hasta aquí";
        if (!x.contentEquals(rapido.getText())) rapido.setText(x);
        if (!q.contentEquals(guardar.getText())) guardar.setText(q);
        rapido.setVisibility(g ? VISIBLE : GONE);
        guardar.setVisibility(g && app.guardaVideos() ? VISIBLE : GONE);
        if (marca < 0) linea.marcas(-1, -1);
        vivo.setTextColor(g ? 0xFFE8ECEE : 0xFF6FD09A);
        String v = g ? "En vivo" : "● En vivo";
        if (!v.contentEquals(vivo.getText())) vivo.setText(v);
    }

    String diagnostico() { return "Grabaciones: " + grabaciones.detalle + "\nReloj del DVR: " + (conDesfase
        ? Math.round((desfase - java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis())) / 60000f) + " min de diferencia" : "sin consultar"); }

    // ---------- Calendario ----------
    private void calendario() {
        if (camara == null) return;
        final int canal = camara.canal;
        final Calendar mes = Grabaciones.calendario(dia == null ? hoy() : dia.fecha);
        mes.set(Calendar.DAY_OF_MONTH, 1);
        final LinearLayout l = new LinearLayout(app);
        l.setOrientation(VERTICAL);
        l.setPadding(app.px(12), app.px(12), app.px(12), 0);
        ScrollView rollo = new ScrollView(app); // acostado, el mes no cabe completo
        rollo.addView(l);
        final AlertDialog d = new AlertDialog.Builder(app).setView(rollo).setNegativeButton("Cerrar", null).show();
        dibujarMes(d, l, mes, canal, new int[1]);
    }

    private void dibujarMes(final AlertDialog d, final LinearLayout l, final Calendar mes, final int canal, final int[] turno) {
        final int este = ++turno[0];
        l.removeAllViews();
        LinearLayout cabeza = new LinearLayout(app);
        cabeza.setGravity(Gravity.CENTER_VERTICAL);
        final Button antes = app.boton("‹", false), luego = app.boton("›", false);
        antes.setContentDescription("Mes anterior");
        luego.setContentDescription("Mes siguiente");
        TextView nombre = app.texto(MESES[mes.get(Calendar.MONTH)] + " " + mes.get(Calendar.YEAR), 18, 0xFFE8ECEE);
        nombre.setGravity(Gravity.CENTER);
        cabeza.addView(antes);
        cabeza.addView(nombre, new LayoutParams(0, -2, 1));
        cabeza.addView(luego);
        l.addView(cabeza);
        OnClickListener cambiar = new OnClickListener() {
            @Override public void onClick(View v) {
                mes.add(Calendar.MONTH, v == antes ? -1 : 1);
                dibujarMes(d, l, mes, canal, turno);
            }
        };
        antes.setOnClickListener(cambiar);
        luego.setOnClickListener(cambiar);
        final long primero = mes.getTimeInMillis();
        final int total = mes.getActualMaximum(Calendar.DAY_OF_MONTH), hueco = mes.get(Calendar.DAY_OF_WEEK) - 1;
        boolean futuro = primero + total * 86400000L > hoy();
        luego.setEnabled(!futuro);
        luego.setAlpha(futuro ? 0.3f : 1);
        LinearLayout f = fila(l);
        for (String s : new String[] {"D", "L", "M", "M", "J", "V", "S"}) {
            TextView t = app.texto(s, 12, 0xFF9EAAB1);
            t.setGravity(Gravity.CENTER);
            f.addView(t, new LayoutParams(0, app.px(24), 1));
        }
        final Button[] botones = new Button[32];
        long elegido = dia == null ? hoy() : dia.fecha;
        for (int i = 0; i < 42; i++) {
            if (i % 7 == 0) { if (i >= hueco + total) break; f = fila(l); }
            final int n = i - hueco + 1;
            LayoutParams p = new LayoutParams(0, app.px(40), 1);
            p.setMargins(app.px(1), app.px(1), app.px(1), app.px(1));
            if (n < 1 || n > total) { f.addView(new View(app), p); continue; }
            final long cual = primero + (n - 1) * 86400000L;
            Button b = app.boton("" + n, false);
            b.setPadding(0, 0, 0, 0);
            b.setMinimumWidth(0);
            b.setMinimumHeight(0);
            b.setBackground(app.fondo(0xFF1B2126, cual == elegido ? 0xFFE8ECEE : 0xFF1B2126, 0xFFF0B64A));
            boolean si = cual <= hoy();
            b.setEnabled(si);
            b.setAlpha(si ? 1 : 0.3f);
            b.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    d.dismiss();
                    if (camara == null || camara.canal != canal) return;
                    int s = camara.grabando() ? camara.posicion() : segundo();
                    if (cual == hoy() && !camara.grabando()) s = 0;
                    cancelar();
                    marca = -1;
                    app.aviso("Buscando grabaciones…");
                    cargar(cual, s, true);
                }
            });
            botones[n] = b;
            f.addView(b, p);
        }
        final TextView pie = app.texto("Buscando días con grabación…", 13, 0xFF9EAAB1);
        pie.setPadding(0, app.px(8), 0, 0);
        l.addView(pie);
        final long marcado = elegido;
        new Thread() {
            private boolean alguno;
            @Override public void run() {
                final boolean bien = grabaciones.mes(canal, primero, new Grabaciones.Hallazgo() {
                    @Override public boolean dias(boolean[] v) {
                        final boolean[] c = v.clone();
                        for (boolean x : c) alguno |= x;
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (este != turno[0]) return;
                                for (int n = 1; n <= total; n++) if (c[n])
                                    botones[n].setBackground(app.fondo(0xFF2C666B, primero + (n - 1) * 86400000L == marcado ? 0xFFE8ECEE : 0xFF2C666B, 0xFFF0B64A));
                            }
                        });
                        return este == turno[0] && d.isShowing();
                    }
                });
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (este == turno[0]) pie.setText(!bien ? "El DVR no informó qué días grabó. Puedes elegir uno y probar."
                            : alguno ? "Los días en verde tienen grabación." : "No hay grabaciones en este mes.");
                    }
                });
            }
        }.start();
    }

    private LinearLayout fila(LinearLayout l) {
        LinearLayout f = new LinearLayout(app);
        l.addView(f, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, -2));
        return f;
    }
}
