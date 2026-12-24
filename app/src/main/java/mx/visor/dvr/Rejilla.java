package mx.visor.dvr;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import java.util.ArrayList;
import java.util.List;

/** Vertical: camaras apiladas con scroll. Horizontal: cuadricula. Ampliada: una sola. */
class Rejilla extends ViewGroup {
    int altoPantalla, una;
    private final Ajustes ajustes;
    private int[][] marcos = new int[0][];

    Rejilla(Context c, Ajustes a) { super(c); ajustes = a; }

    Camara camara(int i) { return (Camara) getChildAt(i); }

    @Override protected void onMeasure(int ms, int hs) {
        int w = MeasureSpec.getSize(ms), h = altoPantalla, n = getChildCount(), sep = Math.max(1, (int) getResources().getDisplayMetrics().density);
        marcos = new int[n][];
        int total = h;
        if (una > 0 || n == 0) {
            for (int i = 0; i < n; i++) marcos[i] = new int[] {0, 0, w, h};
        } else if (h > w) {
            int y = 0;
            for (int i = 0; i < n; i++) {
                int a = Math.round(w / camara(i).aspecto());
                marcos[i] = new int[] {0, y, w, y + a};
                y += a + sep;
            }
            total = Math.max(h, y - sep);
        } else {
            boolean[] vertical = new boolean[n], doble = new boolean[n];
            List<Float> asp = new ArrayList<Float>();
            for (int i = 0; i < n; i++) {
                vertical[i] = ajustes.vertical(camara(i).canal);
                doble[i] = ajustes.doble(camara(i).canal);
                asp.add(camara(i).aspecto());
            }
            Acomodo a = Acomodo.de(vertical, doble);
            int[] x = a.bordes(w, h, asp, vertical);
            for (int i = 0; i < n; i++) {
                int[] q = a.celdas[i];
                marcos[i] = new int[] {x[q[0]], h * q[1] / a.filas, x[q[0] + q[2]] - sep, h * (q[1] + q[3]) / a.filas - sep};
            }
        }
        for (int i = 0; i < n; i++)
            getChildAt(i).measure(MeasureSpec.makeMeasureSpec(marcos[i][2] - marcos[i][0], MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(marcos[i][3] - marcos[i][1], MeasureSpec.EXACTLY));
        setMeasuredDimension(w, total);
    }

    @Override protected void onLayout(boolean c, int l, int t, int r, int b) {
        for (int i = 0; i < getChildCount() && i < marcos.length; i++) {
            View v = getChildAt(i);
            v.layout(marcos[i][0], marcos[i][1], marcos[i][2], marcos[i][3]);
        }
    }
}
