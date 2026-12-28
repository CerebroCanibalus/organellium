// [DELTA] MATE (2026-12-19) - Module: neoforge
//
// MATE: la matematica caliente del juego, con nuestras propias piezas y puertas de exactitud.
//
// QUE TOMA DE LA REFERENCIA (Super Fast Math / Fast Math, idea): reemplazar operaciones que se
// llaman millones de veces por frame (interpolaciones, clamp, trigonometria) por variantes mas
// baratas. QUE HACE MATE, DISTINTO:
//   - La tabla de seno/coseno de 65536 ya existe en `Mth` de vanilla 1.21.1 (SIN[]), ahi no hay
//     nada que ganar; MATE NO la duplica ni la degrada (paridad exacta con vanilla).
//   - `BlockPos.asLong/getX/getY/getZ` de vanilla 1.21.1 YA son el empaquetado de bits que la
//     referencia propone; no se reescribe (cero riesgo, cero ganancia).
//   - Lo que SI paga: `Mth.lerp`/`clampedLerp` con `Math.fma` (Java 21: una sola redondeada e
//     instruccion FMA cuando la CPU la tiene; el redondeo cambia <= 1 ulp) y `Mth.clamp` con la
//     MISMA formula de vanilla. OJO ORDEN: `Mth.clampedLerp(start, end, delta)`, el delta va
//     TERCERO; invertirlo rompio `Mth.clampedMap` y el worldgen (DualNoiseProvider, 2026-12-20). (o_-)
//
// `Math.fma` es exacto (redondeo unico) y determinista en toda JVM; no cambia la logica del
// juego mas alla del ultimo bit de una interpolacion. Kill-switch: `organellium.mate=false`.
//
// ASCII puro. (o_-)
package team.visceral.organellium.glue.mate;

import team.visceral.organellium.glue.config.OrganelliumFlags;

/**
 * [DELTA] MATE (2026-12-19) Variantes FMA de las interpolaciones y clamp con ramas. (o_-)
 */
public final class Matematicas {

    /** Kill-switch (default ON): false = `Mth` vanilla exacto (mixins fuera). (o_-) */
    public static final String CLAVE = "organellium.mate";

    private static final boolean ACTIVO = OrganelliumFlags.getBoolean(CLAVE, true);

    private Matematicas() {
    }

    /** El modulo esta encendido? (o_-) */
    public static boolean activo() {
        return ACTIVO;
    }

    /** `start + delta * (end - start)` con una sola redondeada (FMA). (o_-) */
    public static float lerp(float delta, float start, float end) {
        return Math.fma(delta, end - start, start);
    }

    /** Igual en doble. (o_-) */
    public static double lerp(double delta, double start, double end) {
        return Math.fma(delta, end - start, start);
    }

    /**
     * Interpolacion con extremos duros (misma semantica que `Mth.clampedLerp`).
     * OJO ORDEN: `Mth.clampedLerp(start, end, delta)` pone el delta TERCERO (verificado en
     * vanilla 1.21.1: `if (delta < 0) return start; if (delta > 1) return end; lerp(delta, start, end)`). (o_-)
     */
    public static float clampedLerp(float start, float end, float delta) {
        if (delta < 0.0F) {
            return start;
        }
        if (delta > 1.0F) {
            return end;
        }
        return Math.fma(delta, end - start, start);
    }

    /** Igual en doble. OJO ORDEN (start, end, delta). (o_-) */
    public static double clampedLerp(double start, double end, double delta) {
        if (delta < 0.0D) {
            return start;
        }
        if (delta > 1.0D) {
            return end;
        }
        return Math.fma(delta, end - start, start);
    }

    /**
     * Misma formula EXACTA que `Mth.clamp` (incluye NaN, -0.0 y limites invertidos). (o_-)
     */
    public static int clamp(int value, int min, int max) {
        return Math.min(Math.max(value, min), max);
    }

    /** Igual en long. (o_-) */
    public static long clamp(long value, long min, long max) {
        return Math.min(Math.max(value, min), max);
    }

    /** Igual en float: `value < min ? min : Math.min(value, max)`. (o_-) */
    public static float clamp(float value, float min, float max) {
        return value < min ? min : Math.min(value, max);
    }

    /** Igual en double. (o_-) */
    public static double clamp(double value, double min, double max) {
        return value < min ? min : Math.min(value, max);
    }
}
