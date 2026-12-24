package mx.visor.dvr;

/** Lee ancho y alto del SPS de H.264 o H.265. */
class Sps {
    private final byte[] b;
    private int n, pos;

    private Sps(byte[] nal, int salto) {
        b = new byte[nal.length];
        int ceros = 0;
        for (int i = salto; i < nal.length; i++) { // quita los bytes de emulacion 00 00 03
            if (ceros >= 2 && nal[i] == 3) { ceros = 0; continue; }
            b[n++] = nal[i];
            ceros = nal[i] == 0 ? ceros + 1 : 0;
        }
    }

    private int bit() {
        if (pos >= n * 8) throw new IllegalArgumentException("SPS corto");
        int r = b[pos >> 3] >> (7 - (pos & 7)) & 1;
        pos++;
        return r;
    }

    private int u(int k) { int r = 0; while (k-- > 0) r = r << 1 | bit(); return r; }

    private int ue() { int z = 0; while (bit() == 0) if (++z > 31) throw new IllegalArgumentException(); return (1 << z) - 1 + u(z); }

    private int se() { int k = ue(); return (k & 1) != 0 ? (k + 1) / 2 : -(k / 2); }

    static int[] medidas(byte[] sps, boolean h265) {
        try {
            int[] r = h265 ? new Sps(sps, 2).hevc() : new Sps(sps, 1).avc();
            if (r[0] >= 16 && r[1] >= 16 && r[0] <= 8192 && r[1] <= 8192) return r;
        } catch (RuntimeException e) { /* se usa un tamano comun */ }
        return new int[] {1920, 1080};
    }

    private int[] avc() {
        int perfil = u(8);
        u(16);
        ue();
        int croma = 1;
        if (perfil == 100 || perfil == 110 || perfil == 122 || perfil == 244 || perfil == 44 || perfil == 83 || perfil == 86 || perfil == 118 || perfil == 128) {
            croma = ue();
            if (croma == 3) bit();
            ue(); ue(); bit();
            if (bit() == 1)
                for (int i = 0; i < (croma == 3 ? 12 : 8); i++)
                    if (bit() == 1) {
                        int ultimo = 8, sig = 8;
                        for (int j = 0; j < (i < 6 ? 16 : 64); j++) {
                            if (sig != 0) sig = (ultimo + se() + 256) % 256;
                            ultimo = sig == 0 ? ultimo : sig;
                        }
                    }
        }
        ue();
        int poc = ue();
        if (poc == 0) ue();
        else if (poc == 1) { bit(); se(); se(); for (int i = ue(); i > 0; i--) se(); }
        ue(); bit();
        int w = (ue() + 1) * 16, mapa = ue() + 1, soloCuadros = bit();
        if (soloCuadros == 0) bit();
        bit();
        int h = mapa * 16 * (2 - soloCuadros);
        if (bit() == 1) {
            int cx = croma == 1 || croma == 2 ? 2 : 1, cy = (croma == 1 ? 2 : 1) * (2 - soloCuadros);
            w -= (ue() + ue()) * cx;
            h -= (ue() + ue()) * cy;
        }
        return new int[] {w, h};
    }

    private int[] hevc() {
        u(4);
        int sub = u(3);
        bit();
        pos += 88; // perfil general
        u(8);
        boolean[] pp = new boolean[8], pl = new boolean[8];
        for (int i = 0; i < sub; i++) { pp[i] = bit() == 1; pl[i] = bit() == 1; }
        if (sub > 0) u((8 - sub) * 2);
        for (int i = 0; i < sub; i++) { if (pp[i]) pos += 88; if (pl[i]) pos += 8; }
        ue();
        int croma = ue();
        if (croma == 3) bit();
        int w = ue(), h = ue();
        if (bit() == 1) {
            w -= (ue() + ue()) * (croma == 1 || croma == 2 ? 2 : 1);
            h -= (ue() + ue()) * (croma == 1 ? 2 : 1);
        }
        return new int[] {w, h};
    }
}
