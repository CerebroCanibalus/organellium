// [DELTA] C2b (2026-10-19) - Module: neoforge
//
// LAS DOS ESCALERAS DE LUZ DE CIELO: dia y noche. Pedido del General (2026-10-19):
//   "la noche debe ser mas oscura y ademas permitir configurar la iluminosidad de la noche y el dia.
//    Para noche pudiendo escoger 'negro puro' como maximo y dia 'sol eterno' como maximo. Con 4 niveles
//    para ambos."
// Idea tomada de Embeddium++ (LGPL): se toma la IDEA, no el codigo.
//
// POR QUE SON UNA SOLA COSA Y NO DOS (esto decide el diseno): dia y noche son las dos mitades del
// MISMO termino -- el de CIELO. En el campo (C2) es el canal A multiplicado por el color del sol; hoy
// en el lightmap 2D es la curva del nivel de cielo multiplicada por el factor de dia. => las dos
// escaleras son dos multiplicadores de la MISMA senal, y se aplican MEZCLADOS por el factor de dia:
//
//     mul = mix(noche, dia, factorDeDia)        // 0 = noche cerrada, 1 = dia pleno
//
// Sin ramas y sin saltos: al atardecer el aporte de cielo pasa de una escalera a la otra de forma
// continua, que es lo que se ve bien. Un corte por "es de dia si el factor > 0.5" haria un escalon
// visible en el amanecer.
//
// ACOPLE DECLARADO (no es un detalle, decide si el mundo es jugable): con la noche en "negro puro" el
// unico aporte que queda son los EMISORES => el peso del nivel de bloque (BLOCK_WEIGHT, hoy 0.35) pasa
// a ser el TECHO de la legibilidad. Si se baja la noche al extremo y el peso de bloque se queda bajo,
// el mundo queda injugable. Las dos perillas se mueven JUNTAS.
package team.visceral.organellium.render.lighting;

public final class SkyLuminosity {

    /**
     * NOCHE. Paso 0 = vanilla (multiplicador 1.0, o sea "como estaba"); paso 3 = <b>negro puro</b>
     * (0.0): el cielo no aporta NADA y solo se ve lo que iluminan los emisores.
     */
    public static final float[] NIGHT = { 1.0f, 0.5f, 0.2f, 0.0f };

    /**
     * DIA. Paso 0 = vanilla; paso 3 = <b>sol eterno</b> (el dia al maximo). No congela la hora: escala
     * la luminosidad del dia, y el factor de dia sigue moviendo la mezcla.
     */
    public static final float[] DAY = { 1.0f, 1.35f, 1.75f, 2.4f };

    private SkyLuminosity() {
    }

    /** Cantidad de escalones (los dos ladders tienen la misma: 4). */
    public static int count() {
        return NIGHT.length;
    }

    public static float night(int index) {
        return NIGHT[clampIndex(index)];
    }

    public static float day(int index) {
        return DAY[clampIndex(index)];
    }

    /**
     * El multiplicador del termino de CIELO para este frame.
     *
     * @param nightIndex escalon de noche (0..3)
     * @param dayIndex   escalon de dia (0..3)
     * @param dayFactor  factor de dia del lightmap (0 = noche cerrada, 1 = dia pleno)
     */
    public static float mix(int nightIndex, int dayIndex, float dayFactor) {
        float n = night(nightIndex);
        float d = day(dayIndex);
        float f = dayFactor < 0.0f ? 0.0f : (dayFactor > 1.0f ? 1.0f : dayFactor);
        return n + (d - n) * f;
    }

    /** Un `organellium-options.json` editado a mano cae en un escalon valido en vez de romper el slider. */
    public static int clampIndex(int index) {
        if (index <= 0) {
            return 0;
        }
        return Math.min(index, count() - 1);
    }

    /** Clave de traduccion del paso, para la etiqueta del slider. */
    public static String labelKey(String ladder, int index) {
        return "organellium.options." + ladder + ".value." + clampIndex(index);
    }
}
