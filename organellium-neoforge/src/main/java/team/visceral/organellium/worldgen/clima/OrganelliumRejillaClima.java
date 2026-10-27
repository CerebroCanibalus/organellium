// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.worldgen.clima;

import java.util.ArrayList;
import java.util.List;

/**
 * [DELTA] (2026-10-26) ADR-0018 S2-M1: la REPLICA DE LA SELECCION DE BIOMA por clima.
 *
 * <p>Verdad de codigo leida en {@code Climate} (build/_extract): la seleccion de vanilla es
 * {@code ParameterList.findValue(TargetPoint)} - un RTree con metrica
 * {@code fitness = sum(square(distance(param, q))) + square(offset)} sobre 6 parametros
 * CUANTIZADOS como enteros ({@code (long)(float*10000.0f)}), y el propio vanilla ofrece el
 * oraculo {@code findValueBruteForce}: barrido de las hojas en ORDEN DE INSERCION, primer
 * minimo estricto ({@code j < i}). El arbol es SOLO una implementacion rapida del mismo
 * contrato (y ademas trae la dependencia secuencial del `lastResult`, que un kernel no puede
 * reproducir y no debe).
 *
 * <p>Esta clase es la fuente de verdad del MOTOR GPU: tabla aplanada (mins/maxs por dimension
 * y hoja + castigo de offset precalculado) + scan exacto de primer-minimo. La paridad contra
 * {@code findValueBruteForce} es EXACTA por construccion (mismo orden, mismo empates); la
 * diferencia contra el arbol de vanilla solo puede ocurrir en EMPATES y queda medida en
 * {@code BiomeGridParityTest} (diagnostico L11, no criterio: el motor consume SU rejilla).
 *
 * <p>Los arrays son upload-ready para el kernel CL (M2): `long` en el host por fidelidad con
 * el cuantizador de vanilla; en CL caben como `int` (|q| <= ~40000, suma de cuadrados
 * <= ~9,6e9 -> el kernel debe usar `long` para la suma: 6*(40000^2) desborda int). TODO (M2):
 * subir mins/maxs/penOffset a global memory y replicar `mejorIndice` en CL sin tocar el orden.
 * (mu_mu)
 */
public final class OrganelliumRejillaClima<T> {

    /** Orden de dimensiones IDENTICO al de vanilla: t,h,c,e,d,w. */
    public static final int DIMENSIONES = 6;

    /** [min, max] por (hoja, dimension): plano, fila-major por dimension. */
    public final long[] mins;
    public final long[] maxs;
    /** square(offset) por hoja: el termino 7 de fitness, constante por hoja (precalculado). */
    public final long[] penOffset;
    /** El payload por hoja, en el orden de insercion de vanilla (el que fija el tie-break). */
    public final List<T> valores;

    private OrganelliumRejillaClima(long[] mins, long[] maxs, long[] penOffset, List<T> valores) {
        this.mins = mins;
        this.maxs = maxs;
        this.penOffset = penOffset;
        this.valores = valores;
    }

    /** El cuantizador de vanilla, clonado exacto: (long)(float*10000.0f) - NO un round. */
    public static long cuantizar(float v) {
        return (long) (v * 10000.0f);
    }

