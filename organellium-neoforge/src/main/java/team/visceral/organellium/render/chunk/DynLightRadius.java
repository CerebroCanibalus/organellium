// [DELTA] L2-Vulkan (2026-10-19) - Module: neoforge
//
// ESCALERA DEL RADIO de la luz dinamica/coloreada. Es una perilla de JUGADOR (vive en el menu de
// opciones y en `organellium-options.json`), NO un system property de test.
//
// Mapeo elegido: 9 ESCALONES GEOMETRICOS de razon ~sqrt(2)
//   32, 45, 64, 91, 128, 181, 256, 362, 512
// Por que geometrica y no "32 + 480 * t^2": (a) los valores son legibles y estables en el JSON;
// (b) cada escalon duplica el AREA iluminada de forma pareja (el radio crece ~1.41x => el area ~2x),
// que es exactamente la razon por la que el General pidio un mapeo NO lineal (un slider lineal haria
// que el 80% del recorrido quede en radios enormes, donde no se distingue nada); (c) se implementa
// con el `SliderControl` YA PROBADO: la posicion del thumb ES el indice del escalon (0..8) y un
// `ControlValueFormatter` traduce indice -> radio para la etiqueta. Cero codigo de UI nuevo.
//
// El radio es el alcance del termino por fragmento (`att = 1 - d/radio`, con `att *= att`): radio
// 512 es ~4000x el area de 8, asi que el falloff tiene que seguir siendo cuadratico (lo es) y NO se
// agrega trabajo por fragmento por subir el radio. (o^_^o)
package team.visceral.organellium.render.chunk;

public final class DynLightRadius {

    /** Minimo (default). Antes el radio era 8 fijo; el piso sube a 32. */
    public static final int MIN = 32;

    /** Maximo. */
    public static final int MAX = 512;

    /** Los 9 escalones, razon ~sqrt(2). Indice 0 = MIN (default), ultimo = MAX. */
    public static final int[] STEPS = { 32, 45, 64, 91, 128, 181, 256, 362, 512 };

    private DynLightRadius() {
    }

    /** Cantidad de escalones (el slider recorre los indices 0 .. count()-1). */
    public static int count() {
        return STEPS.length;
    }

    /** Radio del escalon `index` (con clamp: un indice fuera de rango cae en un extremo valido). */
    public static int step(int index) {
        if (index <= 0) {
            return STEPS[0];
        }
        if (index >= STEPS.length) {
            return STEPS[STEPS.length - 1];
        }
        return STEPS[index];
    }

    /**
     * Indice del escalon mas cercano a un radio arbitrario. Un `organellium-options.json` editado a
     * mano (p. ej. 100) cae en el escalon mas proximo (91) en vez de romper el slider.
     */
    public static int indexOf(int radius) {
        int best = 0;
        int bestDelta = Integer.MAX_VALUE;
        for (int i = 0; i < STEPS.length; i++) {
            int delta = Math.abs(STEPS[i] - radius);
            if (delta < bestDelta) {
                bestDelta = delta;
                best = i;
            }
        }
        return best;
    }

    /** Normaliza un radio arbitrario al escalon valido mas cercano (siempre dentro de [MIN, MAX]). */
    public static int snap(int radius) {
        return step(indexOf(radius));
    }
}
