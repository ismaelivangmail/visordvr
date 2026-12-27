package mx.visor.dvr;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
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
    private final LinearLayout arriba, abajo, busqueda;
    private final TextView estado;
    private Busqueda busca;
    private boolean dibujando;
    private final TextView hora;
    private final Button fecha, buscar, verTodos, quitar, menos, pausa, mas, vivo, rapido, guardar;
    private final Dvr dvr;
    private int marca = -1; // donde empezo a grabar
    private Exportador directo; // grabando en vivo
    private String horaDirecto;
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
            if (linea.ocupada() || dibujando) { tocado(); return; }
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
        fecha = boton("Hoy ▾", "Elegir fecha", new Runnable() { @Override public void run() { calendario(); } });
        hora = a.texto("", 17, 0xFFE8ECEE);
        hora.setGravity(Gravity.CENTER);
        hora.setSingleLine();
        vivo = boton("En vivo", "Ver en vivo", new Runnable() { @Override public void run() { enVivo(); } });
        menos = boton("−30", "Retroceder treinta segundos", new Runnable() { @Override public void run() { brincar(-30); } });
        rapido = boton("1x", "Velocidad", new Runnable() { @Override public void run() { acelerar(); } });
        guardar = boton("● Grabar", "Grabar video", new Runnable() { @Override public void run() { if (grabando()) detener(); else grabar(); } });
        guardar.setTextColor(0xFFFF9384);
        pausa = boton("❚❚", "Pausa", new Runnable() { @Override public void run() { pausar(); } });
        mas = boton("+30", "Adelantar treinta segundos", new Runnable() { @Override public void run() { brincar(30); } });
        linea = new LineaTiempo(a, this);
        buscar = boton("Buscar", "Buscar personas o movimiento en una zona", new Runnable() { @Override public void run() { dibujar(); } });
        busqueda = new LinearLayout(a);
        busqueda.setGravity(Gravity.CENTER_VERTICAL);
        busqueda.setVisibility(GONE);
        estado = a.texto("", 13, 0xFFE8ECEE);
        verTodos = boton("Ver", "Ver los movimientos encontrados", new Runnable() { @Override public void run() { resultados(); } });
        quitar = boton("✕", "Cerrar la búsqueda", new Runnable() { @Override public void run() { quitarBusqueda(); } });
        busqueda.addView(estado, new LayoutParams(0, -2, 1));
        busqueda.addView(verTodos);
        LayoutParams aparte = new LayoutParams(-2, -2);
        aparte.setMargins(a.px(6), 0, 0, 0);
        busqueda.addView(quitar, aparte);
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
        setBackgroundColor(ancha ? 0xD912161A : 0xFF12161A);
        LayoutParams crece = new LayoutParams(0, -2, 1);
        LinearLayout medio = ancha ? arriba : abajo;
        arriba.addView(fecha);
        if (!ancha) arriba.addView(hora, crece);
        for (Button b : new Button[] {rapido, menos, pausa, mas, guardar}) {
            LayoutParams q = new LayoutParams(-2, -2);
            q.setMargins(app.px(3), 0, app.px(3), 0);
            medio.addView(b, q);
        }
        if (ancha) arriba.addView(hora, crece);
        LayoutParams z = new LayoutParams(-2, -2);
        z.setMargins(0, 0, app.px(6), 0);
        arriba.addView(buscar, z);
        arriba.addView(vivo);
        buscar.setVisibility(app.esTele() ? GONE : VISIBLE); // el recuadro se dibuja con el dedo
        LayoutParams y = new LayoutParams(-1, -2);
        y.setMargins(0, 0, 0, app.px(6));
        addView(busqueda, y);
        addView(arriba, new LayoutParams(-1, -2));
        LayoutParams l = new LayoutParams(-1, -2);
        l.setMargins(0, app.px(4), 0, app.px(4));
        addView(linea, l);
        if (!ancha) addView(abajo, new LayoutParams(-1, -2));
        if (foco != null) foco.requestFocus();
        tocado();
    }

    // ---------- Abrir y cerrar ----------
    /** Dia y segundo que se esta viendo; null si es en vivo. */
    long[] punto() { return camara != null && camara.grabando() ? new long[] {camara.grabacion().fecha, camara.posicion()} : null; }

    /** punto: momento que se estaba viendo en otra camara, para seguir en el mismo. */
    void abrir(Camara c, long[] punto) {
        detener();
        quitarBusqueda();
        cancelar();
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
        detener();
        quitarBusqueda();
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

    void alternar() { if (dibujando) return; if (abierto()) ocultar(); else aparecer(); }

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
                        if (busca != null && busca.dia.fecha != d.fecha) quitarBusqueda();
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
        detener(); // al saltar a otro momento, guarda lo que llevaba
        s = Math.max(s, t[0]);
        camara.verGrabacion(dia, s);
        linea.posicion(s);
        mostrar();
    }

    private void enVivo() {
        cancelar();
        if (camara == null) return;
        if (camara.grabando()) { detener(); camara.enVivo(); }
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

    private void acelerar() {
        if (camara == null || !camara.grabando()) return;
        if (dvr.sinDescarga && dvr.sinEscala) { noAcelera(); return; }
        int v = camara.velocidad();
        camara.velocidad(v >= 8 ? 1 : v * 2);
        if (camara.pausada()) camara.seguir();
        mostrar();
    }

    void noAcelera() { app.aviso("Tu DVR no permite ver las grabaciones más rápido."); mostrar(); }

    private boolean grabando() { return marca >= 0 || directo != null; }

    private void grabar() {
        if (camara == null) return;
        if (camara.grabando()) { marca = pendiente >= 0 ? pendiente : camara.posicion(); mostrar(); return; }
        Exportador e = Exportador.enVivo(app.getApplicationContext(), app.giro(camara.canal), app.proporcion(camara.canal));
        if (!camara.grabar(e)) { app.aviso("Espera a que aparezca la imagen."); return; }
        directo = e;
        horaDirecto = new Grabaciones.Dia(hoy(), camara.canal, null).hora(segundo());
        mostrar();
    }

    /** Termina y guarda. Tambien se llama al saltar, cambiar de camara o salir: lo grabado no se pierde. */
    void detener() {
        if (camara == null || !grabando()) return;
        final int canal = camara.canal;
        final boolean compatible = app.paraCompartir() && (app.giro(canal) != 0 || app.proporcion(canal) > 0);
        if (directo != null) {
            final Exportador e = directo;
            final String h = horaDirecto;
            directo = null;
            camara.grabar(null);
            if (e.segundos() < 1) { app.aviso("La grabación fue demasiado corta."); e.limpiar(); mostrar(); return; }
            exportar(new Tarea() {
                @Override public Exportador.Resultado hacer(Exportador.Avance a) throws IOException {
                    try { return e.terminar(app.getApplicationContext(), canal, h, compatible, a); } finally { e.limpiar(); }
                }
            });
        } else {
            final int s = camara.posicion(), a = Math.min(marca, s), b = Math.min(Math.max(marca, s), a + 3600);
            final Grabaciones.Dia d = camara.grabacion();
            marca = -1;
            if (d == null || b - a < 2) { app.aviso("La grabación fue demasiado corta."); mostrar(); return; }
            final int giro = app.giro(canal);
            final float proporcion = app.proporcion(canal);
            exportar(new Tarea() {
                @Override public Exportador.Resultado hacer(Exportador.Avance v) throws IOException {
                    return Exportador.guardar(app.getApplicationContext(), dvr, d, a, b, giro, proporcion, compatible, v);
                }
            });
        }
        mostrar();
    }

    // ---------- Busqueda de movimiento ----------
    private void dibujar() {
        if (camara == null) return;
        if (dia == null) { app.aviso("Un momento, estoy buscando las grabaciones."); return; }
        if (dia.tramos.isEmpty()) { app.aviso("No hay grabaciones de ese día."); return; }
        quitarBusqueda();
        dibujando = true;
        verTodos.setVisibility(GONE);
        busqueda.setVisibility(VISIBLE);
        estado.setText("Dibuja con el dedo un recuadro sobre la zona que quieres revisar.");
        camara.elegirZona(new Camara.Zona() { @Override public void elegida(float[] z) { rango(z); } });
    }

    private void rango(final float[] z) {
        final boolean g = camara.grabando();
        final int s = g ? camara.posicion() : segundo(), tope = esHoy() ? segundo() : Grabaciones.DIA;
        String[] t = g ? new String[] {"1 hora, desde las " + reloj(s).substring(0, 5), "3 horas, desde las " + reloj(s).substring(0, 5), "Todo el día"}
            : new String[] {"La última hora", "Las últimas 3 horas", "Todo hoy"};
        new AlertDialog.Builder(app).setTitle("¿Qué rato reviso?").setItems(t, new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int i) {
                if (camara == null || dia == null) return;
                int a = i == 2 ? 0 : g ? s : Math.max(0, s - (i == 0 ? 3600 : 10800));
                int b = i == 2 || !g ? tope : Math.min(tope, s + (i == 0 ? 3600 : 10800));
                empezar(z, a, b);
            }
        }).setNegativeButton("Dibujar otra vez", null).show();
    }

    private void empezar(float[] z, int a, int b) {
        dibujando = false;
        camara.elegirZona(null);
        camara.marcarZona(z);
        final int canal = camara.canal;
        busca = new Busqueda(app.getAssets(), dvr, dia, z, a, b, app.giro(canal), app.proporcion(canal), new Busqueda.Aviso() {
            @Override public void avance(Busqueda q) { if (q == busca) mostrarBusqueda(); }
        });
        linea.sucesos(busca.sucesos);
        mostrarBusqueda();
        tocado();
    }

    private void mostrarBusqueda() {
        int[] n = new int[4];
        synchronized (busca.sucesos) { for (Movimiento.Suceso q : busca.sucesos) n[q.tipo]++; }
        String que = "";
        for (int i = 1; i < 4; i++) if (n[i] > 0) que += (que.isEmpty() ? "" : ", ") + n[i] + " " + (n[i] == 1 ? UNO[i] : VARIOS[i]);
        if (que.isEmpty()) que = "nadie";
        if (n[0] > 0) que += " · " + n[0] + (n[0] == 1 ? " cambio sin reconocer" : " cambios sin reconocer");
        estado.setText(busca.error != null ? busca.error + (busca.sucesos.isEmpty() ? "" : " Encontré: " + que + ".")
            : busca.acabo ? "Listo: " + que : "Revisando " + busca.porcentaje() + " %: " + que);
        verTodos.setVisibility(busca.sucesos.isEmpty() ? GONE : VISIBLE);
        linea.invalidate();
        if (lista != null) lista.notifyDataSetChanged();
        if (busca.acabo && getVisibility() != VISIBLE) app.aviso("Terminé de revisar: " + que + ".");
    }

    private void quitarBusqueda() {
        dibujando = false;
        if (busca != null) busca.parar();
        busca = null;
        linea.sucesos(null);
        busqueda.setVisibility(GONE);
        if (camara != null) { camara.elegirZona(null); camara.marcarZona(null); }
    }

    private BaseAdapter lista;
    private static final String[] UNO = {"Cambio de luz u otro", "persona", "vehículo", "animal"}, VARIOS = {"", "personas", "vehículos", "animales"};

    private void resultados() {
        if (busca == null) return;
        boolean alguno = false;
        synchronized (busca.sucesos) { for (Movimiento.Suceso q : busca.sucesos) alguno |= q.tipo != Analisis.OTRO; }
        resultados(!alguno);
    }

    /** otros: lo que cambio sin reconocerse, que casi siempre son luces. Se deja a la mano por si algo se escapo. */
    private void resultados(final boolean otros) {
        if (busca == null) return;
        final java.util.List<Movimiento.Suceso> todos = busca.sucesos, l = new java.util.ArrayList<Movimiento.Suceso>();
        juntar(todos, l, otros);
        lista = new BaseAdapter() {
            @Override public void notifyDataSetChanged() { juntar(todos, l, otros); super.notifyDataSetChanged(); }
            @Override public int getCount() { return l.size(); }
            @Override public Object getItem(int i) { return l.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View v, ViewGroup g) {
                LinearLayout f = (LinearLayout) v;
                if (f == null) {
                    f = new LinearLayout(app);
                    f.setGravity(Gravity.CENTER_VERTICAL);
                    f.setPadding(app.px(16), app.px(5), app.px(16), app.px(5));
                    ImageView m = new ImageView(app);
                    m.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    f.addView(m, new LayoutParams(app.px(120), app.px(90)));
                    TextView t = app.texto("", 16, 0xFFE8ECEE);
                    t.setPadding(app.px(14), 0, 0, 0);
                    f.addView(t);
                }
                Movimiento.Suceso s = l.get(i);
                ((ImageView) f.getChildAt(0)).setImageBitmap((Bitmap) s.miniatura);
                ((TextView) f.getChildAt(1)).setTextColor(s.tipo == Analisis.OTRO ? 0xFFE8ECEE : LineaTiempo.COLORES[s.tipo]);
                int d = s.fin - s.ini;
                ((TextView) f.getChildAt(1)).setText(reloj(s.ini) + "\n" + (s.tipo == Analisis.OTRO ? "" : Character.toUpperCase(UNO[s.tipo].charAt(0)) + UNO[s.tipo].substring(1) + " · ") + (d >= 60 ? d / 60 + " min " + d % 60 + " s" : d + " s"));
                return f;
            }
        };
        AlertDialog d = new AlertDialog.Builder(app).setTitle(otros ? "Cambios sin reconocer" : "Reconocidos").setAdapter(lista, new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface x, int i) { if (camara != null) ir(Math.max(0, l.get(i).ini - 2), false); }
        }).setNegativeButton("Cerrar", null).setNeutralButton(otros ? "Ver reconocidos" : "Ver el resto", new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface x, int i) { ui.post(new Runnable() { @Override public void run() { resultados(!otros); } }); }
        }).create();
        final BaseAdapter mia = lista; // al pasar de una lista a otra, la nueva ya esta puesta cuando se cierra la anterior
        d.setOnDismissListener(new DialogInterface.OnDismissListener() { @Override public void onDismiss(DialogInterface x) { if (lista == mia) lista = null; } });
        d.show();
    }

    private static void juntar(java.util.List<Movimiento.Suceso> todos, java.util.List<Movimiento.Suceso> l, boolean otros) {
        l.clear();
        synchronized (todos) { for (Movimiento.Suceso q : todos) if ((q.tipo == Analisis.OTRO) == otros) l.add(q); }
    }

    private interface Tarea { Exportador.Resultado hacer(Exportador.Avance a) throws IOException; }

    private void exportar(final Tarea t) {
        final AlertDialog v = new AlertDialog.Builder(app).setTitle("Guardando video").setMessage("Empezando…")
            .setNegativeButton("Descartar", null).setCancelable(false).show();
        final Handler principal = new Handler(Looper.getMainLooper()); // aunque se cierre el panel, avisa
        new Thread() {
            @Override public void run() {
                Exportador.Resultado u = null;
                String mal = null;
                try {
                    u = t.hacer(new Exportador.Avance() {
                        @Override public boolean sigue(final int p) {
                            principal.post(new Runnable() { @Override public void run() { if (v.isShowing()) v.setMessage(p + " %"); } });
                            return v.isShowing();
                        }
                    });
                } catch (IOException e) { mal = e.getMessage();
                } catch (RuntimeException e) { mal = "Este equipo no pudo crear el video."; }
                final Exportador.Resultado listo = u;
                final String m = mal;
                principal.post(new Runnable() {
                    @Override public void run() {
                        if (app.isDestroyed()) return;
                        boolean cancelado = !v.isShowing();
                        v.dismiss();
                        if (listo != null) app.guardado(listo);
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
        detener();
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
        if (directo != null && directo.lleno()) { app.aviso("Se detuvo la grabación."); detener(); return; }
        if (marca >= 0 && Math.abs(camara.posicion() - marca) >= 3600) { app.aviso("Llegó al máximo de una hora."); detener(); return; }
        long f = dia == null ? hoy() : dia.fecha;
        Calendar c = Grabaciones.calendario(f);
        String t = (f == hoy() ? "Hoy" : f == hoy() - 86400000L ? "Ayer"
            : c.get(Calendar.DAY_OF_MONTH) + " " + MESES[c.get(Calendar.MONTH)].substring(0, 3)) + " ▾";
        if (!t.contentEquals(fecha.getText())) fecha.setText(t);
        String p = g && camara.pausada() ? "▶" : "❚❚";
        if (!p.contentEquals(pausa.getText())) { pausa.setText(p); pausa.setContentDescription(p.equals("▶") ? "Reproducir" : "Pausa"); }
        pausa.setEnabled(g);
        pausa.setAlpha(g ? 1 : 0.4f);
        String x = camara.velocidad() + "x", q = "● Grabar";
        if (grabando()) { int n = directo != null ? directo.segundos() : Math.abs(camara.posicion() - marca); q = String.format(Locale.US, "■ %d:%02d", n / 60, n % 60); }
        if (!x.contentEquals(rapido.getText())) rapido.setText(x);
        if (!q.contentEquals(guardar.getText())) { guardar.setText(q); guardar.setContentDescription(grabando() ? "Detener y guardar" : "Grabar video"); }
        rapido.setVisibility(g ? VISIBLE : GONE);
        guardar.setVisibility(app.guardaVideos() ? VISIBLE : GONE);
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
                    detener();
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
