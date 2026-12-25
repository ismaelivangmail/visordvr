package mx.visor.dvr;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Consulta la ultima version publicada en GitHub. No usa nada de Android. */
class Version {
    private static final String BASE = "https://github.com/ismaelivangmail/visordvr/releases/";

    static String nombre(int n) { return "1." + n; }

    static String enlace(int n) { return BASE + "download/v" + nombre(n) + "/VisorDVR.apk"; }

    /** Numero de la version mas nueva: "latest" redirige a .../tag/v1.N */
    static int ultima() throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + "latest").openConnection();
        try {
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestMethod("HEAD");
            c.getResponseCode();
            String l = c.getHeaderField("Location");
            Matcher m = Pattern.compile("/tag/v1\\.(\\d{1,8})$").matcher(l == null ? "" : l);
            if (!m.find()) throw new IOException("Respuesta inesperada");
            return Integer.parseInt(m.group(1));
        } finally { c.disconnect(); }
    }
}
