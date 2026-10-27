// [DELTA] Organellium (2026-10-18) - Module: worldgen/sharednoise
//
// CLASIFICADOR DE PUREZA de un arbol de densidad. ORIGEN: FastChunkGen (Misanthropy) / C2ME (ishland),
// MIT. Esta es la parte que decide QUE SE PUEDE COMPARTIR entre chunks, o sea la unica con riesgo real.
//
// LA PREGUNTA QUE RESPONDE: dado un nodo del arbol, su valor depende de la POSICION, o de algo que se
// mueve mientras se genera un chunk? Se clasifica en 4 niveles:
//
//   IMPURE (0) - depende de estado que avanza (un interpolador, o un cache que keyea en los contadores)
//   PURE   (1) - depende solo de la posicion (ruido, spline, gradiente)
//   FREE   (2) - ni siquiera depende de la posicion en la practica (un shift constante)
//   CONST  (3) - constante
//
// Y el COMBINADOR es `Math.min`: el nivel de un nodo es el PEOR de sus hijos. O sea: ante la duda, un
// nodo hereda la impureza de lo que tiene adentro. **El default es IMPURE** => si no sabemos leer algo,
// no se comparte NADA de ese chunk. Esa asimetria es el corazon del asunto: un salteo de menos es un
// salteo de menos; compartir algo que se mueve corrompe el terreno en silencio.
//
// ⊕ LA SUTILEZA QUE HACE FALTA ENTENDER (por que no alcanza "clasificar el arbol"): los modos.
//   - SLICE:   lo que se le pregunta a los interpoladores (su slice se puede copiar?)
//   - OUTSIDE: el router y los cellCaches (lo que NO vive dentro de los interpoladores)
//   - POINT:   la densidad inicial, para el cache de niveles de superficie
// Un `CacheOnce` es TRANSPARENTE en valor (cachea, no cambia el resultado) => se clasifica por su
// interior. PERO la copia de una slice DEJA Rastro en el contador si ese cache es COMPARTIDO entre
// adentro y afuera => `sliceIsolated` rechaza exactamente ese caso. Sin ese chequeo, dos chunks
// compartirian el valor de una celda que el otro todavia no calculo.
//
// DIFERENCIA CON EL ORIGINAL: ellos leen los records por REFLEXION (`CellBounds.COMPONENTS`) porque los
// tipos son package-private en 1.20.1. Aca van `instanceof` directos + los accessors de record, que en
// 1.21.1 son publicos por AT (o de fabrica). Jerarquia del proyecto: AT > evento > mixin > reflexion.
package team.visceral.organellium.worldgen.sharednoise;

import net.minecraft.core.Holder;
import net.minecraft.util.CubicSpline;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import team.visceral.organellium.worldgen.cellbounds.ICacheAllInCell;
import team.visceral.organellium.worldgen.cellbounds.ICacheOnce;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

public final class NoisePurity {

    /** Niveles, ordenados de PEOR a mejor (`Math.min` = quedarse con el peor). */
    public static final int IMPURE = 0;
    public static final int PURE = 1;
    public static final int FREE = 2;
    public static final int CONST = 3;

    /** Modos: desde donde se mira el nodo. */
    public static final int SLICE = 0;
    public static final int POINT = 1;
    public static final int OUTSIDE = 2;

    private static final int MAX_DEPTH = 128;

    /** Prefijo de las clases internas de `NoiseChunk` (package-private: se despachan por nombre). */
    private static final String NOISE_CHUNK_PREFIX = "net.minecraft.world.level.levelgen.NoiseChunk$";

    private NoisePurity() {
    }

    /**
     * Clasifica un nodo. `cacheOnces` acumula los `CacheOnce` vistos en este modo (menos los CONST):
     * `sliceIsolated` compara esas dos colecciones y rechaza el sharing si se solapan.
     */
    public static int kind(Object node, int mode, Set<Object> cacheOnces, Map<Object, Integer> memo, int depth) {
        if (node == null || depth > MAX_DEPTH) {
            return IMPURE;
        }
        final Integer known = memo.get(node);
        if (known != null) {
            return known;
        }
        int result;
        try {
            result = kind0(node, mode, cacheOnces, memo, depth);
        } catch (RuntimeException e) {
            // Cualquier sorpresa => no compartir. Es el lado seguro.
            result = IMPURE;
        }
        memo.put(node, result);
        return result;
    }

