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

    /**
     * [DELTA] 2026-10-19: EL MINIMO (y la escalera) - EL "GRISACEO FEO" QUE REPORTO EL GENERAL.
     *
     * <p><b>EL NUMERO</b>: el radio es el alcance del termino por fragmento y la caida es
     * CUADRATICA (`att = (1 - d/r)^2`): con radio 32, a la mitad del radio (16 bloques) todavia queda
     * el 25 % de la luz, y a 24 bloques el 6 %. Vanilla: una antorcha alcanza ~14 bloques y ahi muere.
     * Con radio 32 el charco de luz tiene ~17 bloques de radio visible => la zona brightly iluminada
     * (donde `k` satura a 1 y el brillo se va al techo 0.98) es ENORME => el suelo se lava a blanco
     * y, como la saturacion se pierde al blanquear, se lee GRIS ("un efecto grisaceo feo", con
     * "circulos cortados" alrededor de las antorchas: el circulo es el borde del charco).
     *
     * <p><b>LO QUE NO SE PODIA HACER</b>: con el piso en 32, el usuario NO PODIA bajar el radio (el
     * slider empieza en el minimo) => el problema no tenia salida desde el menu. Por eso el piso
     * baja a 8 (el valor de antes de que el piso subiera) y la escalera incluye 16.
     */
    public static final int MIN = 8;

    /** Maximo. */
    public static final int MAX = 512;

    /**
     * [DELTA] 2026-10-19: la escalera, de 8 a 512, razon ~sqrt(2) (13 escalones). Antes: 9 escalones
     * de 32 a 512 (el minimo era 32 => sin salida para el usuario).
     */
    public static final int[] STEPS = { 8, 12, 16, 24, 32, 45, 64, 91, 128, 181, 256, 362, 512 };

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
