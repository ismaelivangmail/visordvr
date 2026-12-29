package mx.visor.dvr;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.UiModeManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

public class Principal extends Activity {
    private static final int FONDO = 0xFF12161A, PANEL = 0xFF1B2126, LINEA = 0xFF3A454D, TEXTO = 0xFFE8ECEE,
        SUAVE = 0xFF9EAAB1, ACENTO = 0xFFF0B64A, ROJO = 0xFFFF9384;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Ajustes ajustes;
    private boolean tele, visible;
    private float dp;
    // Conexion
    private EditText host, alias, usuario, clave, rtsp, http, canales;
    private CheckBox recordar, auto;
    private TextView error;
    private Button conectar;
    private int intento;
    private String mudanza, mudanzaA; // direccion anterior del DVR que se va a conectar, si cambio
    private final Set<String> rechazados = new HashSet<String>(); // DVR que no aceptaron la clave: no insistir
    private boolean soloManual; // tras desconectar o una clave rechazada no se conecta por su cuenta
    // Visor
    private Dvr dvr;
    private List<String> nombres;
    private FrameLayout visor;
    private LinearLayout barra;
    private TextView titulo;
    private ScrollView rollo;
    private Rejilla rejilla;
    private Button puntos;
    private LinearLayout columna;
    private Panel panel;
    private int desplazado;

