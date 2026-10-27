// [DELTA] Organellium (2026-10-18) - Module: worldgen/sharednoise
//
// CACHE DE SLICES COMPARTIDAS entre chunks vecinos. ORIGEN: FastChunkGen (Misanthropy) / C2ME
// (ishland), MIT.
//
// LA IDEA (por que esto ahorra y la GPU no): `fillSlice` llena, para cada interpolador, la matriz de
// esquinas de una COLUMNA de celdas. Cuando esa columna cae EXACTAMENTE en un borde de chunk
// (`& 15 == 0`), el resultado es identico al que el chunk VECINO calcula para su propio borde. No es
// "mas rapido": es el MISMO numero. Se calcula una vez y se copia.
// Ataca `advanceCellX` = 10,6% del fill medido, y NO lo reduce el salteo de celdas (que corre despues).
//
// POR QUE SOLO EN BORDES: en el interior el valor depende de la celda, que es de este chunk.
//
// REFCOUNT (lo delicado): `putColumn` guarda con `remaining = sharers - 1`, y cada `takeColumn` lo
// decrementa. Cuando llega a 0, se borra. Si se cuenta mal, un chunk lee una columna que ya no es la
// suya => terreno corrupto en silencio. Las claves son `ColumnPos.asLong` de la COLUMNA DEL BORDE.
//
// GATEADO POR SONIDO: `NoisePurity.sliceIsolated` decide si este chunk puede participar. Si no puede,
// `of()` devuelve el estado pero el mixin NO llama a las funciones de sharing => mismo camino vanilla.
// Es decir: el riesgo de sonido se resuelve ANTES de tocar el cache (o_O)
package team.visceral.organellium.worldgen.sharednoise;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import team.visceral.organellium.worldgen.cellbounds.INoiseInterpolator;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

public final class SharedNoise {

    public static final int NO_LEVEL = Integer.MIN_VALUE;

    /** Topes: si se pasan, se limpia. Evita que un pregen largo acumule sin limite. */
    private static final int MAX_COLUMNS = 1 << 13;
    private static final int MAX_LEVELS = 1 << 18;

    /**
     * Un estado por `RandomState`, debil: cuando el mundo se libera, esto se va con el. `WeakHashMap`
     * envuelto en `synchronizedMap` porque los chunks se generan en varios hilos.
     */
    private static final Map<RandomState, SharedNoise> BY_STATE =
            Collections.synchronizedMap(new WeakHashMap<>());

    private final int minY;
    private final int height;
    private final int cellWidth;
    private final int cellHeight;

    /** UNKNOWN mientras no se evaluo; luego SI/NO. Se evalua UNA vez por mundo. */
    private static final byte UNKNOWN = 0, NO = 1, YES = 2;
    private volatile byte columnsShareable = UNKNOWN;
    private volatile byte levelsShareable = UNKNOWN;

    private final Long2ObjectOpenHashMap<Column> columns = new Long2ObjectOpenHashMap<>();
    private final Long2IntOpenHashMap levels = new Long2IntOpenHashMap();

    /** Una columna guardada: los arrays por interpolador, el avance de contador, y cuantos faltan. */
    private static final class Column {
        final double[][] values;
        final long counterSteps;
        int remaining;

        Column(double[][] values, long counterSteps, int remaining) {
            this.values = values;
            this.counterSteps = counterSteps;
            this.remaining = remaining;
        }
    }

    // =========================================================================
    // TELEMETRIA (sin esto, "paridad perfecta" es igual de consistente con
    // "el clasificador dijo NO y no se compartio nada")
    // =========================================================================
    public static final java.util.concurrent.atomic.LongAdder COLUMNS_TAKEN =
            new java.util.concurrent.atomic.LongAdder();
    public static final java.util.concurrent.atomic.LongAdder COLUMNS_PUT =
            new java.util.concurrent.atomic.LongAdder();
    public static final java.util.concurrent.atomic.LongAdder LEVELS_TAKEN =
            new java.util.concurrent.atomic.LongAdder();
    /** Cuantos chunks APROBARON el gate de columnas, y cuantos no. */
    public static final java.util.concurrent.atomic.LongAdder GATE_OK =
            new java.util.concurrent.atomic.LongAdder();
    public static final java.util.concurrent.atomic.LongAdder GATE_NO =
            new java.util.concurrent.atomic.LongAdder();
    /** Veredicto del gate de NIVELES (independiente del de columnas). */
    public static final java.util.concurrent.atomic.LongAdder LEVEL_GATE_OK =
            new java.util.concurrent.atomic.LongAdder();
    public static final java.util.concurrent.atomic.LongAdder LEVEL_GATE_NO =
            new java.util.concurrent.atomic.LongAdder();
    private static volatile long lastReport;

    public static void maybeReport() {
        final long now = System.nanoTime();
        if (now - lastReport < 3_000_000_000L) {
            return;
        }
        lastReport = now;
        org.slf4j.LoggerFactory.getLogger("Organellium/SharedNoise").info(
                "[SharedNoise] gate columnas: ok={} no={} | gate niveles: ok={} no={} | "
                        + "columnas tomadas={} guardadas={} | niveles tomados={}",
                GATE_OK.sum(), GATE_NO.sum(), LEVEL_GATE_OK.sum(), LEVEL_GATE_NO.sum(),
                COLUMNS_TAKEN.sum(), COLUMNS_PUT.sum(), LEVELS_TAKEN.sum());
    }

