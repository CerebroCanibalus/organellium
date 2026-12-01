// [DELTA] L3 (2026-10-19): POLITICA de seleccion de fuentes. Ver docs/plans/luz-fases.md.
//
// EL PROBLEMA QUE RESUELVE: las K ranuras (K=8) se llenaban con "las 8 fuentes MAS CERCANAS". Eso usa
// mal el recurso: una antorcha a 3 bloques DETRAS de una pared ocupa una ranura y no se ve, mientras
// una a 20 bloques AL FRENTE se queda afuera. El criterio correcto es un SCORE que mida lo que la
// fuente va a aportar a la PANTALLA.
//
// SCORE = intensidad x visibilidad x falloff
//   - intensidad: lo que emite (emit/15 x gain), calculado por el llamador.
//   - visibilidad: la direccion camara->fuente contra el vector de vista. Es un CONO generoso (culla
//     solo lo que esta claramente DETRAS), no el frustum real: el frustum exacto es un refinamiento
//     pendiente, y este test es un SUPERCONJUNTO conservador de el (nunca culla algo visible).
//   - falloff: la MISMA forma que usa el shader `(1 - d/radio)^2`. Tiene que ser la misma: si el score
//     usara otra, se elegirian fuentes que el shader despues aporta casi nada.
//
// ⊘ordena todo: mantiene los K mejores por insercion (K=8 => trivial). Ordenar 32 candidatos por frame
// seria trabajo tirado.
package team.visceral.organellium.render.lighting;

/**
 * Selecciona las {@code K} fuentes que ocupan las ranuras del UBO.
 *
 * <p>Estado estatico reusado, sin allocaciones por frame. Un frame = {@link #reset()} seguido de N
 * {@link #offer} y un {@link #topK}.
 */
public final class DynLightCandidates {

    /** Tope de candidatos considerados por frame. K x 4: sobra para elegir los K mejores. */
    /**
     * [DELTA] LUMINA 2.0 P10 (2026-11-18): EL POOL DE CANDIDATOS SUBE A 64 (era 32).
     *
     * <p>Es el paso PREVIO al top-K: si el pool solo guarda 32, pedir 64 fuentes no sirve de nada
     * porque ya se han tirado 32 antes de puntuar. Va atado a {@code DynLightSplatSources.MAX} (hay
     * un test que lo exige): el pool no puede ser MENOR que las ranuras que se van a llenar.</p>
     */
    public static final int MAX_CANDIDATES = 64;

    private static final float[] X = new float[MAX_CANDIDATES];
    private static final float[] Y = new float[MAX_CANDIDATES];
    private static final float[] Z = new float[MAX_CANDIDATES];
    private static final float[] INTENSITY = new float[MAX_CANDIDATES];
    // [DELTA] L3: el COLOR viaja con el candidato. Motivo medido: el color sale de promediar la
    // textura del bloque (`EmitterColor`), y despues de elegido el candidato ya no se puede recuperar
    // -- el arreglo solo guarda posiciones. Guardarlo aca evita re-consultar el block state.
    private static final float[] R = new float[MAX_CANDIDATES];
    private static final float[] G = new float[MAX_CANDIDATES];
    private static final float[] B = new float[MAX_CANDIDATES];
    private static final float[] SCORE = new float[MAX_CANDIDATES];
    private static int count;

    /** Cos del semi-angulo del cono de visibilidad. -0.35 ~= 110 grados: culla lo de atras, nada mas. */
    private static final float VIS_COS = -0.35f;

    private DynLightCandidates() {
    }

    public static void reset() {
        count = 0;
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

    public static float intensity(int i) {
        return INTENSITY[i];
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

    public static float score(int i) {
        return SCORE[i];
    }

    /**
     * Ofrece una fuente candidata. Se descarta si esta fuera del radio o detras de la camara.
     *
     * @param intensity brillo ya resuelto por el llamador ({@code emit/15 * gain})
     * @param radius    radio de la luz (el mismo que el shader)
     * @param lookX     vector de vista normalizado (hacia donde mira la camara)
     */
    public static void offer(double srcX, double srcY, double srcZ, float intensity,
                             float colR, float colG, float colB,
                             float radius, double camX, double camY, double camZ,
                             float lookX, float lookY, float lookZ) {
        if (count >= MAX_CANDIDATES || intensity <= 0.0f || radius <= 0.0f) {
            return;
        }
        double dx = srcX - camX;
        double dy = srcY - camY;
        double dz = srcZ - camZ;
        double d2 = dx * dx + dy * dy + dz * dz;
        double r2 = (double) radius * radius;
        if (d2 >= r2) {
            return; // fuera de alcance: el shader le daria cero
        }
        float d = (float) Math.sqrt(d2);

        // visibilidad: cono. Con d ~ 0 (fuente pegada a la camara) la direccion no esta definida =>
        // se considera VISIBLE (es el caso de la antorcha en la mano, que nunca hay que cullar).
        float vis = 1.0f;
        if (d > 0.001f) {
            float inv = 1.0f / d;
            float dot = (float) (dx * inv) * lookX + (float) (dy * inv) * lookY + (float) (dz * inv) * lookZ;
            vis = (dot - VIS_COS) / (1.0f - VIS_COS);
            if (vis <= 0.0f) {
                return; // atras de la camara
            }
        }

        // falloff: MISMA forma que el shader (1 - d/radio)^2. El shader la eleva a la 4a potencia para
        // concentrar; para ORDENAR la 2a alcanza (el orden relativo no cambia).
        float t = 1.0f - d / radius;
        float falloff = t * t;

        X[count] = (float) (srcX - camX);
        Y[count] = (float) (srcY - camY);
        Z[count] = (float) (srcZ - camZ);
        INTENSITY[count] = intensity;
        R[count] = colR;
        G[count] = colG;
        B[count] = colB;
        SCORE[count] = intensity * vis * falloff;
        count++;
    }

    /**
     * Escribe en {@code out} los indices de los {@code k} mejores, de MAYOR a menor score.
     *
     * @return cuantos escribio (min(k, count))
     */
    public static int topK(int k, int[] out) {
        int n = Math.min(k, count);
        int written = 0;
        int chosen = 0;
        // [DELTA] L3: el marcado de "ya elegido" es un BITMASK, no mutar el score. La version anterior
        // negaba el score para excluirlo y eso rompia la telemetria: el candidato descartado quedaba
        // con un valor basura y no se podia reportar "N candidatos, K elegidos". (u_u)
        for (int slot = 0; slot < n; slot++) {
            int best = -1;
            float bestScore = -1.0f;
            for (int i = 0; i < count; i++) {
                if ((chosen & (1 << i)) != 0) {
                    continue;
                }
                if (best == -1 || SCORE[i] > bestScore) {
                    best = i;
                    bestScore = SCORE[i];
                }
            }
            if (best == -1) {
                break;
            }
            out[written++] = best;
            chosen |= 1 << best;
        }
        return written;
    }
}
