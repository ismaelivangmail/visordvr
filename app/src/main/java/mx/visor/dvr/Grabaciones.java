package mx.visor.dvr;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Busca que hay grabado en el DVR. Las horas son segundos desde la medianoche del DVR. No usa nada de Android. */
class Grabaciones {
    static final int DIA = 86400;

    static class Clip {
        final int ini, fin;
        final boolean evento; // por movimiento o alarma, no continua
        Clip(int i, int f, boolean e) { ini = i; fin = f; evento = e; }
    }

    /** Lo grabado de una camara en un dia. */
    static class Dia {
        final long fecha; // medianoche, en milisegundos UTC
        final int canal;
        final boolean conocido; // false: el DVR no dijo que hay, solo queda intentar
        final List<Clip> clips;
        final List<int[]> tramos = new ArrayList<int[]>(); // clips seguidos, unidos

        Dia(long fecha, int canal, List<Clip> l) {
            this.fecha = fecha;
            this.canal = canal;
            conocido = l != null;
            clips = l == null ? new ArrayList<Clip>() : l;
            Collections.sort(clips, new Comparator<Clip>() {
                @Override public int compare(Clip a, Clip b) { return a.ini != b.ini ? a.ini - b.ini : a.fin - b.fin; }
            });
            if (!conocido) tramos.add(new int[] {0, DIA - 1});
            for (Clip c : clips) {
                int[] u = tramos.isEmpty() ? null : tramos.get(tramos.size() - 1);
                if (u != null && c.ini <= u[1] + 3) u[1] = Math.max(u[1], c.fin);
                else tramos.add(new int[] {c.ini, c.fin});
            }
        }

        /** Tramo que contiene ese segundo o el siguiente; null si ya no hay. */
        int[] tramo(int s) {
            for (int[] t : tramos) if (s < t[1] - 1) return t;
            return null;
        }

        /** Inicio del evento anterior o siguiente; si solo hay grabacion continua, del tramo. -1 si no hay. */
        int salto(int s, boolean adelante) {
            List<Integer> l = new ArrayList<Integer>();
            int fin = -100;
            for (Clip c : clips) if (c.evento) { if (c.ini > fin + 10) l.add(c.ini); fin = Math.max(fin, c.fin); }
            if (l.isEmpty() && conocido) for (int[] t : tramos) l.add(t[0]);
            int r = -1;
            for (int i : l) {
                if (adelante && i > s + 1) return i;
                if (!adelante && i < s - 4) r = i; // con margen, para poder seguir hacia atras
            }
            return r;
        }

        String hora(int s) {
            Calendar c = calendario(fecha);
            s = Math.max(0, Math.min(DIA - 1, s));
            return String.format(Locale.US, "%04d_%02d_%02d_%02d_%02d_%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1,
                c.get(Calendar.DAY_OF_MONTH), s / 3600, s / 60 % 60, s % 60);
        }
    }

