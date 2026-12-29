package mx.visor.dvr;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Preferencias guardadas. La clave del DVR se cifra con el almacen seguro de Android. */
class Ajustes {
    static final String[] FORMATOS = {"Original", "16:9", "4:3", "1:1"};
    private static final float[] PROPORCIONES = {0, 16f / 9, 4f / 3, 1};
    // Los DVR de las dos casas: el que falte se agrega solo, con la misma cuenta
    private static final String[] CONOCIDOS = {"192.168.1.101", "192.168.100.21"};
    private static final List<String> GENERALES = Arrays.asList("auto", "recordar", "omitida", "ayuda", "ayudaZoom", "ayudaGrabacion", "paraCompartir");
    private final Context contexto;
    final SharedPreferences g; // generales, iguales para todos los DVR
    SharedPreferences p; // del DVR en uso: cuenta, camaras visibles, giros, formatos...

    Ajustes(Context c) {
        contexto = c.getApplicationContext();
        g = contexto.getSharedPreferences("visor", Context.MODE_PRIVATE);
        if (!g.contains("hosts") && g.contains("host")) separar();
        p = de(g.getString("ultimo", CONOCIDOS[0]));
    }

    /** Preferencias propias de cada DVR. */
    SharedPreferences de(String host) { return contexto.getSharedPreferences("dvr_" + host, Context.MODE_PRIVATE); }

    /** Hasta la version 1.16 habia un solo DVR y todo estaba junto. */
    private void separar() {
        String host = g.getString("host", "");
        SharedPreferences.Editor n = de(host).edit(), v = g.edit();
        for (Map.Entry<String, ?> e : g.getAll().entrySet()) {
            String k = e.getKey();
            Object o = e.getValue();
            if (GENERALES.contains(k) || k.startsWith("hw")) continue;
            if (o instanceof String) n.putString(k, (String) o);
            else if (o instanceof Integer) n.putInt(k, (Integer) o);
            else if (o instanceof Boolean) n.putBoolean(k, (Boolean) o);
            v.remove(k);
        }
        if (!n.commit()) return; // sin copia no se borra nada
        v.putString("hosts", host).putString("ultimo", host).commit();
        completar(host);
    }

    private void completar(String host) {
        if (!Arrays.asList(CONOCIDOS).contains(host)) return;
        SharedPreferences o = de(host);
        for (String c : CONOCIDOS) {
            if (hosts().contains(c)) continue;
            de(c).edit().putString("host", c).putString("usuario", o.getString("usuario", "admin")).putString("clave", o.getString("clave", "")).apply();
            g.edit().putString("hosts", g.getString("hosts", "") + "," + c).apply();
        }
    }

    static List<String> conocidos() { return Arrays.asList(CONOCIDOS); }

    List<String> hosts() {
        List<String> l = new ArrayList<String>();
        for (String s : g.getString("hosts", "").split(",")) if (!s.isEmpty()) l.add(s);
        return l;
    }

    /** Los DVR guardados, primero el ultimo que se uso. */
    List<Dvr> todos() {
        List<Dvr> l = new ArrayList<Dvr>();
        String u = g.getString("ultimo", "");
        for (String h : hosts()) { Dvr d = leerDvr(h); if (h.equals(u)) l.add(0, d); else l.add(d); }
        return l;
    }

    /** El DVR es el mismo pero cambio de direccion: se lleva sus camaras, giros y formatos. */
    void mudar(String de, String a) {
        SharedPreferences.Editor n = de(a).edit().clear();
        for (Map.Entry<String, ?> e : de(de).getAll().entrySet()) {
            Object o = e.getValue();
            if (o instanceof String) n.putString(e.getKey(), (String) o);
            else if (o instanceof Integer) n.putInt(e.getKey(), (Integer) o);
            else if (o instanceof Boolean) n.putBoolean(e.getKey(), (Boolean) o);
        }
        if (!n.putString("host", a).commit()) return;
        StringBuilder s = new StringBuilder();
        for (String h : hosts()) if (!h.equals(a)) s.append(s.length() > 0 ? "," : "").append(h.equals(de) ? a : h);
        g.edit().putString("hosts", s.toString()).commit();
        de(de).edit().clear().apply();
    }

    void quitar(String host) {
        StringBuilder s = new StringBuilder();
        for (String h : hosts()) if (!h.equals(host)) s.append(s.length() > 0 ? "," : "").append(h);
        g.edit().putString("hosts", s.toString()).apply();
        de(host).edit().clear().apply();
    }

