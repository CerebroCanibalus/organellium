// [DELTA]
package team.visceral.organellium.render.lighting;

/**
 * [DELTA] LUMINA (2026-10-21): LAS FUENTES DE LUZ **TRANSITORIAS** (las que tienen vida y no son
 * ni un bloque ni una entidad: por ahora, las EXPLOSIONES).
 *
 * <p><b>POR QUE EXISTE</b>: el motor tiene dos familias de fuentes, y las dos son "permanentes":
 * los emisores COLOCADOS (van al campo, horneados por secion) y las fuentes DINAMICAS (la antorcha
 * en la mano, los mobs con antorcha, un item tirado...), que se recalculan ENTERAS cada frame desde
 * el estado del mundo. Una explosion no esta en ninguna de las dos: no es un bloque, no es una
 * entidad, y desaparece a los pocos cientos de milisegundos.</p>
 *
 * <p><b>LA LISTA</b>: un buffer fijo (sin asignaciones por frame) con la vida de cada fuente. El
 * decaimiento lo calcula el reloj del sistema (asi no depende del tick del juego, que puede parar
 * en un menu).</p>
 *
 * <p><b>LA AUTORIDAD</b>: como todo lo que se mueve, esto va por el <b>SPLAT</b> (el mismo volumen
 * que la antorcha en la mano), nunca por el campo (el campo es "permanente" por definicion).</p>
 */
public final class TransientLightSources {

    /** Cuantas fuentes transitorias caben a la vez (es el mismo K que el resto de fuentes). */
    public static final int MAX = 8;

    private static final float[] X = new float[MAX];
    private static final float[] Y = new float[MAX];
    private static final float[] Z = new float[MAX];
    private static final float[] R = new float[MAX];
    private static final float[] G = new float[MAX];
    private static final float[] B = new float[MAX];
    /** La intensidad BASE (la del frame en que nacio). */
    private static final float[] INTENSITY = new float[MAX];
    /** La vida restante (en segundos) y la vida maxima (para el decaimiento). */
    private static final float[] LIFE = new float[MAX];
    private static final float[] LIFE_MAX = new float[MAX];
    /** El alcance en bloques (una explosion llega mas lejos que una antorcha). */
    private static final float[] RADIUS = new float[MAX];

    private static int count;
    private static long lastNanos;

    private TransientLightSources() {
    }

    /**
     * Anade una fuente transitoria (si el buffer esta lleno, se replaces la mas vieja: una
     * explosion nueva siempre es mas interesante que una que se esta muriendo).
     */
    public static void offer(double x, double y, double z, float r, float g, float b,
            float intensity, float seconds, float radius) {
        int slot = count;
        if (slot >= MAX) {
            // El buffer lleno => se recicla el que tiene menos vida (la mas vieja).
            slot = 0;
            float worst = Float.MAX_VALUE;
            for (int i = 0; i < MAX; i++) {
                if (LIFE[i] < worst) {
                    worst = LIFE[i];
                    slot = i;
                }
            }
        } else {
            count++;
        }
        X[slot] = (float) x;
        Y[slot] = (float) y;
        Z[slot] = (float) z;
        R[slot] = r;
        G[slot] = g;
        B[slot] = b;
        INTENSITY[slot] = intensity;
        LIFE[slot] = seconds;
        LIFE_MAX[slot] = seconds;
        RADIUS[slot] = radius;
    }

    /**
     * Una EXPLOSION (el General la pidio el 2026-10-21: "explosiones", por lore: el fuego ilumina).
     *
     * @param power la potencia de la explosion (la del paquete: 4 = TNT).
     */
    public static void explosion(double x, double y, double z, float power) {
        // [DELTA] LUMINA (2026-10-21): el General dijo que la TNT "tiene muy poco rango, apenas me
        // alejo 20 bloques y se muere" => el radio subio de 9 a ~20 bloques (la TNT tiene power 4) y
        // la vida de 0,7 s a 1,2 s (el destello dura mas).
        float radius = Math.min(24.0f, 8.0f + power * 3.0f);
        // El color del fuego: blanco-naranja. El nivel: una explosion es MUY brillante.
        offer(x, y, z, 1.0f, 0.65f, 0.30f, 1.0f, 1.2f, radius);
    }

    /**
     * [DELTA] LUMINA 2.0 P10b-2 (2026-11-18): LA EXPLOSION DE UN MUNDO NO ILUMINA EL OTRO.
     *
     * <p>Una TNT del Overworld deja una fuente con 1,2 s de vida en coordenadas de MUNDO. Al cambiar de
     * dimension esas coordenadas caen en el sitio del Nether donde estuvo la explosion -y ahi se ve un
     * destello sin explosion-. Se vacia la lista en el cambio de mundo. (o_-)</p>
     */
    public static void reiniciarMundo() {
        count = 0;
        lastNanos = 0L;
    }

    /** Pasa el tiempo: descuenta la vida y compacta la lista. Se llama una vez por frame. */
    public static void tick() {
        long now = System.nanoTime();
        float dt = lastNanos == 0L ? 0.0f : (now - lastNanos) / 1_000_000_000.0f;
        lastNanos = now;
        if (dt <= 0.0f) {
            return;
        }
        // Un salto enorme (el juego estuvo parado) no debe matar todas las fuentes de golpe.
        if (dt > 0.5f) {
            dt = 0.5f;
        }
        for (int i = 0; i < count; i++) {
            LIFE[i] -= dt;
        }
        // Compacta (quita las muertas).
        int w = 0;
        for (int i = 0; i < count; i++) {
            if (LIFE[i] <= 0.0f) {
                continue;
            }
            if (w != i) {
                X[w] = X[i];
                Y[w] = Y[i];
                Z[w] = Z[i];
                R[w] = R[i];
                G[w] = G[i];
                B[w] = B[i];
                INTENSITY[w] = INTENSITY[i];
                LIFE[w] = LIFE[i];
                LIFE_MAX[w] = LIFE_MAX[i];
                RADIUS[w] = RADIUS[i];
            }
            w++;
        }
        count = w;
    }

    public static int count() {
        return count;
    }

    public static float x(int i) {
        return X[i];
    }

    public static float y(int i) {
        return Y[i];
    }

    public static float z(int i) {
        return Z[i];
    }

    public static float r(int i) {
        return R[i];
    }

    public static float g(int i) {
        return G[i];
    }

    public static float b(int i) {
        return B[i];
    }

    public static float radius(int i) {
        return RADIUS[i];
    }

    /** La intensidad AHORA (la base por lo que le queda de vida): el destello se apaga. */
    public static float intensity(int i) {
        if (LIFE_MAX[i] <= 0.0f) {
            return 0.0f;
        }
        float k = LIFE[i] / LIFE_MAX[i];
        return INTENSITY[i] * (k > 0.0f ? k : 0.0f);
    }
}
