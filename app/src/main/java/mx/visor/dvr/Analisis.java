package mx.visor.dvr;

import java.util.ArrayList;
import java.util.List;

/** Junta las dos pruebas: el movimiento propone y el reconocedor dice si es persona, vehiculo o animal. No usa nada de Android. */
class Analisis {
    static final int OTRO = 0, PERSONA = 1, VEHICULO = 2, ANIMAL = 3;

    /** Parte derecha de la imagen, ya girada, con lo que hay alrededor de la zona. */
    static class Vista { int[] rgb; int w, h; float zx, zy, zw, zh; } // z: la zona, en pixeles de esta vista
    interface Fuente { Vista vista(); void encontrado(Movimiento.Suceso s, Vista v, Red.Objeto o); }

    final Movimiento movimiento = new Movimiento();
    private volatile Red red; // null: solo movimiento
    private final List<float[]> vistos = new ArrayList<float[]>(); // tipo, x, y, w, h, segundo, suceso
    private int revisado = -100;
    private long costo; // promedio por imagen, en ns

    Analisis(Red r) { red = r; }

    void red(Red r) { red = r; }

    /** Devuelve el suceso en curso, o null si no pasa nada. */
    Movimiento.Suceso imagen(int seg, int[] zona, int cols, int[] todo, Fuente f) {
        Movimiento.Suceso s = movimiento.cuadro(seg, zona, cols, todo);
        if (red == null || (s == null && movimiento.bruto < 0.03f)) return s;
        // Tambien se revisa lo que parecia solo luz: alguien puede pasar justo con los faros
        int espera = s == null ? 2 : s.tipo == PERSONA ? 20 : s.revisadas < 6 ? 1 : costo > 500000000L ? 5 : 3;
        if (seg - revisado < espera) return s;
        revisado = seg;
        long t = System.nanoTime();
        Vista v = f.vista();
        Red.Objeto mejor = null;
        int tipo = OTRO;
        for (Red.Objeto o : red.reconocer(v.rgb, v.w, v.h, 416, 0.3f)) {
            int k = o.clase == 0 ? PERSONA : o.clase >= 1 && o.clase <= 7 && o.clase != 4 && o.clase != 6 ? VEHICULO
                : (o.clase == 15 || o.clase == 16) && o.seguro > 0.4f ? ANIMAL : OTRO;
            if (k == OTRO || Red.comun(o, v.zx, v.zy, v.zw, v.zh) < 0.15f * Math.min(o.w * o.h, v.zw * v.zh)) continue;
            if (mejor == null || (k == PERSONA && tipo != PERSONA) || (k == tipo && o.seguro > mejor.seguro)) { mejor = o; tipo = k; }
        }
        t = System.nanoTime() - t;
        costo = costo == 0 ? t : (costo * 7 + t) / 8;
        if (s != null) s.revisadas++;
        if (mejor == null || fijo(tipo, mejor, seg)) return s;
        if (s == null) s = movimiento.anotar(seg);
        s.revisadas = Math.max(1, s.revisadas);
        vistos.add(new float[] {tipo, mejor.x, mejor.y, mejor.w, mejor.h, seg, movimiento.sucesos.size()});
        boolean gana = s.tipo == OTRO || (tipo == PERSONA && s.tipo != PERSONA) || (tipo == s.tipo && mejor.seguro > s.seguro);
        if (gana) { s.tipo = tipo; s.seguro = mejor.seguro; f.encontrado(s, v, mejor); }
        return s;
    }

    /** Un coche estacionado o un poste que parece persona salen igual en varios sucesos: no son la novedad. */
    private boolean fijo(int tipo, Red.Objeto o, int seg) {
        int veces = 0, antes = -1, primera = seg;
        for (float[] q : vistos) {
            if (q[0] != tipo) continue;
            float c = Red.comun(o, q[1], q[2], q[3], q[4]);
            if (c < 0.75f * (o.w * o.h + q[3] * q[4] - c) || (int) q[6] == antes) continue;
            antes = (int) q[6];
            veces++;
            primera = Math.min(primera, (int) q[5]);
        }
        return tipo == PERSONA ? veces >= 4 && seg - primera > 900 : veces >= 2;
    }
}