    private SharedNoise(int minY, int height, int cellWidth, int cellHeight) {
        this.minY = minY;
        this.height = height;
        this.cellWidth = cellWidth;
        this.cellHeight = cellHeight;
        this.levels.defaultReturnValue(NO_LEVEL);
    }

    /** Devuelve el estado del `RandomState`, o null si sus ajustes no coinciden (=> no se comparte). */
    public static SharedNoise of(RandomState state, int minY, int height, int cellWidth, int cellHeight) {
        final SharedNoise shared = BY_STATE.computeIfAbsent(state, unused ->
                new SharedNoise(minY, height, cellWidth, cellHeight));
        return shared.minY == minY && shared.height == height
                && shared.cellWidth == cellWidth && shared.cellHeight == cellHeight ? shared : null;
    }

    /** Solo compartimos columnas si el arbol lo permite (se decide una vez por mundo). */
    public boolean columnsShareable(List<NoiseChunk.NoiseInterpolator> interpolators,
                                    net.minecraft.world.level.levelgen.DensityFunction... outside) {
        if (this.columnsShareable == UNKNOWN) {
            final boolean ok = NoisePurity.sliceIsolated(interpolators, outside);
            this.columnsShareable = ok ? YES : NO;
            if (ok) {
                GATE_OK.increment();
            } else {
                GATE_NO.increment();
            }
        }
        return this.columnsShareable == YES;
    }

    /** Idem para los niveles de superficie (modo POINT sobre la densidad inicial). */
    public boolean levelsShareable(net.minecraft.world.level.levelgen.DensityFunction initialDensity) {
        if (this.levelsShareable == UNKNOWN) {
            final boolean ok = NoisePurity.levelsShareable(initialDensity);
            this.levelsShareable = ok ? YES : NO;
            if (ok) {
                LEVEL_GATE_OK.increment();
            } else {
                LEVEL_GATE_NO.increment();
            }
        }
        return this.levelsShareable == YES;
    }

    /**
     * Intenta tomar una columna ya calculada. Devuelve el avance de contador que HAY QUE REPRODUCIR, o
     * -1 si no habia nada (=> el llamador calcula como vanilla).
     */
    public long takeColumn(long key, List<NoiseChunk.NoiseInterpolator> interpolators, boolean slice0, int i) {
        final Column column;
        synchronized (this.columns) {
            column = this.columns.get(key);
            if (column == null) {
                return -1L;
            }
            if (--column.remaining <= 0) {
                this.columns.remove(key);
            }
        }
        // Verificacion de forma: si el chunk tiene otro arbol, la columna no sirve.
        if (column.values.length != interpolators.size()) {
            return -1L;
        }
        for (int k = 0; k < column.values.length; k++) {
            final double[] slot = slot(interpolators.get(k), slice0, i);
            if (slot == null || slot.length != column.values[k].length) {
                return -1L;
            }
        }
        for (int k = 0; k < column.values.length; k++) {
            final double[] slot = slot(interpolators.get(k), slice0, i);
            System.arraycopy(column.values[k], 0, slot, 0, slot.length);
        }
        COLUMNS_TAKEN.increment();
        return column.counterSteps;
    }

    /**
     * Guarda la columna para los vecinos. `sharers` = cuantos chunks pueden consumirla (los que tocan
     * ese borde de chunk: 1, 2 o 4 segun cuantas caras comparte).
     */
    public void putColumn(long key, int sharers, List<NoiseChunk.NoiseInterpolator> interpolators,
                          boolean slice0, int i, long counterSteps) {
        final double[][] values = new double[interpolators.size()][];
        for (int k = 0; k < values.length; k++) {
            final double[] slot = slot(interpolators.get(k), slice0, i);
            if (slot == null) {
                return;
            }
            values[k] = slot.clone();
        }
        synchronized (this.columns) {
            final Column raced = this.columns.get(key);
            if (raced != null) {
                // Otro chunk la guardo primero: se respeta la suya y se descuenta la nuestra.
                if (--raced.remaining <= 0) {
                    this.columns.remove(key);
                }
                return;
            }
            if (this.columns.size() >= MAX_COLUMNS) {
                this.columns.clear();
            }
            this.columns.put(key, new Column(values, counterSteps, sharers - 1));
            COLUMNS_PUT.increment();
        }
    }

    public int level(long column) {
        synchronized (this.levels) {
            return this.levels.get(column);
        }
    }

    public void putLevel(long column, int level) {
        synchronized (this.levels) {
            if (this.levels.size() >= MAX_LEVELS) {
                this.levels.clear();
            }
            this.levels.put(column, level);
        }
    }

    private static double[] slot(NoiseChunk.NoiseInterpolator interpolator, boolean slice0, int i) {
        final double[][] slices = slice0
                ? ((INoiseInterpolator) interpolator).organellium$slice0()
                : ((INoiseInterpolator) interpolator).organellium$slice1();
        if (slices == null || i >= slices.length) {
            return null;
        }
        return slices[i];
    }
}
