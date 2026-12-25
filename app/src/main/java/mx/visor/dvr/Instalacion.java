package mx.visor.dvr;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.widget.Toast;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Descarga una version y se la entrega al instalador de Android, que pide confirmar y comprueba la firma. */
public class Instalacion extends BroadcastReceiver {
    interface Avance { boolean sigue(int porcentaje); }

    static void instalar(Context c, int version, Avance avance) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(Version.enlace(version)).openConnection();
        h.setConnectTimeout(10000);
        h.setReadTimeout(15000);
        PackageInstaller p = c.getPackageManager().getPackageInstaller();
        PackageInstaller.Session s = null;
        boolean listo = false;
        try {
            if (h.getResponseCode() != 200) throw new IOException("GitHub respondió " + h.getResponseCode());
            int total = h.getContentLength();
            PackageInstaller.SessionParams d = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            d.setAppPackageName(c.getPackageName());
            int id = p.createSession(d);
            s = p.openSession(id);
            InputStream in = h.getInputStream();
            OutputStream o = s.openWrite("visor", 0, total > 0 ? total : -1);
            try {
                byte[] b = new byte[16384];
                int k, van = 0;
                while ((k = in.read(b)) > 0) {
                    o.write(b, 0, k);
                    van += k;
                    if (!avance.sigue(total > 0 ? (int) (van * 100L / total) : 0)) return;
                }
                if (total > 0 && van != total) throw new IOException("La descarga quedó incompleta");
                s.fsync(o);
            } finally { o.close(); }
            int banderas = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? 1 << 25 : 0); // FLAG_MUTABLE
            Intent i = new Intent(c, Instalacion.class).setPackage(c.getPackageName());
            s.commit(PendingIntent.getBroadcast(c, id, i, banderas).getIntentSender());
            listo = true;
        } finally {
            h.disconnect();
            if (s != null) { if (!listo) s.abandon(); s.close(); }
        }
    }

    @Override public void onReceive(Context c, Intent i) {
        int e = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (e == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmar = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirmar == null) return;
            try { c.startActivity(confirmar.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return; }
            catch (RuntimeException x) { /* se avisa abajo */ }
        } else if (e == PackageInstaller.STATUS_SUCCESS || e == PackageInstaller.STATUS_FAILURE_ABORTED) return;
        String m = e == PackageInstaller.STATUS_FAILURE_BLOCKED ? "El equipo bloqueó la actualización. En Samsung, revisa el Bloqueador automático."
            : e == PackageInstaller.STATUS_FAILURE_STORAGE ? "No hay espacio para actualizar."
            : "No se pudo actualizar. " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        Toast.makeText(c, m, Toast.LENGTH_LONG).show();
    }
}
