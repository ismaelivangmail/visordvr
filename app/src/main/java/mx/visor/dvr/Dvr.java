package mx.visor.dvr;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Datos de acceso al DVR y consultas por HTTP. No usa nada de Android. */
class Dvr {
    static class Error extends IOException { Error(String m) { super(m); } }
    /** Usuario o clave rechazados: no hay que reintentar, Dahua bloquea la cuenta. */
    static class ErrorClave extends Error { ErrorClave(String m) { super(m); } }

    String host = "", usuario = "admin", clave = "";
    int rtsp = 554, http = 80, canales = 0; // canales: 0 = los que diga el DVR
    String nombre = ""; // como lo llama el usuario

    String titulo() { return nombre.isEmpty() ? host : nombre; }
    // Lo que se aprende de este equipo al usarlo
    volatile boolean sinDescarga, sinEscala;

    String url(int canal, boolean hd) {
        return "rtsp://" + host + ":" + rtsp + "/cam/realmonitor?channel=" + canal + "&subtype=" + (hd ? 0 : 1);
    }

    private static String hash(boolean sha, String s) {
        try {
            StringBuilder r = new StringBuilder();
            for (byte b : MessageDigest.getInstance(sha ? "SHA-256" : "MD5").digest(s.getBytes("UTF-8")))
                r.append(String.format("%02x", b & 255));
            return r.toString();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    static String base64(byte[] d) {
        String t = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < d.length; i += 3) {
            int n = (d[i] & 255) << 16 | (i + 1 < d.length ? (d[i + 1] & 255) << 8 : 0) | (i + 2 < d.length ? d[i + 2] & 255 : 0);
            s.append(t.charAt(n >> 18)).append(t.charAt(n >> 12 & 63))
             .append(i + 1 < d.length ? t.charAt(n >> 6 & 63) : '=').append(i + 2 < d.length ? t.charAt(n & 63) : '=');
        }
        return s.toString();
    }

    static byte[] deBase64(String s) {
        String t = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int n = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            int v = t.indexOf(s.charAt(i));
            if (v < 0) continue;
            n = n << 6 | v;
            bits += 6;
            if (bits >= 8) { bits -= 8; o.write(n >> bits & 255); }
        }
        return o.toByteArray();
    }

    /** Elige el reto mas compatible de los que ofrece el servidor. */
    static String elegir(List<String> retos) {
        String r = null;
        for (String q : retos) {
            boolean dig = q.toLowerCase().startsWith("digest"), sha = q.toUpperCase().contains("SHA-256");
            if (dig && !sha) return q;
            if (dig || r == null) r = q;
        }
        return r;
    }

    String autorizacion(String reto, String metodo, String uri, int cuenta) {
        try {
            if (!reto.toLowerCase().startsWith("digest"))
                return "Basic " + base64((usuario + ":" + clave).getBytes("UTF-8"));
        } catch (IOException e) { throw new RuntimeException(e); }
        Map<String, String> p = new HashMap<String, String>();
        Matcher m = Pattern.compile("(\\w+)=(?:\"([^\"]*)\"|([^\\s,]+))").matcher(reto);
        while (m.find()) p.put(m.group(1).toLowerCase(), m.group(2) != null ? m.group(2) : m.group(3));
        String realm = v(p, "realm"), nonce = v(p, "nonce");
        boolean sha = v(p, "algorithm").contains("256");
        String a1 = hash(sha, usuario + ":" + realm + ":" + clave), a2 = hash(sha, metodo + ":" + uri);
        String s = "Digest username=\"" + usuario + "\", realm=\"" + realm + "\", nonce=\"" + nonce + "\", uri=\"" + uri + "\"";
        if (v(p, "qop").contains("auth")) {
            String cn = UUID.randomUUID().toString().replace("-", ""), nc = String.format("%08x", cuenta);
            s += ", qop=auth, nc=" + nc + ", cnonce=\"" + cn + "\", response=\""
                + hash(sha, a1 + ":" + nonce + ":" + nc + ":" + cn + ":auth:" + a2) + "\"";
        } else s += ", response=\"" + hash(sha, a1 + ":" + nonce + ":" + a2) + "\"";
        if (p.containsKey("algorithm")) s += ", algorithm=" + p.get("algorithm");
        if (p.containsKey("opaque")) s += ", opaque=\"" + p.get("opaque") + "\"";
        return s;
    }

    private static String v(Map<String, String> p, String k) { return p.containsKey(k) ? p.get(k) : ""; }

    private HttpURLConnection abrir(String uri, String aut) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + http + uri).openConnection(Proxy.NO_PROXY);
        c.setConnectTimeout(5000);
        c.setReadTimeout(5000);
        c.setInstanceFollowRedirects(false);
        if (aut != null) c.setRequestProperty("Authorization", aut);
        return c;
    }

    /** Abre una direccion del DVR con la cuenta puesta; ya se puede leer la respuesta. */
    HttpURLConnection pedir(String uri) throws IOException {
        HttpURLConnection c = abrir(uri, null);
        if (c.getResponseCode() != 401) return c;
        List<String> retos = new ArrayList<String>();
        for (Map.Entry<String, List<String>> e : c.getHeaderFields().entrySet())
            if ("WWW-Authenticate".equalsIgnoreCase(e.getKey())) retos.addAll(e.getValue());
        c.disconnect();
        if (retos.isEmpty()) throw new Error("Sin acceso");
        return abrir(uri, autorizacion(elegir(retos), "GET", uri, 1));
    }

    String consultar(String uri) throws IOException {
        HttpURLConnection c = pedir(uri);
        int cod = c.getResponseCode();
        InputStream in = cod < 400 ? c.getInputStream() : c.getErrorStream();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[4096];
        int k;
        while (in != null && o.size() < 200000 && (k = in.read(b)) > 0) o.write(b, 0, k);
        c.disconnect();
        String t = o.toString("UTF-8");
        if (cod != 200 && !t.contains("No Events")) throw new Error("El DVR respondió " + cod);
        return t;
    }

    /** Nombres de las camaras; si el DVR no los da, los numera. */
    List<String> nombres(int cuantas) {
        List<String> l = new ArrayList<String>();
        try {
            Matcher m = Pattern.compile("ChannelTitle\\[(\\d+)\\]\\.Name=(.*)")
                .matcher(consultar("/cgi-bin/configManager.cgi?action=getConfig&name=ChannelTitle"));
            while (m.find()) {
                int i = Integer.parseInt(m.group(1));
                if (i >= 64) continue;
                while (l.size() <= i) l.add("Cámara " + (l.size() + 1));
                if (!m.group(2).trim().isEmpty()) l.set(i, m.group(2).trim());
            }
        } catch (Exception e) { /* opcional */ }
        int n = cuantas > 0 ? cuantas : l.isEmpty() ? 8 : l.size();
        while (l.size() < n) l.add("Cámara " + (l.size() + 1));
        return new ArrayList<String>(l.subList(0, n));
    }

    /** Canales que el DVR reporta sin video; null si no lo informa. */
    Set<Integer> sinVideo() {
        try {
            String t = consultar("/cgi-bin/eventManager.cgi?action=getEventIndexes&code=VideoLoss");
            Set<Integer> s = new HashSet<Integer>();
            Matcher m = Pattern.compile("channels\\[\\d+\\]=(\\d+)").matcher(t);
            while (m.find()) s.add(Integer.parseInt(m.group(1)) + 1);
            return s.isEmpty() && !t.contains("No Events") ? null : s;
        } catch (Exception e) { return null; }
    }
}