    private SecretKey llave() throws Exception {
        KeyStore k = KeyStore.getInstance("AndroidKeyStore");
        k.load(null);
        if (k.containsAlias("visor")) return (SecretKey) k.getKey("visor", null);
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder("visor", KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return g.generateKey();
    }

    Dvr leerDvr() { return leerDvr(g.getString("ultimo", CONOCIDOS[0])); }

    Dvr leerDvr(String host) {
        SharedPreferences p = de(host);
        Dvr d = new Dvr();
        d.host = host;
        d.nombre = p.getString("alias", "");
        d.canales = p.getInt("canales", 0);
        d.usuario = p.getString("usuario", "admin");
        d.rtsp = p.getInt("rtsp", 554);
        d.http = p.getInt("http", 80);
        try {
            String[] c = p.getString("clave", "").split(":");
            if (c.length == 2) {
                Cipher x = Cipher.getInstance("AES/GCM/NoPadding");
                x.init(Cipher.DECRYPT_MODE, llave(), new GCMParameterSpec(128, Base64.decode(c[0], 0)));
                d.clave = new String(x.doFinal(Base64.decode(c[1], 0)), "UTF-8");
            }
        } catch (Exception e) { d.clave = ""; }
        return d;
    }

    /** Guarda la cuenta de ese DVR y lo deja como el que esta en uso. */
    void guardarDvr(Dvr d, boolean recordar, boolean auto) {
        boolean primero = hosts().isEmpty();
        p = de(d.host);
        SharedPreferences.Editor e = p.edit();
        e.putString("host", d.host).putString("alias", d.nombre).putString("usuario", d.usuario).putInt("rtsp", d.rtsp).putInt("http", d.http)
         .putInt("canales", d.canales).remove("clave");
        if (recordar) try {
            Cipher x = Cipher.getInstance("AES/GCM/NoPadding");
            x.init(Cipher.ENCRYPT_MODE, llave());
            e.putString("clave", Base64.encodeToString(x.getIV(), Base64.NO_WRAP) + ":"
                + Base64.encodeToString(x.doFinal(d.clave.getBytes("UTF-8")), Base64.NO_WRAP));
        } catch (Exception ex) { /* se pedira de nuevo */ }
        e.apply();
        SharedPreferences.Editor v = g.edit().putString("ultimo", d.host).putBoolean("recordar", recordar).putBoolean("auto", auto);
        if (!hosts().contains(d.host)) v.putString("hosts", primero ? d.host : g.getString("hosts", "") + "," + d.host);
        v.apply();
        if (primero) completar(d.host);
    }

    /** Canales visibles, en orden. */
    List<Integer> ver(int total) {
        List<Integer> l = new ArrayList<Integer>();
        for (String s : p.getString("ver", "").split(","))
            if (!s.isEmpty() && Integer.parseInt(s) <= total) l.add(Integer.parseInt(s));
        if (l.isEmpty()) for (int i = 1; i <= total; i++) l.add(i);
        return l;
    }

    void ver(List<Integer> l) {
        StringBuilder s = new StringBuilder();
        for (int i : l) s.append(s.length() > 0 ? "," : "").append(i);
        p.edit().putString("ver", s.toString()).apply();
    }

    int giro(int canal) { return p.getInt("giro" + canal, 0); }
    int formato(int canal) { return p.getInt("formato" + canal, 0); }
    float proporcion(int canal) { return PROPORCIONES[formato(canal)]; }
    boolean vertical(int canal) { return giro(canal) % 180 != 0; }
    boolean doble(int canal) { return p.getBoolean("doble" + canal, vertical(canal)); }
    boolean hd(int canal) { return p.getBoolean("hd" + canal, false); }
    /** Nombres de la ultima vez, para no esperar al DVR; null si no hay. */
    List<String> nombres(Dvr d) {
        String s = de(d.host).getString("nombres", "");
        if (s.isEmpty() || d.canales != de(d.host).getInt("canales", 0)) return null;
        return new ArrayList<String>(java.util.Arrays.asList(s.split("\n")));
    }

    void nombres(List<String> l) {
        StringBuilder s = new StringBuilder();
        for (String n : l) s.append(s.length() > 0 ? "\n" : "").append(n);
        p.edit().putString("nombres", s.toString()).apply();
    }

    int version(String k) { return g.getInt(k, 0); }

    private SharedPreferences donde(String k) { return GENERALES.contains(k) ? g : p; }
    void poner(String k, int v) { donde(k).edit().putInt(k, v).apply(); }
    void poner(String k, boolean v) { donde(k).edit().putBoolean(k, v).apply(); }
}