    private static int kind0(Object node, int mode, Set<Object> cacheOnces, Map<Object, Integer> memo, int depth) {
        // ---- nodos internos de NoiseChunk (los caches y los interpoladores) ----
        // Se despacha por NOMBRE porque esas clases son package-private: no se pueden nombrar desde
        // otro paquete. Se lee su interior por `MarkerOrMarked.wrapped()`, que si es publico (AT).
        //
        // ⊕ ESTE BLOQUE ERA EL BUG QUE MATA LA FEATURE: la primera version devolvia IMPURE para todo lo
        // que no fuera interpolador o CacheAllInCell/CacheOnce, y `FlatCache`/`Cache2D` caian ahi. Pero
        // el modo OUTSIDE recorre EL ROUTER, que contiene Cache2D => el veredicto era IMPURE SIEMPRE y
        // el gate rechazaba todos los mundos (medido: `ok=0 no=3`, cero columnas compartidas).
        final String name = node.getClass().getName();
        if (name.startsWith(NOISE_CHUNK_PREFIX)) {
            final String type = name.substring(NOISE_CHUNK_PREFIX.length());
            if (!(node instanceof DensityFunctions.MarkerOrMarked marked)) {
                return IMPURE;
            }
            if (mode == OUTSIDE && "NoiseInterpolator".equals(type)) {
                return FREE; // fuera de los interpoladores no aporta estado
            }
            final int inner = kind(marked.wrapped(), mode, cacheOnces, memo, depth + 1);
            switch (type) {
                case "NoiseInterpolator", "CacheAllInCell":
                    // Llevan su valor por contadores: copiar una slice no los cubre.
                    return mode == SLICE ? IMPURE : inner;
                case "CacheOnce":
                    // TRANSPARENTE en valor, pero deja rastro en el contador => se registra para el
                    // chequeo de solapamiento de `sliceIsolated`.
                    if (mode != POINT && inner != CONST) {
                        cacheOnces.add(node);
                    }
                    return inner;
                case "FlatCache", "Cache2D":
                    // Regla del original: en OUTSIDE se atraviesan; en SLICE solo si su interior no
                    // depende del avance (>= FREE).
                    return (mode == OUTSIDE || inner >= FREE) ? inner : IMPURE;
                default:
                    return IMPURE;
            }
        }

        if (node instanceof BlendedNoise) {
            return PURE;
        }
        // El beardifier viene ANTES de los wrappers del chunk y CAMBIA por chunk, mientras que el veredicto
        // se cachea por RandomState => jamas se comparte si esta en juego.
        if (mode == OUTSIDE && node instanceof DensityFunctions.BeardifierOrMarker) {
            return PURE;
        }

        // ---- records de DensityFunctions (publicos por AT o de fabrica) ----
        if (node instanceof DensityFunctions.Constant) {
            return CONST;
        }
        if (node instanceof DensityFunctions.BlendAlpha || node instanceof DensityFunctions.BlendOffset) {
            return CONST;
        }
        if (node instanceof DensityFunctions.ShiftA || node instanceof DensityFunctions.ShiftB) {
            return FREE;
        }
        if (node instanceof DensityFunctions.YClampedGradient || node instanceof DensityFunctions.Shift) {
            return PURE;
        }
        if (node instanceof DensityFunctions.Noise noise) {
            // Ruido con escala Y 0 => su valor no aporta a la interpolacion vertical => FREE.
            return noise.yScale() == 0.0D ? FREE : PURE;
        }
        if (node instanceof DensityFunctions.ShiftedNoise shifted) {
            final int s = Math.min(
                    Math.min(kind(shifted.shiftX(), mode, cacheOnces, memo, depth + 1),
                            kind(shifted.shiftY(), mode, cacheOnces, memo, depth + 1)),
                    Math.min(kind(shifted.shiftZ(), mode, cacheOnces, memo, depth + 1),
                            shifted.yScale() == 0.0D ? FREE : PURE));
            return s;
        }
        if (node instanceof DensityFunctions.WeirdScaledSampler sampler) {
            return Math.min(kind(sampler.input(), mode, cacheOnces, memo, depth + 1), PURE);
        }
        if (node instanceof DensityFunctions.Ap2 ap2) {
            return Math.min(kind(ap2.argument1(), mode, cacheOnces, memo, depth + 1),
                    kind(ap2.argument2(), mode, cacheOnces, memo, depth + 1));
        }
        if (node instanceof DensityFunctions.MulOrAdd mul) {
            return kind(mul.input(), mode, cacheOnces, memo, depth + 1);
        }
        if (node instanceof DensityFunctions.Mapped mapped) {
            return kind(mapped.input(), mode, cacheOnces, memo, depth + 1);
        }
        if (node instanceof DensityFunctions.Clamp clamp) {
            return kind(clamp.input(), mode, cacheOnces, memo, depth + 1);
        }
        if (node instanceof DensityFunctions.BlendDensity blend) {
            return kind(blend.input(), mode, cacheOnces, memo, depth + 1);
        }
        if (node instanceof DensityFunctions.RangeChoice choice) {
            return Math.min(kind(choice.input(), mode, cacheOnces, memo, depth + 1),
                    Math.min(kind(choice.whenInRange(), mode, cacheOnces, memo, depth + 1),
                            kind(choice.whenOutOfRange(), mode, cacheOnces, memo, depth + 1)));
        }
        if (node instanceof DensityFunctions.HolderHolder holder) {
            return kind(holder.function().value(), mode, cacheOnces, memo, depth + 1);
        }
        if (node instanceof DensityFunctions.Spline spline) {
            return spline(spline.spline(), mode, cacheOnces, memo, depth + 1);
        }
        // Cualquier otra cosa (incluido lo de otros mods): no se comparte.
        return IMPURE;
    }

