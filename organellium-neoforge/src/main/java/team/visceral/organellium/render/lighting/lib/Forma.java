// [DELTA] LUMINA 2.0 (2026-11-17) - lib: LA FORMA DEL CHARCO, Y COMO SE MIDE.
//
// L26: la ESCALA se hereda de vanilla, pero la FORMA se corrige. Vanilla propaga a 6 vecinos (L1) y su
// iso-superficie es un octaedro: en el suelo, un DIAMANTE. Se ve como la esquina de un cubo de voxeles.
// Nuestro defecto por defecto es CIRCULO (euclidiana), y el diamante queda como valvula de una linea
// (`form=diamante`) para poder comparar sin tocar codigo.
//
// El nivel es CONTINUO (no se cuantiza a 15 escalones): asi no hay bandas concentricas y el borde se apaga
// solo, porque la curva de `Ley` tiene derivada finita en 0. (o_-)
package team.visceral.organellium.render.lighting.lib;

/** La iso-superficie de un emisor. (o_-) */
public enum Forma {

    /** Esfera; en el suelo, circulo. Es el defecto: es lo que se ve como una luz. (o_-) */
    CIRCULO {
        @Override
        public float distancia(float dx, float dy, float dz) {
            return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
    },

    /** Octaedro; la propagacion 6-conexa de vanilla. Sirve para A/B contra el aspecto del juego. (o_-) */
    DIAMANTE {
        @Override
        public float distancia(float dx, float dy, float dz) {
            return Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
        }
    };

    private static final float INVERSA_RAIZ2 = 0.70710678f;

    /** La distancia de la iso-superficie, en bloques. (o_-) */
    public abstract float distancia(float dx, float dy, float dz);

    /** El nivel que deja un emisor de `nivelEmisor` en un desplazamiento dado (algebra de nivel). (o_-) */
    public float nivelEn(float nivelEmisor, float dx, float dy, float dz) {
        return nivelEmisor - distancia(dx, dy, dz);
    }

    /**
     * **La puerta G1b**: cociente entre el alcance en la diagonal y el alcance en el eje, a la misma altura.
     * CIRCULO da 1,0; DIAMANTE da 0,707. Un valor fuera de [0,98, 1,02] con `form=circulo` es un bug. (o_-)
     */
    public float circularidad(float nivelEmisor) {
        float eje = alcanceEnElEje(nivelEmisor);
        float diag = alcanceEnLaDiagonal(nivelEmisor);
        return eje <= 0.0f ? 1.0f : diag / eje;
    }

    /** Resuelve `nivelEn(..) = 0` sobre el eje X y devuelve la distancia euclidiana. (o_-) */
    public float alcanceEnElEje(float nivelEmisor) {
        float n = Math.max(0.0f, nivelEmisor);
        if (n <= 0.0f) {
            return 0.0f;
        }
        // Busqueda binaria sobre la distancia euclidiana: vale para las dos formas y no hay formula a mano.
        float lo = 0.0f;
        float hi = 4.0f * n + 4.0f;
        for (int i = 0; i < 40; i++) {
            float mid = 0.5f * (lo + hi);
            if (nivelEn(n, mid, 0.0f, 0.0f) > 0.0f) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return 0.5f * (lo + hi);
    }

    /** Resuelve `nivelEn(..) = 0` sobre la diagonal (x=z) y devuelve la distancia euclidiana. (o_-) */
    public float alcanceEnLaDiagonal(float nivelEmisor) {
        float n = Math.max(0.0f, nivelEmisor);
        if (n <= 0.0f) {
            return 0.0f;
        }
        float lo = 0.0f;
        float hi = 4.0f * n + 4.0f;
        for (int i = 0; i < 40; i++) {
            float mid = 0.5f * (lo + hi);
            float c = mid * INVERSA_RAIZ2;
            if (nivelEn(n, c, 0.0f, c) > 0.0f) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return 0.5f * (lo + hi);
    }

    /** Lee la forma de la configuracion sin romper si el valor no existe: el defecto es el circulo. (o_-) */
    public static Forma de(String nombre) {
        return "diamante".equalsIgnoreCase(nombre) ? DIAMANTE : CIRCULO;
    }
}
