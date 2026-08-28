// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.util.BitStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * F8.4.X — Bypasses {@code LevelChunkSection.setBlockState()} during worldgen fill.
 *
 * <p>During the NOISE fill step, only 3-4 block states are used (stone, water,
 * lava, air). Vanilla's {@code setBlockState} goes through palette lookup,
 * potential resize, and ID resolution on EVERY call. This class pre-resolves
 * the palette IDs and writes directly to the {@code BitStorage}, bypassing
 * all that overhead.</p>
 *
 * <p>Technique from Noisium/FastNoise: "Setting the blockstate via
 * abstractions/built-in functions is bypassed. Instead, the block states
 * are set directly in the palette storage."</p>
 *
 * <p>Thread-UNSAFE: use only in single-threaded fill paths.
 * RESCATADO del plan v3 (W0) para el módulo threading — ganancia medida
 * -9.7% en el loop de fill (orden explícita del General, 2026-08-21).</p>
 *
 * <p><b>P1 SUPERFICIE (2026-08-23)</b>: extended with a generic path
 * ({@link #resolveId}, {@link #set}) that supports arbitrary block states,
 * not just the 3 hard-coded ones. Reused by {@link SurfaceFastSetter} for the
 * SURFACE phase — same reflection handles, same direct-write logic, generic
 * state→id cache.</p>
 */
//              + P1-I4a+b: generic state→id cache for SURFACE phase (2026-08-23).
public final class FastBlockSetter {

    private static final Logger LOGGER = LoggerFactory.getLogger("FastBlockSetter");

    // Reflection handles (cached once)
    private static Field sectionStatesField;
    private static Field dataField;
    private static boolean available = false;

    static {
        try {
            sectionStatesField = LevelChunkSection.class.getDeclaredField("states");
            sectionStatesField.setAccessible(true);
            dataField = PalettedContainer.class.getDeclaredField("data");
            dataField.setAccessible(true);
            available = true;
        } catch (Exception e) {
            LOGGER.warn("[FastBlockSetter] Reflection init failed: {}", e.getMessage());
        }
    }

    // Per-section state (reset on each init)
    private int solidId = -1;
    private int waterId = -1;
    private int lavaId = -1;
    private int bitsPerEntry;
    private long[] storageData;
    private LevelChunkSection boundSection;
    private Object paletteRef;
    private Method idForMethod;
    private boolean ready = false;

    // P1-I4a+b: generic state→id cache
    private final Map<BlockState, Integer> idCache = new IdentityHashMap<>();

    // P1-I4d: contadores diferidos (delta desde el último init/refresh).
    // Se aplican directamente al section con applyCountsTo(), evitando
    // la pasada O(N) de recalcBlockCounts() al cerrar.
    private int nonEmptyDelta = 0;
    private int tickingDelta = 0;
    private int tickingFluidDelta = 0;

    /**
     * Initialize for a given chunk section. Resolves palette IDs and
     * caches the storage array for fast writes.
     */
    @SuppressWarnings("unchecked")
    public boolean init(LevelChunkSection section, BlockState defaultBlock) {
        if (!available) return false;
        try {
            boundSection = section;
            PalettedContainer<BlockState> states = (PalettedContainer<BlockState>) sectionStatesField.get(section);

            // Prime the palette: set once for each state to force palette expansion
            states.set(0, 0, 0, defaultBlock);
            states.set(0, 0, 1, Blocks.WATER.defaultBlockState());
            states.set(0, 0, 2, Blocks.LAVA.defaultBlockState());

            Object rawData = dataField.get(states);

            // PalettedContainer.Data is a record — use accessor methods
            paletteRef = rawData.getClass().getMethod("palette").invoke(rawData);
            BitStorage storage = (BitStorage) rawData.getClass().getMethod("storage").invoke(rawData);

            bitsPerEntry = storage.getBits();
            if (bitsPerEntry <= 0) {
                LOGGER.warn("[FastBlockSetter] bitsPerEntry={}, cannot use fast path", bitsPerEntry);
                ready = false;
                return false;
            }
            storageData = storage.getRaw();

            // Resolve palette IDs — these are now stable after priming
            idForMethod = paletteRef.getClass().getMethod("idFor", Object.class);
            solidId = (int) idForMethod.invoke(paletteRef, defaultBlock);
            waterId = (int) idForMethod.invoke(paletteRef, Blocks.WATER.defaultBlockState());
            lavaId = (int) idForMethod.invoke(paletteRef, Blocks.LAVA.defaultBlockState());

            // P1-I4a+b: pre-populate generic cache with the 3 primed states.
            idCache.clear();
            idCache.put(defaultBlock, solidId);
            idCache.put(Blocks.WATER.defaultBlockState(), waterId);
            idCache.put(Blocks.LAVA.defaultBlockState(), lavaId);

            // P1-I4d: resetear deltas de contadores.
            nonEmptyDelta = 0;
            tickingDelta = 0;
            tickingFluidDelta = 0;

            ready = true;
            return true;
        } catch (Exception e) {
            LOGGER.warn("[FastBlockSetter] Init failed: {}", e.getMessage());
            ready = false;
            return false;
        }
    }

    /**
     * Set the solid (defaultBlock) state — the most common case during worldgen.
     */
    public void setSolid(int x, int y, int z) {
        int index = (y & 15) << 8 | (z & 15) << 4 | (x & 15);
        setStorageValue(index, solidId);
    }

    /**
     * Set water at the given position.
     */
    public void setWater(int x, int y, int z) {
        int index = (y & 15) << 8 | (z & 15) << 4 | (x & 15);
        setStorageValue(index, waterId);
    }

    /**
     * Set lava at the given position.
     */
    public void setLava(int x, int y, int z) {
        int index = (y & 15) << 8 | (z & 15) << 4 | (x & 15);
        setStorageValue(index, lavaId);
    }

    /**
     * P1-I4a: resolve a BlockState to its palette id, caching the result.
     * Si el state no está en la paleta, se invoca palette.idFor() que PUEDE
     * causar resize (entonces hay que invalidar y recapturar el storage).
     */
    public int resolveId(BlockState state) {
        Integer cached = idCache.get(state);
        if (cached != null) {
            lastResolveMayHaveResized = false;
            return cached;
        }
        // Cache miss: invocar idFor (puede resize).
        try {
            int id = (int) idForMethod.invoke(paletteRef, state);
            idCache.put(state, id);
            lastResolveMayHaveResized = true;
            return id;
        } catch (Exception e) {
            LOGGER.warn("[FastBlockSetter] resolveId failed for {}: {}", state, e.getMessage());
            return -1;
        }
    }

    /**
     * FIX BUG PASTO->PIEDRA (2026-08-24): true si el ultimo resolveId fue cache-miss
     * (idFor puede haber disparado un resize que REEMPLAZA el BitStorage completo).
     * El llamador (set) debe verificar identidad del Data y refrescar el storage
     * cacheado ANTES de escribir — si no, la escritura va a un long[] muerto y se
     * pierde silenciosamente (superficie de piedra cruda en mundo final).
     */
    private volatile boolean lastResolveMayHaveResized;

    /** True si alguna escritura detecto resize -> contadores requieren recalc completo. */
    private volatile boolean fullRecalcNeeded;

    public boolean needsFullRecalc() {
        return fullRecalcNeeded;
    }

    /**
     * P1-I4a: escritura genérica (cualquier BlockState). Asume init() previo.
     * Combina cache de ids + escritura directa al BitStorage.
     *
     * <p>P1-I4d: tracking de deltas para contadores del section (nonEmpty/ticking/fluid).
     * Lee el estado anterior del storage para calcular el delta exacto.</p>
     */
    public boolean set(int x, int y, int z, BlockState state) {
        if (!ready) return false;
        int index = (y & 15) << 8 | (z & 15) << 4 | (x & 15);

        // P1-I4d: leer estado anterior antes de sobreescribir.
        int oldId = readStorageValue(index);
        BlockState oldState = null;
        try {
            oldState = (BlockState) paletteRef.getClass()
                    .getMethod("valueFor", int.class)
                    .invoke(paletteRef, oldId);
        } catch (Exception ignored) {
            // valueFor falla → no podemos actualizar contadores, fallback a
            // comportamiento previo (recalcBlockCounts al cerrar).
        }

        int newId = resolveId(state);
        if (newId < 0) return false;

        // FIX BUG PASTO->PIEDRA: si resolveId fue cache-miss, idFor pudo haber
        // disparado un resize que reemplazo el Data/BitStorage. Verificar identidad
        // y refrescar el cache ANTES de escribir (si no, escribimos a un long[] muerto).
        if (lastResolveMayHaveResized && boundSection != null) {
            try {
                Object dataNow = dataField.get(sectionStatesField.get(boundSection));
                BitStorage storageNow = (BitStorage) dataNow.getClass().getMethod("storage").invoke(dataNow);
                if (storageNow.getRaw() != storageData) {
                    refreshStorageFromPalette();
                    fullRecalcNeeded = true; // deltas zerados por refresh -> recalc completo al cerrar.
                }
            } catch (Exception e) {
                LOGGER.warn("[FastBlockSetter] resize check failed: {}", e.getMessage());
            }
        }

        setStorageValue(index, newId);

        // P1-I4d: acumular delta de contadores.
        if (oldState != null) {
            accumulateCountsDelta(oldState, state);
        }
        return true;
    }

    /**
     * P1-I4d: lectura de un valor del BitStorage (necesaria para conocer el estado
     * anterior antes de sobreescribir). O(1).
     */
    private int readStorageValue(int index) {
        int valuesPerLong = 64 / bitsPerEntry;
        int longIndex = index / valuesPerLong;
        int bitOffset = (index % valuesPerLong) * bitsPerEntry;
        long mask = ((1L << bitsPerEntry) - 1) << bitOffset;
        return (int) ((storageData[longIndex] & mask) >>> bitOffset);
    }

    /**
     * P1-I4d: acumula el delta de contadores (nonEmpty, ticking, fluid) entre old y new.
     * Coincide con la lógica vanilla de LevelChunkSection.setBlockState.
     */
    private void accumulateCountsDelta(BlockState oldState, BlockState newState) {
        boolean oldEmpty = oldState.isEmpty();
        boolean newEmpty = newState.isEmpty();
        if (oldEmpty && !newEmpty) nonEmptyDelta++;
        else if (!oldEmpty && newEmpty) nonEmptyDelta--;

        boolean oldTicking = oldState.isRandomlyTicking();
        boolean newTicking = newState.isRandomlyTicking();
        if (!oldTicking && newTicking) tickingDelta++;
        else if (oldTicking && !newTicking) tickingDelta--;

        boolean oldFluidEmpty = oldState.getFluidState().isEmpty();
        boolean newFluidEmpty = newState.getFluidState().isEmpty();
        if (oldFluidEmpty && !newFluidEmpty) tickingFluidDelta--;
        else if (!oldFluidEmpty && newFluidEmpty) tickingFluidDelta++;
    }

    /**
     * P1-I4d: aplica los deltas acumulados directamente a los contadores del section,
     * evitando la pasada de recalcBlockCounts (O(N) scan del BitStorage).
     * Reflection a LevelChunkSection.countNonEmptyBlockCount / tickingBlockCount / tickingFluidCount
     * (campos private final; no hay setters publicos).
     */
    public void applyCountsTo(LevelChunkSection section) {
        if (section == null) return;
        try {
            // Los contadores son `short` (no int). Usar setShort para evitar IllegalArgumentException.
            Field nonEmptyField = LevelChunkSection.class.getDeclaredField("nonEmptyBlockCount");
            nonEmptyField.setAccessible(true);
            short curN = nonEmptyField.getShort(section);
            int newN = Math.max(0, Math.min(Short.MAX_VALUE, (int)curN + nonEmptyDelta));
            nonEmptyField.setShort(section, (short)newN);

            Field tickingField = LevelChunkSection.class.getDeclaredField("tickingBlockCount");
            tickingField.setAccessible(true);
            short curT = tickingField.getShort(section);
            int newT = Math.max(0, Math.min(Short.MAX_VALUE, (int)curT + tickingDelta));
            tickingField.setShort(section, (short)newT);

            Field fluidField = LevelChunkSection.class.getDeclaredField("tickingFluidCount");
            fluidField.setAccessible(true);
            short curF = fluidField.getShort(section);
            int newF = Math.max(0, Math.min(Short.MAX_VALUE, (int)curF + tickingFluidDelta));
            fluidField.setShort(section, (short)newF);
        } catch (Exception e) {
            LOGGER.warn("[FastBlockSetter] applyCountsTo failed: {}", e.getMessage());
            // Fallback: pedir recalcBlockCounts si la reflection falla.
            try { section.recalcBlockCounts(); } catch (Exception ignored) {}
        }
    }

    /**
     * P1-I4a: invalidar la cache genérica (útil tras reinit o resize confirmado).
     */
    public void clearIdCache() {
        idCache.clear();
    }

    /**
     * P1-I4c fix: priming PALETA-ONLY (sin escrituras visibles en el storage).
     *
     * <p>El init() clásico escribe STONE/WATER/LAVA en posiciones fijas (0,0,0-2)
     * para forzar la expansion de la paleta. Eso era OK para NOISE fill (cada
     * sección se llena completa → escrituras se sobreescriben). Pero en
     * SURFACE fill, secciones por encima del heightmap NO se tocan → los
     * bloques priming quedan visibles.</p>
     *
     * <p>Este metodo llama {@code palette.idFor(state)} por cada state (que puede
     * trigger resize de paleta) pero NO escribe en el BitStorage. Las posiciones
     * quedan en AIR hasta que el caller escriba el valor real.</p>
     */
    @SuppressWarnings("unchecked")
    public boolean primePaletteOnly(LevelChunkSection section, BlockState... states) {
        if (!available) return false;
        try {
            boundSection = section;
            PalettedContainer<BlockState> paletted = (PalettedContainer<BlockState>) sectionStatesField.get(section);

            idCache.clear();
            idForMethod = null;

            for (BlockState state : states) {
                // Re-read rawData each time — idFor() can trigger resize which
                // replaces the Data record entirely (new palette + new storage).
                Object rawData = dataField.get(paletted);
                if (idForMethod == null) {
                    paletteRef = rawData.getClass().getMethod("palette").invoke(rawData);
                    idForMethod = paletteRef.getClass().getMethod("idFor", Object.class);
                }
                int id = (int) idForMethod.invoke(paletteRef, state);
                idCache.put(state, id);
            }

            // ALWAYS re-read storage after all idFor() calls — resize replaces Data record.
            Object rawData = dataField.get(paletted);
            paletteRef = rawData.getClass().getMethod("palette").invoke(rawData);
            BitStorage storage = (BitStorage) rawData.getClass().getMethod("storage").invoke(rawData);

            bitsPerEntry = storage.getBits();
            if (bitsPerEntry <= 0) {
                LOGGER.warn("[FastBlockSetter] primePaletteOnly: bitsPerEntry={}, cannot use fast path", bitsPerEntry);
                ready = false;
                return false;
            }
            storageData = storage.getRaw();

            // P1-I4d: resetear deltas de contadores.
            nonEmptyDelta = 0;
            tickingDelta = 0;
            tickingFluidDelta = 0;

            ready = true;
            return true;
        } catch (Exception e) {
            LOGGER.warn("[FastBlockSetter] primePaletteOnly failed: {}", e.getMessage());
            ready = false;
            return false;
        }
    }

    /**
     * P1-I4a: si el BitStorage fue reasignado por un resize, recapturar el long[].
     */
    public void refreshStorageFromPalette() {
        if (boundSection == null) return;
        try {
            Object rawData = dataField.get(sectionStatesField.get(boundSection));
            BitStorage storage = (BitStorage) rawData.getClass().getMethod("storage").invoke(rawData);
            storageData = storage.getRaw();
            bitsPerEntry = storage.getBits();
            // Tras resize las ids previas pueden haber cambiado — invalidar cache.
            idCache.clear();
            // Re-resolver los 3 estados priming con la nueva paleta.
            if (solidId >= 0) idCache.put(net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(), solidId);
            if (waterId >= 0) idCache.put(net.minecraft.world.level.block.Blocks.WATER.defaultBlockState(), waterId);
            if (lavaId >= 0) idCache.put(net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState(), lavaId);
            // P1-I4d: tras resize los contadores pueden requerir recalculo completo.
            nonEmptyDelta = 0;
            tickingDelta = 0;
            tickingFluidDelta = 0;
        } catch (Exception e) {
            LOGGER.warn("[FastBlockSetter] refreshStorageFromPalette failed: {}", e.getMessage());
        }
    }

    /**
     * Direct bit-packed write to the storage long[].
     * Core optimization: no palette lookup, no resize, no ID resolution.
     */
    private void setStorageValue(int index, int value) {
        int valuesPerLong = 64 / bitsPerEntry;
        int longIndex = index / valuesPerLong;
        int bitOffset = (index % valuesPerLong) * bitsPerEntry;
        long mask = ((1L << bitsPerEntry) - 1) << bitOffset;
        storageData[longIndex] = (storageData[longIndex] & ~mask) | (((long) value << bitOffset) & mask);
    }

    /**
     * Mark the section as dirty after bulk writes.
     */
    public void markDirty(LevelChunkSection section) {
        section.recalcBlockCounts();
    }

    public boolean isReady() { return ready; }
}