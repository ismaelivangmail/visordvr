package mx.visor.dvr;

/** Acercamiento y desplazamiento de la imagen, medidos desde el centro. No usa nada de Android. */
class Zoom {
    static final float MAXIMO = 8;
    float escala = 1, x, y;
    private float ancho, alto, vistaAncho, vistaAlto;

    /** Tamano de la imagen sin acercar y del espacio donde se ve. */
    void medidas(float ancho, float alto, float vistaAncho, float vistaAlto) {
        this.ancho = ancho;
        this.alto = alto;
        this.vistaAncho = vistaAncho;
        this.vistaAlto = vistaAlto;
        acotar();
    }

    boolean cerca() { return escala > 1.01f; }

    void quitar() { escala = 1; x = y = 0; }

    /** Cambia la escala dejando quieto el punto (px, py), que se mide desde el centro de la vista. */
    void hasta(float nueva, float px, float py) {
        nueva = Math.max(1, Math.min(MAXIMO, nueva));
        float f = nueva / escala;
        x = px - (px - x) * f;
        y = py - (py - y) * f;
        escala = nueva;
        acotar();
    }

    void mover(float dx, float dy) { x += dx; y += dy; acotar(); }

    /** Punto de la vista a punto de la imagen sin girar (0 a 1). w y h: tamano de la imagen sin girar ni acercar. */
    float[] aImagen(float px, float py, float w, float h, int giro) {
        double g = Math.toRadians(-giro), a = (px - vistaAncho / 2 - x) / escala, b = (py - vistaAlto / 2 - y) / escala;
        return new float[] {(float) (a * Math.cos(g) - b * Math.sin(g)) / w + 0.5f, (float) (a * Math.sin(g) + b * Math.cos(g)) / h + 0.5f};
    }

    float[] aVista(float u, float v, float w, float h, int giro) {
        double g = Math.toRadians(giro), a = (u - 0.5f) * w, b = (v - 0.5f) * h;
        return new float[] {(float) (a * Math.cos(g) - b * Math.sin(g)) * escala + x + vistaAncho / 2,
            (float) (a * Math.sin(g) + b * Math.cos(g)) * escala + y + vistaAlto / 2};
    }

    /** La imagen no se separa de los bordes; si es mas chica que la vista, queda centrada. */
    private void acotar() {
        float mx = Math.max(0, (ancho * escala - vistaAncho) / 2), my = Math.max(0, (alto * escala - vistaAlto) / 2);
        x = Math.max(-mx, Math.min(mx, x));
        y = Math.max(-my, Math.min(my, y));
    }
}