    private final Runnable reintentar = new Runnable() { @Override public void run() { if (dvr == null && visible) conectar(true); } };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        vigilar();
        ajustes = new Ajustes(this);
        Reproductor.memoria = ajustes.g;
        File[] restos = getCacheDir().listFiles(); // videos a medias de otra vez
        if (restos != null) for (File r : restos) if (r.getName().endsWith(".mp4")) r.delete();
        dp = getResources().getDisplayMetrics().density;
        UiModeManager m = (UiModeManager) getSystemService(Context.UI_MODE_SERVICE);
        tele = m.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION;
        formulario();
        mostrarFallo();
        buscarVersion(false);
    }

    /** Si la app se cierra por un error, lo guarda para mostrarlo al abrirla otra vez. */
    private void vigilar() {
        final File f = new File(getFilesDir(), "fallo.txt");
        final Thread.UncaughtExceptionHandler antes = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    PrintWriter w = new PrintWriter(f, "UTF-8");
                    w.println("Visor DVR, " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE);
                    e.printStackTrace(w);
                    w.close();
                } catch (Exception x) { /* no se pudo guardar */ }
                if (antes != null) antes.uncaughtException(t, e);
            }
        });
    }

    private void mostrarFallo() {
        File f = new File(getFilesDir(), "fallo.txt");
        if (!f.exists()) return;
        soloManual = true; // no repetir solo lo que la cerro
        try {
            byte[] b = new byte[(int) Math.min(f.length(), 1500)];
            FileInputStream in = new FileInputStream(f);
            int n = Math.max(0, in.read(b));
            in.close();
            new AlertDialog.Builder(this).setTitle("La app se cerró por un error").setMessage("Manda una captura de esto:\n\n"
                + new String(b, 0, n, "UTF-8")).setPositiveButton("Entendido", null).show();
        } catch (IOException e) { /* sin detalle */ }
        f.delete();
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        if (dvr != null) { activar(); revisarRed(); }
        else if (!soloManual && auto.isChecked() && clave.length() > 0 && conectar.isEnabled()) conectar(true);
    }

    /** Al volver a la app en la otra casa: si este DVR ya no esta y otro si, se cambia solo. */
    private void revisarRed() {
        final Dvr d = dvr;
        final List<Dvr> l = ajustes.todos();
        if (l.size() < 2 || !ajustes.g.getBoolean("auto", false)) return;
        new Thread() {
            @Override public void run() {
                if (Buscador.responde(d, 3000)) return;
                try { Thread.sleep(1500); } catch (InterruptedException e) { return; } // el Wi-Fi puede estar despertando
                if (Buscador.responde(d, 3000)) return;
                boolean otro = false;
                for (Dvr q : l) otro |= !q.host.equals(d.host) && !q.clave.isEmpty() && Buscador.responde(q, 3000);
                if (!otro) return;
                ui.post(new Runnable() { @Override public void run() { if (dvr == d && visible) { salir(); conectar(true); } } });
            }
        }.start();
    }

    /** Cierra las camaras y vuelve a la pantalla de conexion. */
    private void salir() {
        panel.cerrar();
        for (int i = 0; i < rejilla.getChildCount(); i++) rejilla.camara(i).poner(false, false);
        formulario();
    }

    @Override protected void onStop() {
        visible = false;
        if (dvr != null) panel.detener(); // guarda antes de apagar las camaras
        ui.removeCallbacks(reintentar);
        if (dvr != null) activar();
        super.onStop();
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        if (dvr != null) acomodar();
    }

    @Override public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f && dvr != null) pantalla();
    }

    int px(float v) { return Math.round(v * dp); }

    void aviso(String t) { Toast.makeText(this, t, Toast.LENGTH_LONG).show(); }

    // ---------- Pantalla de conexion ----------
    private GradientDrawable caja(int fondo, int borde, int grueso) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fondo);
        g.setCornerRadius(px(6));
        g.setStroke(px(grueso), borde);
        return g;
    }

    /** Fondo con marco visible al enfocar con el control remoto. */
    StateListDrawable fondo(int color, int borde, int foco) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[] {android.R.attr.state_focused}, caja(color, foco, 2));
        s.addState(new int[] {android.R.attr.state_pressed}, caja(color, foco, 2));
        s.addState(new int[] {}, caja(color, borde, 1));
        return s;
    }

    TextView texto(String t, int sp, int color) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(sp);
        v.setTextColor(color);
        return v;
    }

    private EditText campo(LinearLayout l, String nombre, String valor, int tipo) {
        TextView e = texto(nombre, 14, TEXTO);
        e.setPadding(0, px(10), 0, px(4));
        l.addView(e);
        EditText t = new EditText(this);
        t.setId(View.generateViewId());
        e.setLabelFor(t.getId());
        t.setInputType(tipo);
        t.setText(valor);
        t.setTextSize(16);
        t.setTextColor(TEXTO);
        t.setHintTextColor(SUAVE);
        t.setSingleLine();
        t.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        t.setPadding(px(12), px(10), px(12), px(10));
        t.setBackground(fondo(PANEL, LINEA, ACENTO));
        l.addView(t, new LinearLayout.LayoutParams(-1, -2));
        return t;
    }

    Button boton(String t, boolean fuerte) {
        Button b = new Button(this);
        b.setText(t);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setStateListAnimator(null);
        b.setMinHeight(0);
        b.setMinimumHeight(px(44));
        b.setMinWidth(0);
        b.setMinimumWidth(px(44));
        b.setPadding(px(14), 0, px(14), 0);
        b.setTextColor(fuerte ? 0xFF1D1503 : TEXTO);
        b.setBackground(fuerte ? fondo(ACENTO, ACENTO, 0xFFFFFFFF) : fondo(PANEL, LINEA, ACENTO));
        return b;
    }

    private CheckBox casilla(LinearLayout l, String t, boolean si) {
        CheckBox c = new CheckBox(this);
        c.setText(t);
        c.setTextColor(TEXTO);
        c.setTextSize(15);
        c.setChecked(si);
        c.setMinHeight(px(44));
        c.setButtonTintList(ColorStateList.valueOf(ACENTO));
        l.addView(c);
        return c;
    }

    private void formulario() {
        dvr = null;
        visor = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(0);
        Dvr d = ajustes.leerDvr();
        List<Dvr> guardados = ajustes.todos();
        boolean nuevo = guardados.isEmpty();
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(px(24), px(24), px(24), px(24));
        l.addView(texto("Conecta tu DVR", 24, TEXTO));
        l.addView(texto("Usa la IP y la cuenta con las que entras al equipo.", 14, SUAVE));
        if (guardados.size() > 1) {
            TextView t = texto("Tus DVR", 14, TEXTO);
            t.setPadding(0, px(14), 0, px(4));
            l.addView(t);
            for (final Dvr q : guardados) {
                Button b = boton(q.nombre.isEmpty() ? q.host : q.nombre + "  ·  " + q.host, false);
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { if (conectar.isEnabled()) { llenarFormulario(q); if (!q.clave.isEmpty()) conectar(false); } }
                });
                b.setOnLongClickListener(new View.OnLongClickListener() { @Override public boolean onLongClick(View v) { quitar(q); return true; } });
                LinearLayout.LayoutParams m = new LinearLayout.LayoutParams(-1, -2);
                m.bottomMargin = px(6);
                l.addView(b, m);
            }
            l.addView(texto("Toca uno para entrar. Mantenlo presionado para quitarlo.", 13, SUAVE));
        }
        int plano = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
        host = campo(l, "IP del DVR", d.host, plano);
        host.setHint("192.168.1.108");
        alias = campo(l, "Nombre (opcional)", d.nombre, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        alias.setHint("Casa");
        usuario = campo(l, "Usuario", d.usuario, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        clave = campo(l, "Contraseña", d.clave, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        clave.setImeOptions(EditorInfo.IME_ACTION_DONE);
        recordar = casilla(l, "Recordar la contraseña (cifrada)", nuevo || ajustes.g.getBoolean("recordar", true));
        auto = casilla(l, "Conectar automáticamente al abrir", nuevo || ajustes.g.getBoolean("auto", true));
        CompoundButton.OnCheckedChangeListener par = new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton c, boolean si) {
                if (c == auto && si) recordar.setChecked(true);
                if (c == recordar && !si) auto.setChecked(false);
            }
        };
        recordar.setOnCheckedChangeListener(par);
        auto.setOnCheckedChangeListener(par);
        error = texto("", 14, ROJO);
        error.setPadding(0, px(6), 0, px(6));
        error.setVisibility(View.GONE);
        l.addView(error);
        conectar = boton("Conectar", true);
        conectar.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { conectar(false); } });
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, px(48));
        p.topMargin = px(6);
        l.addView(conectar, p);
        Button red = boton("Buscar DVR en esta red", false);
        red.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { buscarEnRed(); } });
        p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = px(12);
        l.addView(red, p);
        final LinearLayout mas = new LinearLayout(this);
        mas.setOrientation(LinearLayout.VERTICAL);
        mas.setVisibility(View.GONE);
        int num = InputType.TYPE_CLASS_NUMBER;
        rtsp = campo(mas, "Puerto RTSP", "" + d.rtsp, num);
        http = campo(mas, "Puerto HTTP", "" + d.http, num);
        canales = campo(mas, "Número de cámaras (0 = automático)", "" + d.canales, num);
        Button abrir = boton("Puertos y número de cámaras", false);
        abrir.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { mas.setVisibility(mas.getVisibility() == View.GONE ? View.VISIBLE : View.GONE); }
        });
        p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = px(12);
        l.addView(abrir, p);
        l.addView(mas);
        FrameLayout f = new FrameLayout(this);
        int ancho = Math.min(px(420), getResources().getDisplayMetrics().widthPixels);
        f.addView(l, new FrameLayout.LayoutParams(ancho, -2, Gravity.CENTER));
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.setBackgroundColor(FONDO);
        s.setFitsSystemWindows(true);
        s.addView(f, new FrameLayout.LayoutParams(-1, -2));
        setContentView(s);
        if (!d.clave.isEmpty()) conectar.requestFocus();
    }

    private void llenarFormulario(Dvr d) {
        mudanza = null;
        host.setText(d.host);
        alias.setText(d.nombre);
        usuario.setText(d.usuario);
        clave.setText(d.clave);
        rtsp.setText("" + d.rtsp);
        http.setText("" + d.http);
        canales.setText("" + d.canales);
    }

    // ---------- Buscar en la red ----------
    private void buscarEnRed() {
        final java.net.Inet4Address yo = Buscador.miDireccion();
        if (yo == null) { aviso("Conéctate al Wi-Fi donde está el DVR y vuelve a intentar."); return; }
        ui.removeCallbacks(reintentar);
        intento++; // si estaba conectando por su cuenta, que no interrumpa
        soloManual = true;
        conectar.setEnabled(true);
        conectar.setText("Conectar");
        fallo("");
        final int puerto = Math.max(1, Math.min(65535, numero(rtsp, 554)));
        final AlertDialog v = new AlertDialog.Builder(this).setTitle("Buscando DVR en esta red").setMessage("Empezando…")
            .setNegativeButton("Cancelar", null).setCancelable(false).show();
        new Thread() {
            @Override public void run() {
                final List<Buscador.Hallado> l = Buscador.enRed(yo, puerto, new Buscador.Avance() {
                    @Override public boolean sigue(final int p) {
                        if (p % 5 == 0) ui.post(new Runnable() { @Override public void run() { if (v.isShowing()) v.setMessage(p + " %"); } });
                        return v.isShowing();
                    }
                });
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (isFinishing() || isDestroyed() || !v.isShowing()) return;
                        v.dismiss();
                        if (dvr == null) hallados(l, yo.getHostAddress());
                    }
                });
            }
        }.start();
    }

    private void hallados(List<Buscador.Hallado> l, String yo) {
        if (l.isEmpty()) {
            new AlertDialog.Builder(this).setTitle("No encontré ningún DVR").setMessage("Este equipo tiene la dirección " + yo
                + " y revisé toda su red. Comprueba que el DVR esté encendido, con su cable de red puesto y en este mismo módem, no en una red de invitados.")
                .setPositiveButton("Entendido", null).show();
            return;
        }
        List<String> t = new ArrayList<String>();
        List<Runnable> r = new ArrayList<Runnable>();
        for (final Buscador.Hallado q : l) {
            final boolean guardado = ajustes.hosts().contains(q.host);
            t.add(q.host + "  ·  " + (q.dahua ? "DVR Dahua" : "Otro equipo con video") + (guardado ? " (guardado)" : "") + (q.rtsp ? "" : ", video en otro puerto"));
            r.add(new Runnable() {
                @Override public void run() {
                    if (guardado) { llenarFormulario(ajustes.leerDvr(q.host)); entrarA(null); }
                    else cualEs(q.host);
                }
            });
        }
        menu("Encontré " + l.size(), t, r);
    }

    /** Uno de los guardados que cambio de direccion, o uno nuevo. */
    private void cualEs(final String nueva) {
        final List<Dvr> l = ajustes.todos();
        if (l.isEmpty()) { host.setText(nueva); entrarA(null); return; }
        List<String> t = new ArrayList<String>();
        List<Runnable> r = new ArrayList<Runnable>();
        for (final Dvr q : l) {
            t.add("Es " + (q.nombre.isEmpty() ? "el que estaba en " + q.host : q.nombre + " (estaba en " + q.host + ")"));
            r.add(new Runnable() {
                @Override public void run() {
                    llenarFormulario(q);
                    host.setText(nueva);
                    entrarA(q.host);
                }
            });
        }
        t.add("Es otro DVR nuevo");
        r.add(new Runnable() {
            @Override public void run() {
                alias.setText("");
                host.setText(nueva);
                aviso("Revisa el usuario y la contraseña, y toca Conectar.");
            }
        });
        menu("¿Cuál es " + nueva + "?", t, r);
    }

    private void entrarA(String antes) {
        mudanzaA = host.getText().toString();
        if (clave.length() == 0) { aviso("Escribe la contraseña y toca Conectar."); mudanza = antes; return; }
        mudanza = antes;
        conectar(false);
    }

    private void quitar(final Dvr d) {
        new AlertDialog.Builder(this).setTitle("¿Quitar " + d.titulo() + "?")
            .setMessage("Se borran de este equipo su cuenta y sus ajustes de cámaras. Las grabaciones del DVR no se tocan.")
            .setPositiveButton("Quitar", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface x, int i) { ajustes.quitar(d.host); if (dvr == null) formulario(); }
            }).setNegativeButton("Cancelar", null).show();
    }

    private void fallo(String t) {
        error.setText(t);
        error.setVisibility(t.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private int numero(EditText t, int siVacio) {
        String s = t.getText().toString().trim();
        try { return s.isEmpty() ? siVacio : Integer.parseInt(s); } catch (NumberFormatException e) { return -1; }
    }

    /** solo: por su cuenta, buscando entre los guardados. Si no, con lo escrito en la pantalla. */
    private void conectar(final boolean solo) {
        ui.removeCallbacks(reintentar);
        final List<Dvr> lista = new ArrayList<Dvr>();
        if (solo) {
            for (Dvr q : ajustes.todos()) if (!q.clave.isEmpty() && !rechazados.contains(q.host)) lista.add(q);
            if (lista.isEmpty()) return;
        } else {
            Dvr d = new Dvr();
            d.host = Buscador.limpiar(host.getText().toString());
            d.nombre = alias.getText().toString().trim();
            d.usuario = usuario.getText().toString().trim();
            d.clave = clave.getText().toString();
            d.rtsp = numero(rtsp, 554);
            d.http = numero(http, 80);
            d.canales = numero(canales, 0);
            if (!d.host.matches("[A-Za-z0-9.-]+")) { fallo("Escribe la IP del DVR, por ejemplo 192.168.1.108."); return; }
            if (d.usuario.isEmpty() || d.usuario.contains("\"")) { fallo("Escribe el usuario del DVR."); return; }
            if (d.clave.isEmpty()) { fallo("Escribe la contraseña del DVR."); return; }
            if (d.rtsp < 1 || d.rtsp > 65535 || d.http < 1 || d.http > 65535 || d.canales < 0 || d.canales > 64) {
                fallo("Revisa los puertos y el número de cámaras (máximo 64).");
                return;
            }
            host.setText(d.host);
            lista.add(d);
            rechazados.clear();
            // Recien instalada en la otra casa: la IP que trae puesta puede ser la del otro DVR
            if (ajustes.hosts().isEmpty() && Ajustes.conocidos().contains(d.host))
                for (String h : Ajustes.conocidos()) if (!h.equals(d.host)) {
                    Dvr o = new Dvr();
                    o.host = h; o.usuario = d.usuario; o.clave = d.clave; o.rtsp = d.rtsp; o.http = d.http; o.canales = d.canales;
                    lista.add(o);
                }
        }
        final String antes = !solo && lista.get(0).host.equals(mudanzaA) ? mudanza : null;
        fallo("");
        soloManual = false;
        conectar.setEnabled(false);
        conectar.setText(lista.size() > 1 ? "Buscando tu DVR…" : "Conectando…");
        ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(host.getWindowToken(), 0);
        final boolean guarda = recordar.isChecked(), sola = auto.isChecked();
        final int este = ++intento;
        final List<Integer> activas = new ArrayList<Integer>();
        new Thread() {
            @Override public void run() {
                String mal = null;
                List<String> n = null;
                Dvr hallado = null;
                Set<String> no = new HashSet<String>();
                try {
                    hallado = Buscador.elegir(lista, no, 3000);
                    String perfil = antes != null ? antes : hallado.host; // si solo cambio de direccion, ya se conoce
                    n = antes != null ? null : ajustes.nombres(hallado);
                    if (n == null) n = hallado.nombres(hallado.canales);
                    else actualizarNombres(hallado, hallado.canales);
                    // La primera vez, abrir solo los canales con camara: es mas rapido
                    if (!ajustes.de(perfil).contains("ver")) {
                        Set<Integer> sin = hallado.sinVideo();
                        for (int i = 1; sin != null && i <= n.size(); i++) if (!sin.contains(i)) activas.add(i);
                    }
                } catch (IOException e) {
                    mal = e.getMessage();
                } catch (RuntimeException e) {
                    mal = "No se pudo conectar: " + e;
                }
                final String m = mal;
                final Dvr d = hallado;
                final List<String> l = n;
                final Set<String> negados = no;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (este != intento || isFinishing() || isDestroyed()) return;
                        conectar.setEnabled(true);
                        conectar.setText("Conectar");
                        rechazados.addAll(negados); // no insistir: Dahua bloquea la cuenta
                        if (m != null) {
                            boolean queda = false;
                            for (Dvr q : lista) queda |= !rechazados.contains(q.host);
                            soloManual = !solo || !queda;
                            fallo(m + (solo && queda ? " Vuelvo a intentar en 10 segundos." : ""));
                            if (solo && queda && visible) ui.postDelayed(reintentar, 10000);
                            return;
                        }
                        if (antes != null && !antes.equals(d.host)) ajustes.mudar(antes, d.host); // solo cuando ya se comprobo que entra
                        mudanza = null;
                        ajustes.guardarDvr(d, guarda, sola);
                        dvr = d;
                        nombres = l;
                        ajustes.nombres(l);
                        if (!activas.isEmpty()) ajustes.ver(activas);
                        visor();
                    }
                });
            }
        }.start();
    }

    /** Otro de los guardados, o uno nuevo. */
    private void cambiarDvr() {
        final List<Dvr> l = ajustes.todos();
        List<String> t = new ArrayList<String>();
        List<Runnable> r = new ArrayList<Runnable>();
        for (final Dvr q : l) {
            final boolean este = q.host.equals(dvr.host);
            t.add((este ? "✓ " : "") + (q.nombre.isEmpty() ? q.host : q.nombre + "  ·  " + q.host));
            r.add(new Runnable() {
                @Override public void run() {
                    if (este) return;
                    soloManual = true;
                    salir();
                    llenarFormulario(q);
                    if (!q.clave.isEmpty()) conectar(false);
                }
            });
        }
        t.add("Buscar en esta red…");
        r.add(new Runnable() { @Override public void run() { soloManual = true; salir(); buscarEnRed(); } });
        t.add("Agregar otro DVR…");
        r.add(new Runnable() {
            @Override public void run() {
                Dvr n = new Dvr();
                n.host = "";
                n.usuario = dvr.usuario;
                n.clave = dvr.clave; // muchas veces es la misma; se puede cambiar
                soloManual = true;
                salir();
                llenarFormulario(n);
                host.requestFocus();
            }
        });
        t.add("Poner nombre a este…");
        r.add(new Runnable() { @Override public void run() { nombrar(); } });
        menu("Tus DVR", t, r);
    }

    private void nombrar() {
        final EditText t = new EditText(this);
        t.setText(dvr.nombre);
        t.setHint("Casa");
        t.setSingleLine();
        t.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        FrameLayout f = new FrameLayout(this);
        f.setPadding(px(20), px(8), px(20), 0);
        f.addView(t);
        new AlertDialog.Builder(this).setTitle("Nombre de " + dvr.host).setView(f).setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int i) {
                    if (dvr == null) return;
                    dvr.nombre = t.getText().toString().trim();
                    ajustes.p.edit().putString("alias", dvr.nombre).apply();
                    acomodar();
                }
            }).show();
    }

    /** Consulta los nombres sin hacer esperar; se usan la proxima vez. */
    private void actualizarNombres(final Dvr d, final int cuantas) {
        new Thread() {
            @Override public void run() {
                final List<String> l = d.nombres(cuantas);
                ui.post(new Runnable() {
                    @Override public void run() {
                        // si el DVR no respondio llegan numerados: conservar los que ya habia
                        if (dvr == d && l.size() == nombres.size() && !l.get(0).equals("Cámara 1")) ajustes.nombres(l);
                    }
                });
            }
        }.start();
    }

    // ---------- Visor ----------
    private void visor() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        desplazado = 0;
        rejilla = new Rejilla(this, ajustes);
        rollo = new ScrollView(this) {
            @Override protected void onMeasure(int w, int h) {
                rejilla.altoPantalla = MeasureSpec.getSize(h);
                rejilla.forceLayout();
                super.onMeasure(w, h);
            }
        };
        rollo.setFocusable(false);
        rollo.setBackgroundColor(FONDO);
        rollo.addView(rejilla, new FrameLayout.LayoutParams(-1, -2));
        barra = new LinearLayout(this);
        barra.setGravity(Gravity.CENTER_VERTICAL);
        barra.setBackgroundColor(FONDO);
        barra.setPadding(px(14), px(4), px(6), px(4));
        titulo = texto("Cámaras", 17, TEXTO);
        titulo.setSingleLine();
        titulo.setEllipsize(TextUtils.TruncateAt.END);
        barra.addView(titulo, new LinearLayout.LayoutParams(0, -2, 1));
        TextView autor = texto("Creado por Ivanovsky…", 18, ACENTO);
        autor.setTypeface(Typeface.create("cursive", Typeface.NORMAL)); // manuscrita incluida en Android
        autor.setSingleLine();
        autor.setPadding(px(8), 0, px(56), 0); // deja lugar al boton de opciones
        barra.addView(autor);
        columna = new LinearLayout(this);
        columna.setOrientation(LinearLayout.VERTICAL);
        columna.addView(barra, new LinearLayout.LayoutParams(-1, px(52)));
        columna.addView(rollo, new LinearLayout.LayoutParams(-1, 0, 1));
        puntos = boton("⋮", false);
        puntos.setTextSize(20);
        puntos.setContentDescription("Opciones");
        puntos.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { opciones(); } });
        visor = new FrameLayout(this);
        visor.setBackgroundColor(FONDO);
        visor.addView(columna, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(px(44), px(44), Gravity.TOP | Gravity.END);
        p.setMargins(0, px(4), px(6), 0);
        visor.addView(puntos, p);
        visor.setFitsSystemWindows(true);
        setContentView(visor);
        if (panel != null) panel.cerrar();
        panel = new Panel(this, dvr);
        llenar();
        ui.removeCallbacks(depurar);
        if (!ajustes.p.getBoolean("depurado", false)) ui.postDelayed(depurar, 8000);
        if (tele && !ajustes.g.getBoolean("ayuda", false)) {
            ajustes.poner("ayuda", true);
            aviso("OK amplía la cámara y luego acerca. Mantén OK para ver sus opciones.");
        }
    }

    /** Una sola vez: quita los canales de los que el DVR no manda video. */
    private final Runnable depurar = new Runnable() {
        @Override public void run() {
            if (dvr == null || !visible) return; // se intentara al abrir de nuevo
            final Dvr d = dvr;
            final List<Integer> dudosas = new ArrayList<Integer>(), vacias = new ArrayList<Integer>();
            for (int i = 0; i < rejilla.getChildCount(); i++) if (!rejilla.camara(i).conVideo()) dudosas.add(rejilla.camara(i).canal);
            new Thread() {
                @Override public void run() {
                    for (int n : dudosas) if (!new Rtsp(d).tieneVideo(n)) vacias.add(n);
                    ui.post(new Runnable() { @Override public void run() { if (dvr == d) ocultar(vacias); } });
                }
            }.start();
        }
    };

    private void ocultar(List<Integer> vacias) {
        if (vacias.size() >= rejilla.getChildCount()) return; // no hay video de ninguna: el problema es otro
        if (rejilla.una > 0 || ajustes.p.getBoolean("depurado", false)) return;
        ajustes.poner("depurado", true);
        List<Integer> quedan = new ArrayList<Integer>();
        int quita = 0;
        for (int i = rejilla.getChildCount() - 1; i >= 0; i--) {
            Camara c = rejilla.camara(i);
            if (vacias.contains(c.canal) && !c.conVideo()) {
                c.poner(false, false);
                rejilla.removeView(c);
                quita++;
            } else quedan.add(0, c.canal);
        }
        if (quita == 0) return;
        ajustes.ver(quedan);
        acomodar();
        aviso("Oculté " + quita + (quita == 1 ? " canal" : " canales") + " sin video. Puedes cambiarlo en Elegir cámaras.");
    }

    /** Crea un cuadro por cada camara elegida. */
    private void llenar() {
        panel.cerrar();
        for (int i = 0; i < rejilla.getChildCount(); i++) rejilla.camara(i).poner(false, false);
        rejilla.removeAllViews();
        rejilla.una = 0;
        int orden = 0;
        for (final int canal : ajustes.ver(nombres.size())) {
            final Camara c = new Camara(this, dvr, ajustes, canal, nombres.get(canal - 1), orden++);
            c.setOnClickListener(new View.OnClickListener() {
                // Ampliada, los toques los atiende la camara: aqui solo llega el OK del control
                @Override public void onClick(View v) { if (rejilla.una > 0) c.acercar(); else ampliar(canal); }
            });
            c.alTocar = new Runnable() { @Override public void run() { panel.alternar(); } };
            c.alNoAcelerar = new Runnable() { @Override public void run() { panel.noAcelera(); } };
            c.alDeslizar = new Camara.Deslizar() { @Override public void hacia(int lado) { vecina(lado); } };
            c.alTerminar = new Runnable() { @Override public void run() { panel.termino(); } };
            c.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) { opcionesCamara(c); return true; }
            });
            c.alMedir = new Runnable() { @Override public void run() { if (rejilla != null) rejilla.requestLayout(); } };
            rejilla.addView(c);
        }
        acomodar();
        activar();
        if (rejilla.getChildCount() > 0) rejilla.getChildAt(0).requestFocus();
    }

    /** Enciende solo lo que se esta viendo. */
    private void activar() {
        for (int i = 0; i < rejilla.getChildCount(); i++) {
            Camara c = rejilla.camara(i);
            boolean esta = rejilla.una == 0 || rejilla.una == c.canal;
            c.setVisibility(esta ? View.VISIBLE : View.INVISIBLE);
            c.poner(visible && esta, rejilla.una == c.canal);
        }
    }

    private void pantalla() {
        boolean lleno = tele || getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        getWindow().getDecorView().setSystemUiVisibility(!lleno ? 0 : View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private void acomodar() {
        boolean ancha = tele || getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        barra.setVisibility(ancha ? View.GONE : View.VISIBLE);
        puntos.setAlpha(ancha ? 0.75f : 1);
        ViewGroup lugar = ancha ? visor : columna;
        if (panel.getParent() != lugar) {
            if (panel.getParent() != null) ((ViewGroup) panel.getParent()).removeView(panel);
            panel.acomodar(ancha);
            if (ancha) visor.addView(panel, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
            else columna.addView(panel, new LinearLayout.LayoutParams(-1, -2));
        }
        titulo.setText(rejilla.una > 0 ? nombres.get(rejilla.una - 1)
            : !dvr.nombre.isEmpty() ? dvr.nombre : ajustes.hosts().size() > 1 ? dvr.host : "Cámaras");
        pantalla();
        rejilla.requestLayout();
        for (int i = 0; i < rejilla.getChildCount(); i++) rejilla.getChildAt(i).requestLayout();
    }

    private void ampliar(int canal) {
        final int antes = rejilla.una;
        panel.detener();
        long[] punto = antes > 0 && canal > 0 ? panel.punto() : null; // antes de apagar la anterior
        if (antes == 0 && canal > 0) desplazado = rollo.getScrollY();
        rejilla.una = canal;
        acomodar();
        activar();
        for (int i = 0; i < rejilla.getChildCount(); i++)
            if (rejilla.camara(i).canal == (canal > 0 ? canal : antes)) rejilla.getChildAt(i).requestFocus();
        if (canal > 0) panel.abrir(ampliada(), punto); else panel.cerrar();
        final int y = canal > 0 ? 0 : desplazado;
        rollo.post(new Runnable() { @Override public void run() { rollo.scrollTo(0, y); } });
        if (canal > 0 && !ajustes.g.getBoolean("ayudaGrabacion", false)) {
            ajustes.poner("ayudaGrabacion", true);
            aviso(tele ? "Abajo: grabaciones. OK acerca la imagen. Atrás regresa."
                : "Arrastra la línea de tiempo para ver lo grabado. Atrás regresa a las cámaras.");
        }
    }

    /** Pasa a la camara anterior (-1) o siguiente (1), en el mismo momento si se veia una grabacion. */
    private void vecina(int lado) {
        List<Integer> l = ajustes.ver(nombres.size());
        int i = l.indexOf(rejilla.una) + lado;
        if (i >= 0 && i < l.size()) ampliar(l.get(i));
    }

    float proporcion(int canal) { return ajustes.proporcion(canal); }

    boolean esTele() { return tele; }

    int giro(int canal) { return ajustes.giro(canal); }

    boolean guardaVideos() { return Build.VERSION.SDK_INT >= 29 && !tele; }

    boolean paraCompartir() { return ajustes.g.getBoolean("paraCompartir", true); }
    void paraCompartir(boolean si) { ajustes.poner("paraCompartir", si); }

    void guardado(Exportador.Resultado r) {
        final Uri u = r.video;
        new AlertDialog.Builder(this).setTitle(r.incompleto ? "Video guardado incompleto" : "Video guardado")
            .setMessage((r.incompleto ? "El DVR cortó antes del final; revisa hasta dónde llegó y repite el resto. " : "")
                + (r.sinConvertir ? "Este equipo no pudo prepararlo para WhatsApp, así que se guardó el original. " : "") + "Está en tu galería, en la carpeta Visor DVR.")
            .setPositiveButton("Compartir", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int i) {
                    Intent e = new Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, u)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    e.setClipData(ClipData.newRawUri("", u));
                    startActivity(Intent.createChooser(e, "Compartir video"));
                }
            }).setNegativeButton("Cerrar", null).show();
    }

    private Camara ampliada() {
        for (int i = 0; i < rejilla.getChildCount(); i++) if (rejilla.camara(i).canal == rejilla.una) return rejilla.camara(i);
        return null;
    }

    @Override public void onBackPressed() {
        Camara c = dvr == null ? null : ampliada();
        if (c != null && tele && panel.hasFocus()) panel.ocultar();
        else if (c != null && c.cerca()) c.quitarZoom();
        else if (c != null) ampliar(0);
        else super.onBackPressed();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (dvr != null) {
            int k = e.getKeyCode();
            if (k == KeyEvent.KEYCODE_MENU) {
                if (e.getAction() == KeyEvent.ACTION_UP) opciones();
                return true;
            }
            Camara c = ampliada();
            boolean enVideo = !puntos.isFocused() && !panel.hasFocus();
            if (c != null && c.cerca() && enVideo) {
                int dx = k == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : k == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
                int dy = k == KeyEvent.KEYCODE_DPAD_UP ? -1 : k == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : 0;
                if (dx != 0 || dy != 0) {
                    if (e.getAction() == KeyEvent.ACTION_DOWN) c.mirar(dx, dy);
                    return true;
                }
            }
            if (c != null && enVideo && k == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (e.getAction() == KeyEvent.ACTION_DOWN) panel.enfocar();
                return true;
            }
            if (rejilla.una > 0 && enVideo && (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                    vecina(k == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    // ---------- Opciones ----------
    private void menu(String t, final List<String> textos, final List<Runnable> hacer) {
        new AlertDialog.Builder(this).setTitle(t).setItems(textos.toArray(new String[0]), new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int i) { hacer.get(i).run(); }
        }).show();
    }

    private void opcionesCamara(final Camara c) {
        final int n = c.canal;
        List<String> t = new ArrayList<String>();
        List<Runnable> r = new ArrayList<Runnable>();
        t.add("Girar 90°");
        r.add(new Runnable() { @Override public void run() { ajustes.poner("giro" + n, (ajustes.giro(n) + 90) % 360); acomodar(); } });
        t.add("Formato: " + Ajustes.FORMATOS[ajustes.formato(n)]);
        r.add(new Runnable() { @Override public void run() { formato(n); } });
        if (rejilla.una == 0) {
            t.add(ajustes.doble(n) ? "Ocupar un solo cuadro (horizontal)" : "Ocupar dos cuadros (horizontal)");
            r.add(new Runnable() { @Override public void run() { ajustes.poner("doble" + n, !ajustes.doble(n)); acomodar(); } });
            t.add(ajustes.hd(n) ? "Cambiar a SD" : "Cambiar a HD");
            r.add(new Runnable() { @Override public void run() { ajustes.poner("hd" + n, !ajustes.hd(n)); c.revisar(false); } });
        }
        if (Build.VERSION.SDK_INT >= 29 && !tele) {
            t.add("Guardar foto");
            r.add(new Runnable() { @Override public void run() { foto(c); } });
        }
        if (rejilla.getChildCount() > 1 && rejilla.una == 0) {
            t.add("Ocultar esta cámara");
            r.add(new Runnable() {
                @Override public void run() {
                    List<Integer> l = ajustes.ver(nombres.size());
                    l.remove(Integer.valueOf(n));
                    ajustes.ver(l);
                    llenar();
                }
            });
        }
        t.add("Más opciones…");
        r.add(new Runnable() { @Override public void run() { opciones(); } });
        menu(nombres.get(n - 1), t, r);
    }

    private void formato(final int n) {
        new AlertDialog.Builder(this).setTitle("Formato").setSingleChoiceItems(Ajustes.FORMATOS, ajustes.formato(n),
            new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int i) {
                    ajustes.poner("formato" + n, i);
                    d.dismiss();
                    acomodar();
                }
            }).show();
    }

    private void calidad(boolean hd) {
        for (int n : ajustes.ver(nombres.size())) ajustes.poner("hd" + n, hd);
        for (int i = 0; i < rejilla.getChildCount(); i++) rejilla.camara(i).revisar(false);
    }

    private void opciones() {
        final boolean solo = ajustes.g.getBoolean("auto", false);
        List<String> t = new ArrayList<String>(Arrays.asList("Cambiar de DVR", "Elegir cámaras", "Todas en SD", "Todas en HD",
            solo ? "No conectar al abrir" : "Conectar al abrir", paraCompartir() ? "Videos: para WhatsApp (cambiar)" : "Videos: originales (cambiar)", "Buscar actualizaciones", "Diagnóstico", "Desconectar"));
        List<Runnable> r = new ArrayList<Runnable>();
        r.add(new Runnable() { @Override public void run() { cambiarDvr(); } });
        r.add(new Runnable() { @Override public void run() { elegir(); } });
        r.add(new Runnable() { @Override public void run() { calidad(false); } });
        r.add(new Runnable() { @Override public void run() { calidad(true); } });
        r.add(new Runnable() {
            @Override public void run() {
                boolean si = !solo;
                ajustes.guardarDvr(dvr, si || ajustes.g.getBoolean("recordar", false), si);
                aviso(si ? "La próxima vez se conectará solo. La contraseña queda guardada y cifrada." : "La próxima vez te pedirá conectar.");
            }
        });
        r.add(new Runnable() {
            @Override public void run() {
                paraCompartir(!paraCompartir());
                aviso(paraCompartir() ? "Los videos se guardarán girados y con su proporción, listos para WhatsApp. Tarda más."
                    : "Los videos se guardarán tal como los graba el DVR, con calidad completa.");
            }
        });
        r.add(new Runnable() { @Override public void run() { buscarVersion(true); } });
        r.add(new Runnable() { @Override public void run() { diagnostico(); } });
        r.add(new Runnable() {
            @Override public void run() {
                soloManual = true;
                salir();
            }
        });
        menu("Visor DVR " + Version.nombre(version()), t, r);
    }

    // ---------- Actualizaciones ----------
    private int version() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; }
        catch (PackageManager.NameNotFoundException e) { return 0; }
    }

    /** pedida: el usuario la busco desde el menu, asi que siempre se le contesta. */
    private void buscarVersion(final boolean pedida) {
        final int mia = version();
        if (pedida) aviso("Buscando actualizaciones…");
        new Thread() {
            @Override public void run() {
                int n = -1;
                try { n = Version.ultima(); } catch (Exception e) { /* sin internet: se intenta la proxima vez */ }
                final int nueva = n;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        if (nueva > mia && (pedida || nueva != ajustes.version("omitida"))) ofrecer(nueva);
                        else if (pedida) aviso(nueva < 0 ? "No se pudo consultar. Revisa tu conexión a internet."
                            : "Ya tienes la versión más nueva (" + Version.nombre(mia) + ").");
                    }
                });
            }
        }.start();
    }

    private void ofrecer(final int n) {
        new AlertDialog.Builder(this).setTitle("Hay una versión nueva")
            .setMessage("Tienes la " + Version.nombre(version()) + " y ya está la " + Version.nombre(n)
                + ". Tus cámaras y ajustes se conservan.")
            .setPositiveButton("Actualizar", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int i) { descargar(n); }
            })
            .setNegativeButton("Después", null)
            .setNeutralButton("Omitir esta", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int i) { ajustes.poner("omitida", n); }
            }).show();
    }

    private void descargar(final int n) {
        final AlertDialog d = new AlertDialog.Builder(this).setTitle("Descargando la " + Version.nombre(n))
            .setMessage("Empezando…").setNegativeButton("Cancelar", null).setCancelable(false).show();
        new Thread() {
            @Override public void run() {
                String mal = null;
                try {
                    Instalacion.instalar(getApplicationContext(), n, new Instalacion.Avance() {
                        @Override public boolean sigue(final int p) {
                            ui.post(new Runnable() { @Override public void run() { if (d.isShowing()) d.setMessage(p + " %"); } });
                            return d.isShowing();
                        }
                    });
                } catch (Exception e) { mal = e.getMessage(); }
                final String m = mal;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (isDestroyed()) return;
                        boolean cancelada = !d.isShowing();
                        d.dismiss();
                        if (m != null && !cancelada) aviso("No se pudo descargar la actualización. " + m);
                    }
                });
            }
        }.start();
    }

    private void diagnostico() {
        StringBuilder s = new StringBuilder("Visor DVR " + Version.nombre(version()) + ", " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE + "\n");
        for (int i = 0; i < rejilla.getChildCount(); i++) s.append("\n").append(rejilla.camara(i).informe()).append("\n");
        s.append("\n").append(panel.diagnostico());
        final String t = s.toString();
        new AlertDialog.Builder(this).setTitle("Diagnóstico").setMessage(t).setNegativeButton("Cerrar", null)
            .setPositiveButton("Copiar", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int i) {
                    ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("Visor DVR", t));
                    aviso("Copiado. No incluye tu contraseña.");
                }
            }).show();
    }

    private void elegir() {
        final int total = nombres.size();
        final boolean[] si = new boolean[total];
        String[] t = new String[total];
        List<Integer> ver = ajustes.ver(total);
        for (int i = 0; i < total; i++) { t[i] = (i + 1) + ". " + nombres.get(i); si[i] = ver.contains(i + 1); }
        final AlertDialog d = new AlertDialog.Builder(this).setTitle("Elegir cámaras")
            .setMultiChoiceItems(t, si, new DialogInterface.OnMultiChoiceClickListener() {
                @Override public void onClick(DialogInterface x, int i, boolean v) { si[i] = v; }
            }).setNeutralButton("Detectar activas", null).setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface x, int k) {
                    List<Integer> l = new ArrayList<Integer>();
                    for (int i = 0; i < total; i++) if (si[i]) l.add(i + 1);
                    if (l.isEmpty()) { aviso("Marca al menos una cámara."); return; }
                    if (dvr == null) return;
                    ajustes.poner("depurado", true); // se respeta lo elegido a mano
                    ajustes.ver(l);
                    llenar();
                }
            }).show();
        final Button detectar = d.getButton(DialogInterface.BUTTON_NEUTRAL);
        detectar.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                detectar.setEnabled(false);
                detectar.setText("Revisando…");
                final int[] estados = new int[total + 1];
                Arrays.fill(estados, Reproductor.CONECTANDO);
                for (int i = 0; i < rejilla.getChildCount(); i++) estados[rejilla.camara(i).canal] = rejilla.camara(i).estado;
                final Dvr q = dvr;
                new Thread() {
                    @Override public void run() {
                        final Set<Integer> sin = q.sinVideo();
                        // A los que no se estan viendo se les pide video un momento, de tres en tres
                        final AtomicInteger sigue = new AtomicInteger(1);
                        Thread[] hilos = new Thread[3];
                        for (int h = 0; h < hilos.length; h++) {
                            hilos[h] = new Thread() {
                                @Override public void run() {
                                    int n;
                                    while ((n = sigue.getAndIncrement()) <= total && d.isShowing()) {
                                        if (estados[n] == Reproductor.VIVO || (sin != null && sin.contains(n))) continue;
                                        estados[n] = new Rtsp(q).tieneVideo(n) ? Reproductor.VIVO : Reproductor.SIN_SENAL;
                                    }
                                }
                            };
                            hilos[h].start();
                        }
                        for (Thread t : hilos) try { t.join(); } catch (InterruptedException e) { /* seguir */ }
                        ui.post(new Runnable() { @Override public void run() { if (d.isShowing()) marcar(d, si, sin, estados, detectar); } });
                    }
                }.start();
            }
        });
    }

    private void marcar(AlertDialog d, boolean[] si, Set<Integer> sin, int[] estados, Button detectar) {
        detectar.setEnabled(true);
        detectar.setText("Detectar activas");
        boolean[] n = si.clone();
        int hay = 0;
        for (int i = 0; i < n.length; i++) {
            int e = estados[i + 1];
            if (sin != null && sin.contains(i + 1)) n[i] = false;
            else if (e == Reproductor.VIVO) n[i] = true;
            else if (e != Reproductor.CONECTANDO) n[i] = false;
            else if (sin != null) n[i] = true;
            if (n[i]) hay++;
        }
        if (hay == 0) { aviso("No se pudo detectar. Márcalas a mano."); return; }
        for (int i = 0; i < n.length; i++) { si[i] = n[i]; d.getListView().setItemChecked(i, n[i]); }
        aviso("Encontré " + hay + ". Revisa la lista y guarda.");
    }

    private void foto(Camara c) {
        final Bitmap b = c.foto();
        if (b == null) { aviso("Todavía no hay imagen."); return; }
        final int canal = c.canal;
        new Thread() {
            @Override public void run() {
                String m = "Foto guardada en Imágenes/Visor DVR";
                try {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Images.Media.DISPLAY_NAME, "camara-" + canal + "_"
                        + new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date()) + ".jpg");
                    v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                    v.put("relative_path", "Pictures/Visor DVR");
                    ContentResolver r = getContentResolver();
                    Uri u = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                    OutputStream o = r.openOutputStream(u);
                    b.compress(Bitmap.CompressFormat.JPEG, 92, o);
                    o.close();
                } catch (Exception e) { m = "No se pudo guardar la foto."; }
                final String t = m;
                ui.post(new Runnable() { @Override public void run() { aviso(t); } });
            }
        }.start();
    }
}
