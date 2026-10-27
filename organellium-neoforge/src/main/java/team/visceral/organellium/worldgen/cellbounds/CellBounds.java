// [DELTA] Organellium (2026-10-18) - Module: worldgen/cellbounds
//
// ORIGEN: FastChunkGen (Misanthropy) / C2ME (ishland) - MIT. Ver docs/audit/fastchunkgen-study-2026-10-18.md
// y docs/plans/cellbounds-1.21.1.md.
//
// QUE ES: un ARBOL DE ARITMETICA DE INTERVALOS sobre la funcion de densidad. Cada nodo sabe acotar
// `[lo, hi]` de su subarbol para la celda que se le pide. Con eso se PRUEBA que una celda entera es
// uniforme (todo aire o todo solido) y se evita EVALUARLA. No acelera el dispatch: no lo ejecuta.
// Ataca `selectCellYZ` = 22,0% del fill (el `for (CacheAllInCell c : cellCaches) c.noiseFiller.fillArray(...)`).
//
// DIFERENCIA CON EL ORIGINAL (importante): FastChunkGen lee los componentes de los records
// `DensityFunctions$*` por REFLEXION porque esos tipos son PACKAGE-PRIVATE en 1.20.1 y no le quedaba
// otra. En 1.21.1 nuestro `accesstransformer.cfg` YA los tiene publicos (los puso el compilador DF->CL),
// asi que aca se usa `instanceof` DIRECTO + los accessor de record. Jerarquia del proyecto:
// AT > evento > mixin > reflexion (^o^)
//
// CONSERVADOR POR DISENO: todo lo que no se puede acotar con CERTEZA devuelve `unknown()` = `[-inf,+inf]`
// => el arbol padre tampoco puede probar nada => NO se saltea. Un salteo de menos es un salteo de menos;
// un salteo de mas es terreno corrupto. Esa asimetria manda todas las decisiones de este archivo.
//
// ⊘ USAR `[lo,hi]` PARA DECIDIR SIN LA PRUEBA DEL ACUIFERO: densidad NEGATIVA = aire *por densidad*,
// pero el acuifero puede meter AGUA ahi (bajo el nivel freatico). Por eso el modo AIR exige ademas
// `allHighAir` (ver docs/plans/cellbounds-1.21.1.md, Fase A).
package team.visceral.organellium.worldgen.cellbounds;

import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;

/**
 * Arbol de cotas. {@link #compile} devuelve null si el arbol entero es desconocido: ahi no hay nada
 * que probar y el llamador debe desistir (no es un fallo, es el caso seguro).
 */
public final class CellBounds {

    public static final int NORMAL = 0, AIR = 1, SOLID = 2;

    /**
     * Margen de seguridad de las cotas. Una celda se saltea solo si queda ESTRICTAMENTE fuera de
     * [-MARGIN, MARGIN]. No es 0 a proposito: las cotas son aritmetica de intervalos y el margen
     * absorbe el redondeo de las operaciones acumuladas.
     */
    public static final double MARGIN = 1.0E-6D;

    private CellBounds() {
    }

    /** Nodo base: acota `[lo, hi]` al evaluarse para una celda. */
    public abstract static class Node {
        public double lo;
        public double hi;

        /** Deja en {@link #lo}/{@link #hi} las cotas de la celda (cellY, cellZ) que empieza en (minX, minY, minZ). */
        public abstract void eval(int cellY, int cellZ, int minX, int minY, int minZ);
    }