    private static int spline(CubicSpline<?, ?> spline, int mode, Set<Object> cacheOnces,
                              Map<Object, Integer> memo, int depth) {
        if (depth > MAX_DEPTH) {
            return IMPURE;
        }
        if (spline instanceof CubicSpline.Constant<?, ?>) {
            return CONST;
        }
        if (!(spline instanceof CubicSpline.Multipoint<?, ?> multipoint)
                || !(multipoint.coordinate() instanceof DensityFunctions.Spline.Coordinate coordinate)) {
            return IMPURE;
        }
        int result = kind(coordinate.function().value(), mode, cacheOnces, memo, depth + 1);
        for (CubicSpline<?, ?> value : multipoint.values()) {
            result = Math.min(result, spline(value, mode, cacheOnces, memo, depth + 1));
        }
        return result;
    }

    /**
     * EL CHEQUEO DE SONIDO: se puede compartir la slice de este chunk?
     *
     * <p>Dos condiciones: (a) cada interpolador, mirado en modo SLICE, es clasificable (no IMPURE), y
     * (b) NINGUN `CacheOnce` es comun entre "adentro" (los interpoladores) y "afuera" (el router y los
     * cellCaches). Lo segundo es lo que evita copiarle a un chunk el valor de una celda que el otro
     * todavia no calculo.
     */
    public static boolean sliceIsolated(java.util.List<NoiseChunk.NoiseInterpolator> interpolators,
                                        DensityFunction... outside) {
        final Set<Object> insideCaches = Collections.newSetFromMap(new IdentityHashMap<>());
        final Map<Object, Integer> insideMemo = new IdentityHashMap<>();
        for (NoiseChunk.NoiseInterpolator interpolator : interpolators) {
            if (kind(interpolator.wrapped(), SLICE, insideCaches, insideMemo, 0) == IMPURE) {
                return false;
            }
        }
        final Set<Object> outsideCaches = Collections.newSetFromMap(new IdentityHashMap<>());
        final Map<Object, Integer> outsideMemo = new IdentityHashMap<>();
        for (DensityFunction node : outside) {
            if (kind(node, OUTSIDE, outsideCaches, outsideMemo, 0) == IMPURE) {
                return false;
            }
        }
        for (Object cache : insideCaches) {
            if (outsideCaches.contains(cache)) {
                return false; // compartido entre adentro y afuera => el contador se contamina
            }
        }
        return true;
    }

    /** La densidad inicial, mirada en modo POINT: sirve para compartir los niveles de superficie. */
    public static boolean levelsShareable(DensityFunction initialDensity) {
        final Set<Object> caches = Collections.newSetFromMap(new IdentityHashMap<>());
        return kind(initialDensity, POINT, caches, new IdentityHashMap<>(), 0) != IMPURE;
    }
}