    static Calendar calendario(long ms) {
        Calendar c = new GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US);
        c.setTimeInMillis(ms);
        return c;
    }

    static long medianoche(long ms) { return ms - ((ms % 86400000L) + 86400000L) % 86400000L; }

    private static final Pattern FECHA = Pattern.compile("(\\d{4})-(\\d{1,2})-(\\d{1,2})[ T](\\d{1,2}):(\\d{1,2}):(\\d{1,2})");

    static long leerFecha(String s) {
        Matcher m = FECHA.matcher(s == null ? "" : s);
        if (!m.find()) return -1;
        Calendar c = calendario(0);
        c.clear();
        c.set(n(m, 1), n(m, 2) - 1, n(m, 3), n(m, 4), n(m, 5), n(m, 6));
        return c.getTimeInMillis();
    }

    private static int n(Matcher m, int i) { return Integer.parseInt(m.group(i)); }

    private static String escribir(long ms) {
        Calendar c = calendario(ms);
        return String.format(Locale.US, "%04d-%02d-%02d%%20%02d:%02d:%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1,
            c.get(Calendar.DAY_OF_MONTH), c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND));
    }

    // ---------- Busqueda ----------
    private static class Archivo { long ini = -1, fin = -1; int canal = -1; boolean evento; }

    private final Dvr dvr;
    private volatile int suma = Integer.MIN_VALUE; // 0 o -1: algunos equipos cuentan los canales desde 0
    private volatile boolean sirve; // la busqueda ya funciono alguna vez: un error significa que no hay nada
    volatile String detalle = "Sin consultar";

    Grabaciones(Dvr d) { dvr = d; }

    private static final String RUTA = "/cgi-bin/mediaFileFind.cgi?action=";

    /** Archivos de un periodo; hasta "paginas" de 100. null si el DVR no acepta la busqueda. */
    private List<Archivo> buscar(int canal, long de, long a, int paginas) throws IOException {
        Matcher m = Pattern.compile("result=(\\d+)").matcher(dvr.consultar(RUTA + "factory.create"));
        if (!m.find()) throw new Dvr.Error("El DVR no permite buscar grabaciones");
        String id = "&object=" + m.group(1);
        List<Archivo> l = new ArrayList<Archivo>();
        try {
            try {
                dvr.consultar(RUTA + "findFile" + id + "&condition.Channel=" + canal + "&condition.StartTime=" + escribir(de)
                    + "&condition.EndTime=" + escribir(a) + "&condition.Types[0]=dav");
            } catch (Dvr.Error e) {
                detalle = "findFile: " + e.getMessage();
                return null; // tambien contesta asi cuando no hay nada
            }
            for (int p = 0; p < paginas; p++) {
                String t = dvr.consultar(RUTA + "findNextFile" + id + "&count=100");
                Matcher f = Pattern.compile("found=(\\d+)").matcher(t);
                int cuantos = f.find() ? Integer.parseInt(f.group(1)) : 0;
                if (p == 0) detalle = t.length() > 420 ? t.substring(0, 420) : t;
                Archivo[] v = new Archivo[100];
                Matcher k = Pattern.compile("items\\[(\\d+)\\]\\.(StartTime|EndTime|Channel|Flags\\[\\d+\\])=(.*)").matcher(t);
                while (k.find()) {
                    int i = Integer.parseInt(k.group(1));
                    if (i >= 100) continue;
                    if (v[i] == null) v[i] = new Archivo();
                    String c = k.group(2), x = k.group(3).trim();
                    if (c.equals("StartTime")) v[i].ini = leerFecha(x);
                    else if (c.equals("EndTime")) v[i].fin = leerFecha(x);
                    else if (c.equals("Channel")) try { v[i].canal = Integer.parseInt(x); } catch (NumberFormatException e) { /* sin dato */ }
                    else if (x.equalsIgnoreCase("Event") || x.equalsIgnoreCase("Alarm") || x.equalsIgnoreCase("Motion")) v[i].evento = true;
                }
                for (Archivo q : v) if (q != null && q.ini >= 0 && q.fin > q.ini) l.add(q);
                if (cuantos < 100) break;
            }
            sirve = true;
            return l;
        } finally {
            try { dvr.consultar(RUTA + "close" + id); dvr.consultar(RUTA + "destroy" + id); } catch (IOException e) { /* da igual */ }
        }
    }

    /** Como buscar(), pero averigua primero desde que numero cuenta los canales este DVR. */
    private List<Archivo> buscarCanal(int canal, long de, long a, int paginas) throws IOException {
        if (suma != Integer.MIN_VALUE) return buscar(canal + suma, de, a, paginas);
        // Se averigua con la primera camara: que numero la encuentra y con cual contesta el DVR
        List<Archivo> uno = buscar(1, de, a, 1);
        boolean hay = uno != null && !uno.isEmpty();
        if (hay && uno.get(0).canal != 1) suma = 0; // se pide desde 1 y contesta desde 0: lo normal
        else {
            List<Archivo> cero = buscar(0, de, a, 1);
            if (cero != null && !cero.isEmpty() && cero.get(0).canal == 0) suma = -1;
            else if (hay) suma = 0;
        }
        return buscar(canal + (suma == -1 ? -1 : 0), de, a, paginas);
    }

    Dia dia(int canal, long fecha) {
        List<Clip> clips = null;
        try {
            List<Archivo> l = buscarCanal(canal, fecha, fecha + 86399000L, 30);
            if (l != null || sirve) clips = new ArrayList<Clip>();
            if (l != null) for (Archivo q : l) {
                int i = (int) Math.max(0, (q.ini - fecha) / 1000), f = (int) Math.min(DIA, (q.fin - fecha) / 1000);
                if (f > i) clips.add(new Clip(i, f, q.evento));
            }
        } catch (IOException e) { detalle = "Búsqueda: " + e.getMessage(); clips = null; }
        catch (RuntimeException e) { detalle = "Búsqueda: " + e; clips = null; }
        return new Dia(fecha, canal, clips);
    }

    interface Hallazgo { boolean dias(boolean[] conVideo); }

    /** Marca los dias del mes con grabacion (1 a 31) y avisa conforme los encuentra. false si no se pudo. */
    boolean mes(int canal, long primero, Hallazgo h) {
        Calendar c = calendario(primero);
        int total = c.getActualMaximum(Calendar.DAY_OF_MONTH);
        long fin = primero + total * 86400000L - 1000;
        boolean[] d = new boolean[32];
        try {
            long de = primero;
            while (de < fin) {
                List<Archivo> l = buscarCanal(canal, de, fin, 1);
                if (l == null) return sirve;
                long ultimo = de;
                for (Archivo q : l) {
                    for (long t = medianoche(Math.max(q.ini, primero)); t <= Math.min(q.fin - 1000, fin); t += 86400000L)
                        d[(int) ((t - primero) / 86400000L) + 1] = true;
                    ultimo = Math.max(ultimo, q.ini);
                }
                if (!h.dias(d)) return true;
                if (l.size() < 90) break; // ya no hay mas
                de = medianoche(ultimo) + 86400000L; // ese dia ya esta marcado: seguir en el siguiente
            }
            return true;
        } catch (IOException e) { detalle = "Mes: " + e.getMessage(); return false; }
        catch (RuntimeException e) { detalle = "Mes: " + e; return false; }
    }

    /** Diferencia entre el reloj del DVR y el de este equipo, en milisegundos. */
    long desfase() {
        long local = System.currentTimeMillis();
        local += TimeZone.getDefault().getOffset(local);
        long base = local - System.currentTimeMillis();
        try {
            long t = leerFecha(dvr.consultar("/cgi-bin/global.cgi?action=getCurrentTime"));
            if (t > 0) return t - System.currentTimeMillis();
        } catch (IOException e) { /* se usa la hora local */ }
        return base;
    }

    /** Desde donde seguir cuando se corta en "llego"; -1 si hay que contar un fallo y repetir. */
    static int siguiente(int desde, int llego, int[] tramo) {
        if (llego >= tramo[1] - 4 || (llego <= desde + 1 && llego >= tramo[1] - 15)) return tramo[1] + 1;
        return llego > desde + 1 ? llego : -1;
    }
}