    /**
     * Construye la tabla desde el ParameterList del mundo (una vez por vida del mundo).
     * `lista.values()` es la lista del datapack en su orden de insercion: ES el contrato del
     * tie-break, no un detalle - ⊘ reordenar jamas (y ⊘ usar el RTree como fuente: introduce
     * el seed secuencial del `lastResult` que un kernel no puede tener).
     */
    public static <T> OrganelliumRejillaClima<T> desde(
            net.minecraft.world.level.biome.Climate.ParameterList<T> lista) {
        var pares = lista.values();
        int n = pares.size();
        long[] mins = new long[n * DIMENSIONES];
        long[] maxs = new long[n * DIMENSIONES];
        long[] pen = new long[n];
        List<T> valores = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            var par = pares.get(i);
            var pp = par.getFirst();
            mins[i * DIMENSIONES + 0] = pp.temperature().min();
            mins[i * DIMENSIONES + 1] = pp.humidity().min();
            mins[i * DIMENSIONES + 2] = pp.continentalness().min();
            mins[i * DIMENSIONES + 3] = pp.erosion().min();
            mins[i * DIMENSIONES + 4] = pp.depth().min();
            mins[i * DIMENSIONES + 5] = pp.weirdness().min();
            maxs[i * DIMENSIONES + 0] = pp.temperature().max();
            maxs[i * DIMENSIONES + 1] = pp.humidity().max();
            maxs[i * DIMENSIONES + 2] = pp.continentalness().max();
            maxs[i * DIMENSIONES + 3] = pp.erosion().max();
            maxs[i * DIMENSIONES + 4] = pp.depth().max();
            maxs[i * DIMENSIONES + 5] = pp.weirdness().max();
            pen[i] = pp.offset() * pp.offset();
            valores.add(par.getSecond());
        }
        return new OrganelliumRejillaClima<>(mins, maxs, pen, valores);
    }

    /** La distancia de un intervalo al punto, clon exacto de `Climate$Parameter.distance`. */
    public static long distancia(long min, long max, long q) {
        long i = q - max;
        long j = min - q;
        return i > 0L ? i : Math.max(j, 0L);
    }

    /**
     * El scan: fitness por hoja (6 distancias^2 + offset^2), primer minimo ESTRICTO en orden de
     * insercion - la semantica de `findValueBruteForce`, linea a linea (comparacion `j < i` que
     * conserva el primer minimo). Devuelve el indice de hoja.
     */
    public int mejorIndice(long t, long h, long c, long e, long d, long w) {
        int n = valores.size();
        int mejor = 0;
        long mejorF = -1L; // calculado en la primera hoja (evita duplicar la formula)
        for (int i = 0; i < n; i++) {
            int b = i * DIMENSIONES;
            long dt = distancia(mins[b], maxs[b], t);
            long dh = distancia(mins[b + 1], maxs[b + 1], h);
            long dc = distancia(mins[b + 2], maxs[b + 2], c);
            long de = distancia(mins[b + 3], maxs[b + 3], e);
            long dd = distancia(mins[b + 4], maxs[b + 4], d);
            long dw = distancia(mins[b + 5], maxs[b + 5], w);
            long f = dt * dt + dh * dh + dc * dc + de * de + dd * dd + dw * dw + penOffset[i];
            if (i == 0 || f < mejorF) {
                mejorF = f;
                mejor = i;
            }
        }
        return mejor;
    }

    /** El scan con los 6 float YA cuantizados por el llamador (los splines dan float). */
    public int mejorIndice(float t, float h, float c, float e, float d, float w) {
        return mejorIndice(cuantizar(t), cuantizar(h), cuantizar(c), cuantizar(e),
                cuantizar(d), cuantizar(w));
    }

    /** El payload elegido (comodidad para el camino CPU de paridad/refs). */
    public T mejor(float t, float h, float c, float e, float d, float w) {
        return valores.get(mejorIndice(t, h, c, e, d, w));
    }

    /** El fitness de una hoja para el punto: el mismo numero que reporta vanilla (diagnostico). */
    public long fitness(int hoja, long[] q) {
        int b = hoja * DIMENSIONES;
        long f = penOffset[hoja];
        for (int k = 0; k < DIMENSIONES; k++) {
            long dd = distancia(mins[b + k], maxs[b + k], q[k]);
            f += dd * dd;
        }
        return f;
    }

    public int hojas() {
        return valores.size();
    }

    // ---- vistas int[] para el upload del kernel (OrganelliumGpuBiomas) ----
    // El kernel trabaja con distancias long y estos valores caben en int32 SOLO si las
    // coordenadas cuantizadas estan en ±20000 (el codec de vanilla acota los parametros a
    // [-2,2]: ExtraCodecs.intervalCodec(Codec.floatRange(-2,2))). Se COMPRUEBA aqui y se
    // lanza: un datapack fuera de cota cae al camino CPU (el llamador captura), ⊘ valores
    // envueltos en silencio. (mu_mu)

    /** mins aplana dos en int32 (orden dim-major por hoja: hoja*6 + dim). */
    public int[] minsInt() {
        return aInt(mins, "mins");
    }

    public int[] maxsInt() {
        return aInt(maxs, "maxs");
    }

    /** square(offset) por hoja: offset cuantizado <= 10000 -> pen <= 1e8, cabe en int. */
    public int[] penInt() {
        int[] out = new int[penOffset.length];
        for (int i = 0; i < out.length; i++) {
            long v = penOffset[i];
            if (v < 0 || v > Integer.MAX_VALUE) {
                throw new IllegalStateException("pen desborda int32 (offset?) en hoja " + i);
            }
            out[i] = (int) v;
        }
        return out;
    }

    private static int[] aInt(long[] src, String que) {
        int[] out = new int[src.length];
        for (int i = 0; i < src.length; i++) {
            long v = src[i];
            if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
                throw new IllegalStateException(que + " desborda int32 en " + i + " (" + v + ")");
            }
            out[i] = (int) v;
        }
        return out;
    }
}