    /**
     * DIAGNOSTICO: quien devuelve `unknown`. `compile()` corre una vez por chunk, asi que un mapa
     * estatico aca es barato. Sin esto, "compilados=0" no dice QUE nodo del arbol lo tiro abajo, y
     * las dos causas posibles (duck que no reconoce el cache vs. hojas no manejadas) se confunden.
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder> UNKNOWN =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Clases que NO se pudieron acotar, ordenadas por frecuencia. */
    public static String unknownReport(int top) {
        return UNKNOWN.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum()))
                .limit(top)
                .map(e -> e.getKey() + "=" + e.getValue().sum())
                .collect(java.util.stream.Collectors.joining(" "));
    }

    /** Total de nodos que devolvieron desconocido. */
    public static long unknownTotal() {
        return UNKNOWN.values().stream().mapToLong(java.util.concurrent.atomic.LongAdder::sum).sum();
    }

    private static void noteUnknown(Class<?> type) {
        UNKNOWN.computeIfAbsent(type.getSimpleName(), unused -> new java.util.concurrent.atomic.LongAdder())
                .increment();
    }

    /**
     * Compila el arbol. Devuelve null si TODO es desconocido (no hay una sola cota que sirva).
     *
     * @param emptyBlender el chunk no tiene blending (el llamador lo sabe: `Blender.empty()`).
     */
    public static Node compile(DensityFunction root, int cellWidth, int cellHeight, boolean emptyBlender) {
        if (root == null || cellWidth <= 0 || cellHeight <= 0) {
            return null;
        }
        final Node node = node(root, cellWidth, cellHeight, emptyBlender, 0);
        // Si el resultado es "desconocido en todos lados" no sirve: mejor null explicito (el llamador
        // distingue "no aplica" de "aplico y no saltee nada").
        return node instanceof Fixed fixed && Double.isInfinite(fixed.lo) && Double.isInfinite(fixed.hi)
                ? null : node;
    }

    private static Node node(DensityFunction function, int cellWidth, int cellHeight, boolean emptyBlender, int depth) {
        // Profundidad acotada: un arbol patologico (o un ciclo via un mod) no puede colgar el worldgen.
        if (depth > 32) {
            return Fixed.unknown();
        }
        // PRIMERO los interpoladores: son las HOJAS del arbol y estan envueltos por los caches.
        if (function instanceof NoiseChunk.NoiseInterpolator interpolator) {
            return new Corners((INoiseInterpolator) interpolator);
        }
        if (function instanceof ICacheAllInCell cache) {
            return node(cache.organellium$noiseFiller(), cellWidth, cellHeight, emptyBlender, depth + 1);
        }
        if (function instanceof ICacheOnce cache) {
            return node(cache.organellium$function(), cellWidth, cellHeight, emptyBlender, depth + 1);
        }
        // ⊘ `FlatCache` / `Cache2D`: son package-private (no se pueden nombrar ni testear desde aca) y
        // su valor no se puede acotar desde este lado. Caen al `unknown` conservador, que es lo correcto.
        if (function instanceof DensityFunctions.Constant c) {
            final double value = c.value();
            return new Fixed(value, value);
        }
        if (function instanceof DensityFunctions.YClampedGradient g) {
            return new YGradient(g.fromY(), g.toY(), g.fromValue(), g.toValue(), cellHeight);
        }
        if (function instanceof DensityFunctions.HolderHolder h) {
            return node(h.function().value(), cellWidth, cellHeight, emptyBlender, depth + 1);
        }
        if (function instanceof DensityFunctions.BlendDensity b) {
            // Solo se puede atravesar si NO hay blending: si lo hay, el valor del blend depende del
            // chunk (y de los vecinos) y no se puede acotar.
            if (!emptyBlender) {
                // CAUSA #1 de "compilados=0": con blender no vacio TODO el arbol cae aca.
                noteUnknown(b.getClass());
                return Fixed.unknown();
            }
            return node(b.input(), cellWidth, cellHeight, emptyBlender, depth + 1);
        }
        if (function instanceof DensityFunctions.Ap2 a) {
            return new Binary(a.type().ordinal(),
                    node(a.argument1(), cellWidth, cellHeight, emptyBlender, depth + 1),
                    node(a.argument2(), cellWidth, cellHeight, emptyBlender, depth + 1));
        }
        if (function instanceof DensityFunctions.MulOrAdd m) {
            return new MulOrAdd(m.specificType().ordinal() == 0, m.argument(),
                    node(m.input(), cellWidth, cellHeight, emptyBlender, depth + 1));
        }
        if (function instanceof DensityFunctions.Mapped m) {
            return new Mapped(m.type().ordinal(), node(m.input(), cellWidth, cellHeight, emptyBlender, depth + 1));
        }
        if (function instanceof DensityFunctions.Clamp c) {
            return new Clamp(c.minValue(), c.maxValue(), node(c.input(), cellWidth, cellHeight, emptyBlender, depth + 1));
        }
        if (function instanceof DensityFunctions.RangeChoice r) {
            return new Choice(r.minInclusive(), r.maxExclusive(),
                    node(r.input(), cellWidth, cellHeight, emptyBlender, depth + 1),
                    node(r.whenInRange(), cellWidth, cellHeight, emptyBlender, depth + 1),
                    node(r.whenOutOfRange(), cellWidth, cellHeight, emptyBlender, depth + 1));
        }
        if (function instanceof DensityFunctions.BeardifierMarker) {
            // El marcador significa "no hay beardifier": aporta 0 exacto.
            return new Fixed(0.0D, 0.0D);
        }
        if (function instanceof net.minecraft.world.level.levelgen.Beardifier beardifier) {
            // El beardifier REAL: 0 EXACTO si la celda cae fuera del AABB de sus piezas, desconocido
            // si no. Sin este caso el arbol entero queda sin veredicto (medido: 99,4% flujo).
            return new Beard((IBeardBounds) beardifier, cellWidth, cellHeight);
        }
        // Beardifier REAL, Noise, Spline, Shift*, WeirdScaledSampler, Cache2D/FlatCache, mods...
        // => desconocido. El Beardifier real se podria acotar (su prueba es "ninguna pieza toca esta
        // caja"), pero depende de las piezas del chunk: queda para una segunda pasada, y mientras
        // tanto su celda simplemente no se saltea.
        // Se REGISTRA quien fue: sin esto "compilados=0" no distingue "hoja no manejada" de "duck
        // que no reconocio el cache", que son dos problemas con soluciones opuestas.
        noteUnknown(function.getClass());
        return Fixed.unknown();
    }

    // =========================================================================
    // NODOS
    // =========================================================================

    /** Cota constante (o desconocida: `[-inf,+inf]`). */
    private static final class Fixed extends Node {
        Fixed(double lo, double hi) {
            this.lo = lo;
            this.hi = hi;
        }

        static Fixed unknown() {
            return new Fixed(Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY);
        }

        @Override
        public void eval(int cellY, int cellZ, int minX, int minY, int minZ) {
            // Constante: no depende de la celda.
        }
    }

    /**
     * HOJA: las esquinas ya evaluadas del interpolador. Son 8 valores reales (2 slices x 2 z x 2 y)
     * => la cota es exacta, sin aritmetica.
     */
    private static final class Corners extends Node {
        private final INoiseInterpolator interpolator;

        Corners(INoiseInterpolator interpolator) {
            this.interpolator = interpolator;
        }

        @Override
        public void eval(int cellY, int cellZ, int minX, int minY, int minZ) {
            final double[][] slice0 = this.interpolator.organellium$slice0();
            final double[][] slice1 = this.interpolator.organellium$slice1();
            // Defensa: el interpolador puede tener sus arrays vacios si su celda no se lleno.
            if (slice0 == null || slice1 == null
                    || cellZ + 1 >= slice0.length || cellY + 1 >= slice0[cellZ].length
                    || cellZ + 1 >= slice1.length || cellY + 1 >= slice1[cellZ].length) {
                this.lo = Double.NEGATIVE_INFINITY;
                this.hi = Double.POSITIVE_INFINITY;
                return;
            }
            double lo = Double.POSITIVE_INFINITY;
            double hi = Double.NEGATIVE_INFINITY;
            for (int dz = 0; dz <= 1; dz++) {
                for (int dy = 0; dy <= 1; dy++) {
                    final double a = slice0[cellZ + dz][cellY + dy];
                    final double b = slice1[cellZ + dz][cellY + dy];
                    if (Double.isNaN(a) || Double.isNaN(b)) {
                        // NaN envenena min/max: se trata como desconocido.
                        this.lo = Double.NEGATIVE_INFINITY;
                        this.hi = Double.POSITIVE_INFINITY;
                        return;
                    }
                    lo = Math.min(lo, Math.min(a, b));
                    hi = Math.max(hi, Math.max(a, b));
                }
            }
            this.lo = lo;
            this.hi = hi;
        }
    }

    /**
     * BEARDIFIER: 0 EXACTO si la celda cae fuera del AABB de sus piezas; si no, desconocido.
     * El AABB lo calcula `BeardifierBoundsMixin` una vez por chunk (las piezas no cambian dentro de
     * un chunk) y se consulta por celda.
     */
    private static final class Beard extends Node {
        private final IBeardBounds beard;
        private final int width;
        private final int height;

        Beard(IBeardBounds beard, int width, int height) {
            this.beard = beard;
            this.width = width;
            this.height = height;
        }

        @Override
        public void eval(int cellY, int cellZ, int minX, int minY, int minZ) {
            // La celda es width x height x width (XZ cuadrados, Y distinto).
            final boolean zero = this.beard.organellium$zeroIn(minX, minY, minZ,
                    minX + this.width - 1, minY + this.height - 1, minZ + this.width - 1);
            this.lo = zero ? 0.0D : Double.NEGATIVE_INFINITY;
            this.hi = zero ? 0.0D : Double.POSITIVE_INFINITY;
        }
    }

    /** Gradiente vertical: cota por los extremos Y de la celda. */
    private static final class YGradient extends Node {
        private final int fromY;
        private final int toY;
        private final double fromValue;
        private final double toValue;
        private final int height;

        YGradient(int fromY, int toY, double fromValue, double toValue, int height) {
            this.fromY = fromY;
            this.toY = toY;
            this.fromValue = fromValue;
            this.toValue = toValue;
            this.height = height;
        }

        @Override
        public void eval(int cellY, int cellZ, int minX, int minY, int minZ) {
            final double bottom = Mth.clampedMap(minY, this.fromY, this.toY, this.fromValue, this.toValue);
            final double top = Mth.clampedMap(minY + this.height - 1, this.fromY, this.toY, this.fromValue, this.toValue);
            this.lo = Math.min(bottom, top);
            this.hi = Math.max(bottom, top);
        }
    }

    /** ADD / MUL / MIN / MAX (ordinal de `TwoArgumentSimpleFunction$Type`). */
    private static final class Binary extends Node {
        private final int type;
        private final Node first;
        private final Node second;

        Binary(int type, Node first, Node second) {
            this.type = type;
            this.first = first;
            this.second = second;
        }

        @Override
        public void eval(int cellY, int cellZ, int minX, int minY, int minZ) {
            this.first.eval(cellY, cellZ, minX, minY, minZ);
            this.second.eval(cellY, cellZ, minX, minY, minZ);
            final double lo1 = this.first.lo, hi1 = this.first.hi;
            final double lo2 = this.second.lo, hi2 = this.second.hi;
            switch (this.type) {
                case 0 -> { // ADD
                    this.lo = lo1 + lo2;
                    this.hi = hi1 + hi2;
                }
                case 1 -> { // MUL: los 4 productos y min/max (el signo del intervalo decide)
                    final double a = lo1 * lo2, b = lo1 * hi2, c = hi1 * lo2, d = hi1 * hi2;
                    this.lo = Math.min(Math.min(a, b), Math.min(c, d));
                    this.hi = Math.max(Math.max(a, b), Math.max(c, d));
                }
                case 2 -> { // MIN
                    this.lo = Math.min(lo1, lo2);
                    this.hi = Math.min(hi1, hi2);
                }
                default -> { // MAX
                    this.lo = Math.max(lo1, lo2);
                    this.hi = Math.max(hi1, hi2);
                }
            }
        }
    }

    /** `input * argument` o `input + argument` (ordinal de `MulOrAdd$Type`: MUL=0). */
    private static final class MulOrAdd extends Node {
        private final boolean mul;
        private final double argument;
        private final Node input;

        MulOrAdd(boolean mul, double argument, Node input) {
            this.mul = mul;
            this.argument = argument;
            this.input = input;
        }

        @Override
        public void eval(int cellY, int cellZ, int minX, int minY, int minZ) {
            this.input.eval(cellY, cellZ, minX, minY, minZ);
            if (!this.mul) {
                this.lo = this.input.lo + this.argument;
                this.hi = this.input.hi + this.argument;
            } else if (this.argument >= 0.0D) {
                this.lo = this.input.lo * this.argument;
                this.hi = this.input.hi * this.argument;
            } else {
                // argumento negativo: el orden se invierte
                this.lo = this.input.hi * this.argument;
                this.hi = this.input.lo * this.argument;
            }
        }
    }

    /** ABS / SQUARE / CUBE / HALF_NEGATIVE / QUARTER_NEGATIVE / SQUEEZE (ordinal de `Mapped$Type`). */
    private static final class Mapped extends Node {
        private final int type;
        private final Node input;

        Mapped(int type, Node input) {
            this.type = type;
            this.input = input;
        }

        @Override
        public void eval(int cellY, int cellZ, int minX, int minY, int minZ) {
            this.input.eval(cellY, cellZ, minX, minY, minZ);
            final double lo = this.input.lo, hi = this.input.hi;
            if (this.type <= 1) {
                // ABS (0) y SQUARE (1): monotonos en |x| => cotas por |lo|,|hi|
                final double absLo = lo >= 0.0D ? lo : (hi <= 0.0D ? -hi : 0.0D);
                final double absHi = Math.max(-lo, hi);
                this.lo = this.type == 0 ? absLo : absLo * absLo;
                this.hi = this.type == 0 ? absHi : absHi * absHi;
            } else {
                this.lo = transform(this.type, lo);
                this.hi = transform(this.type, hi);
            }
        }

        private static double transform(int type, double d) {
            return switch (type) {
                case 2 -> d * d * d;
                case 3 -> d > 0.0D ? d : d * 0.5D;
                case 4 -> d > 0.0D ? d : d * 0.25D;
                default -> {
                    final double e = Mth.clamp(d, -1.0D, 1.0D);
                    yield e / 2.0D - e * e * e / 24.0D;
                }
            };
        }
    }

    /** Clamp: monotonos, se aplica a cada extremo. */
    private static final class Clamp extends Node {
        private final double min;
        private final double max;
        private final Node input;

        Clamp(double min, double max, Node input) {
            this.min = min;
            this.max = max;
            this.input = input;
        }

        @Override
        public void eval(int cellY, int cellZ, int minX, int minY, int minZ) {
            this.input.eval(cellY, cellZ, minX, minY, minZ);
            this.lo = Mth.clamp(this.input.lo, this.min, this.max);
            this.hi = Mth.clamp(this.input.hi, this.min, this.max);
        }
    }

    /** RangeChoice: si el rango del selector decide, se usa UNA rama; si no, la union de las dos. */
    private static final class Choice extends Node {
        private final double minInclusive;
        private final double maxExclusive;
        private final Node input;
        private final Node inRange;
        private final Node outOfRange;

        Choice(double minInclusive, double maxExclusive, Node input, Node inRange, Node outOfRange) {
            this.minInclusive = minInclusive;
            this.maxExclusive = maxExclusive;
            this.input = input;
            this.inRange = inRange;
            this.outOfRange = outOfRange;
        }

        @Override
        public void eval(int cellY, int cellZ, int minX, int minY, int minZ) {
            this.input.eval(cellY, cellZ, minX, minY, minZ);
            final double lo = this.input.lo, hi = this.input.hi;
            if (lo >= this.minInclusive && hi < this.maxExclusive) {
                this.inRange.eval(cellY, cellZ, minX, minY, minZ);
                this.lo = this.inRange.lo;
                this.hi = this.inRange.hi;
            } else if (hi < this.minInclusive || lo >= this.maxExclusive) {
                this.outOfRange.eval(cellY, cellZ, minX, minY, minZ);
                this.lo = this.outOfRange.lo;
                this.hi = this.outOfRange.hi;
            } else {
                this.inRange.eval(cellY, cellZ, minX, minY, minZ);
                this.outOfRange.eval(cellY, cellZ, minX, minY, minZ);
                this.lo = Math.min(this.inRange.lo, this.outOfRange.lo);
                this.hi = Math.max(this.inRange.hi, this.outOfRange.hi);
            }
        }
    }
}
