package mx.visor.dvr;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Preferencias guardadas. La clave del DVR se cifra con el almacen seguro de Android. */
class Ajustes {
    static final String[] FORMATOS = {"Original", "16:9", "4:3", "1:1"};
    private static final float[] PROPORCIONES = {0, 16f / 9, 4f / 3, 1};
    final SharedPreferences p;

    Ajustes(Context c) { p = c.getSharedPreferences("visor", Context.MODE_PRIVATE); }

    private SecretKey llave() throws Exception {
        KeyStore k = KeyStore.getInstance("AndroidKeyStore");
        k.load(null);
        if (k.containsAlias("visor")) return (SecretKey) k.getKey("visor", null);
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder("visor", KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return g.generateKey();
    }

    Dvr leerDvr() {
        Dvr d = new Dvr();
        d.host = p.getString("host", "192.168.1.101");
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

    void guardarDvr(Dvr d, int canales, boolean recordar, boolean auto) {
        SharedPreferences.Editor e = p.edit();
        if (!d.host.equals(p.getString("host", d.host))) e.clear(); // otro DVR: sus camaras son distintas
        e.putString("host", d.host).putString("usuario", d.usuario).putInt("rtsp", d.rtsp).putInt("http", d.http)
         .putInt("canales", canales).putBoolean("recordar", recordar).putBoolean("auto", auto).remove("clave");
        if (recordar) try {
            Cipher x = Cipher.getInstance("AES/GCM/NoPadding");
            x.init(Cipher.ENCRYPT_MODE, llave());
            e.putString("clave", Base64.encodeToString(x.getIV(), Base64.NO_WRAP) + ":"
                + Base64.encodeToString(x.doFinal(d.clave.getBytes("UTF-8")), Base64.NO_WRAP));
        } catch (Exception ex) { /* se pedira de nuevo */ }
        e.apply();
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
    List<String> nombres(Dvr d, int canales) {
        String s = p.getString("nombres", "");
        if (s.isEmpty() || !d.host.equals(p.getString("host", "")) || canales != p.getInt("canales", 0)) return null;
        return new ArrayList<String>(java.util.Arrays.asList(s.split("\n")));
    }

    void nombres(List<String> l) {
        StringBuilder s = new StringBuilder();
        for (String n : l) s.append(s.length() > 0 ? "\n" : "").append(n);
        p.edit().putString("nombres", s.toString()).apply();
    }

    int version(String k) { return p.getInt(k, 0); }

    void poner(String k, int v) { p.edit().putInt(k, v).apply(); }
    void poner(String k, boolean v) { p.edit().putBoolean(k, v).apply(); }
}
