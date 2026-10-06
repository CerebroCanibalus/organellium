// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.impl.worldgen.VanillaBlockStateRef;

import java.lang.reflect.Field;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;

/**
 * P1 SUPERFICIE — orquestador del bypass de setBlockState durante SURFACE.
 *
 * <p>Pinta la jugada completa: durante SURFACE, cada llamada a
 * {@code BlockColumn.setBlock(y, state)} baja por {@code ProtoChunk.setBlockState}
 * → {@code LevelChunkSection.setBlockState} → {@code PalettedContainer.getAndSet}
 * con palette lookup, posible resize, fluid accessors, counters per-block y
 * flag check. Aquí se intercepta con un ThreadLocal activo y se enruta a
 * {@link FastBlockSetter} (escritura directa a BitStorage + cache de state→id).
 *
 * <p><b>Solo activo durante SURFACE phase</b> (no CARVERS, no FEATURES, no LIGHT).
 * Activado por mixin en SurfaceSystem.buildSurface HEAD/RETURN. Antes de LIGHT,
 * los light checks son FALSE en vanilla — el bypass no omite nada crítico.
 *
 * <p><b>Thread-safety</b>: un setter por chunk (vía ThreadLocal). W2 threading
 * mueve SURFACE a workers pero cada worker tiene su propio ThreadLocal — OK.
 *
 * <p><b>Estado de P1-I4a+b (2026-08-23, primer commit del P1 incremental)</b>:
 * - init() cachea el LevelChunkSection por sección tocada (cache se invalida
 *   cuando se cruza de sección dentro del setter).
 * - set() delega a FastBlockSetter.set() genérico.
 * - close() llama recalcBlockCounts en todas las sections tocadas (I4-d defer).
 *
 * <p>Pendiente (próximos commits incrementales):
 * <ul>
 *   <li>I4c: heightmap diferido por columna (1 update en top sólido).
 *   <li>#8:  RulePruner alimenta priming de ids → 0 resizes en fill.
 *   <li>I5:  band caching LazyY (condiciones cacheadas por banda Y).
 *   <li>I2:  piso de corte (si y ∉ banda, default-fill).
 * </ul>
 */
public final class SurfaceFastSetter {
    private static final Logger LOGGER = LoggerFactory.getLogger("SurfaceFastSetter");

    // Runtime kill switch: -Dorganellium.fastsetter=false desactiva el bypass.
    private static final boolean ENABLED = Boolean.parseBoolean(
            System.getProperty("organellium.fastsetter", "true"));

    // W2.6: telemetry agregada para diagnosticar overhead del bypass.
    // Kill switch: -Dorganellium.fastsetter.metrics=false desactiva el log.
    // Lo activa el harness via SurfaceFastSetterMetrics.emitAndReset() cada ventana.
    private static final boolean METRICS_ENABLED = Boolean.parseBoolean(
            System.getProperty("organellium.fastsetter.metrics", "true"));

    // ThreadLocal: solo activo en thread que ejecuta buildSurface en SURFACE phase.
    private static final ThreadLocal<SurfaceFastSetter> ACTIVE = new ThreadLocal<>();

    // ========================================================================
    // W2.6: contadores agregados del bypass (por ventana de harness).
    // Diseño:
    // - Incrementados desde ProtoChunkMixin (mixinEntries, bypassSuccess,
    //   rejectNotifying) y desde SurfaceFastSetter (el resto).
    // - Emitidos cada LOG_INTERVAL_TICKS del harness via emitAndReset().
    // - Preguntas que responden: ¿el bypass se ejecuta? ¿cuántas veces?
    //   ¿cuánto overhead tiene cada path?
    // ========================================================================
    private static volatile long mixinEntries;
    private static volatile long bypassSuccess;
    private static volatile long rejectNotifying;
    private static volatile long rejectOutOfRange;
    private static volatile long rejectSetterFailed;
    private static volatile long markHeightmapsCalls;
    private static volatile long markHeightmapsFailures;
    private static volatile long sectionsCached;
    private static volatile long applyDeltasApplied;
    private static volatile long applyDeltasFallback;
    private static volatile long rulePrunerCacheHits;
    private static volatile long chunksProcessed;

    /**
     * @return el SurfaceFastSetter activo en este thread, o null si no estamos en SURFACE phase.
     */
    public static SurfaceFastSetter getActive() {
        return ACTIVE.get();
    }

    /**
     * Activar este setter para el thread actual. Llamar desde SurfaceSystem.buildSurface HEAD.
     * @return el setter activo, o null si está deshabilitado.
     */
    public static SurfaceFastSetter activate(ChunkAccess chunk) {
        return activate(chunk, java.util.Set.of(
                net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(),
                net.minecraft.world.level.block.Blocks.WATER.defaultBlockState(),
                net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState()));
    }

    /**
     * P1-#8: activar con un set de states pre-primer (del RulePruner) en vez del
     * genérico STONE/WATER/LAVA. El set ya esta topeado a MAX_PRIMED_STATES.
     */
    public static SurfaceFastSetter activate(ChunkAccess chunk, java.util.Set<net.minecraft.world.level.block.state.BlockState> primeStates) {
        if (!ENABLED) return null;
        SurfaceFastSetter s = new SurfaceFastSetter(chunk);
        s.primeStates = primeStates;
        ACTIVE.set(s);
        return s;
    }

    /**
     * Desactivar y cerrar el setter del thread actual. Llamar desde SurfaceSystem.buildSurface RETURN.
     */
    public static void deactivate() {
        if (!ENABLED) return;
        SurfaceFastSetter s = ACTIVE.get();
        if (s != null) {
            s.close();
            ACTIVE.remove();
        }
    }

    // ========================================================================
    // W2.6: registro de eventos del bypass (thread-safe via volatile long).
    // ========================================================================

    public static void recordMixinEntry() {
        if (METRICS_ENABLED) mixinEntries++;
    }

    public static void recordBypassSuccess() {
        if (METRICS_ENABLED) bypassSuccess++;
    }

    public static void recordRejectNotifying() {
        if (METRICS_ENABLED) rejectNotifying++;
    }

    public static void recordRejectOutOfRange() {
        if (METRICS_ENABLED) rejectOutOfRange++;
    }

    public static void recordRejectSetterFailed() {
        if (METRICS_ENABLED) rejectSetterFailed++;
    }

    private void recordMarkHeightmaps(boolean success) {
        if (METRICS_ENABLED) {
            markHeightmapsCalls++;
            if (!success) markHeightmapsFailures++;
        }
    }

    private void recordSectionCached() {
        if (METRICS_ENABLED) sectionsCached++;
    }

    private void recordApplyDeltas(boolean success) {
        if (METRICS_ENABLED) {
            if (success) applyDeltasApplied++;
            else applyDeltasFallback++;
        }
    }

    private static void recordChunkProcessed() {
        if (METRICS_ENABLED) chunksProcessed++;
    }

    public static void recordRulePrunerCacheHit() {
        if (METRICS_ENABLED) rulePrunerCacheHits++;
    }

    /**
     * W2.6: emite los contadores agregados y los resetea. Llamado desde
     * {@link OrganelliumServerHarness#onServerTickPost} cada LOG_INTERVAL_TICKS.
     */
    public static synchronized String emitAndReset() {
        if (!METRICS_ENABLED) return "";
        // Snapshot atómico via volatile long + reset.
        long me = mixinEntries;       mixinEntries = 0;
        long bs = bypassSuccess;      bypassSuccess = 0;
        long rn = rejectNotifying;    rejectNotifying = 0;
        long ro = rejectOutOfRange;   rejectOutOfRange = 0;
        long rf = rejectSetterFailed; rejectSetterFailed = 0;
        long mhc = markHeightmapsCalls;   markHeightmapsCalls = 0;
        long mhf = markHeightmapsFailures; markHeightmapsFailures = 0;
        long sc = sectionsCached;     sectionsCached = 0;
        long ada = applyDeltasApplied; applyDeltasApplied = 0;
        long adf = applyDeltasFallback; applyDeltasFallback = 0;
        long rph = rulePrunerCacheHits; rulePrunerCacheHits = 0;
        long cp = chunksProcessed;    chunksProcessed = 0;

        if (cp == 0 && me == 0) {
            return ""; // sin actividad
        }
        double bypassPct = me > 0 ? (bs * 100.0 / me) : 0.0;
        return String.format(java.util.Locale.ROOT,
                "[FastSetterMetrics] chunks=%d mixinEntries=%d bypass=%d (%.1f%%) | "
                        + "reject: notify=%d oor=%d setFail=%d | "
                        + "heightmaps: calls=%d fails=%d | "
                        + "sections: cached=%d | "
                        + "counts: applied=%d fallback=%d | "
                        + "rulePruner: cacheHits=%d",
                cp, me, bs, bypassPct,
                rn, ro, rf,
                mhc, mhf,
                sc,
                ada, adf,
                rph);
    }

    // Estado del setter (un chunk por thread)
    private final ChunkAccess chunk;
    private final int minSectionY;
    private final int maxSectionY; // exclusive
    // P1-#8: set de states a primar (del RulePruner o default STONE/WATER/LAVA).
    // Una copia por instancia porque RulePruner puede mutar entre chunks.
    private java.util.Set<BlockState> primeStates = java.util.Set.of();
    // P1-I4e: cache de LevelChunkSection por sección. Cero llamadas a getSection() por bloque.
    private final LevelChunkSection[] sectionCache;
    // Set de sections tocadas, para recalcBlockCounts al cerrar (P1-I4d).
    private final Set<Integer> touchedSectionIndices = new HashSet<>();
    // FastBlockSetter reusado por sección (creado en getOrCreate).
    private final FastBlockSetter[] setters;
    // P1-I4c: tracking de columna para heightmap diferido.
    private int lastColumnX = Integer.MIN_VALUE;
    private int lastColumnZ = Integer.MIN_VALUE;
    private boolean firstNonAirInColumn = false;
    // P1-I4c: reflection cacheada para acceder a heightmaps del chunk.
    private static Field chunkHeightmapsField;
    static {
        try {
            chunkHeightmapsField = Class.forName("net.minecraft.world.level.chunk.ChunkAccess")
                    .getDeclaredField("heightmaps");
            chunkHeightmapsField.setAccessible(true);
        } catch (Exception e) {
            LOGGER.warn("[SurfaceFastSetter] Reflection init failed for heightmaps: {}", e.getMessage());
        }
    }
    private boolean closed = false;

    private SurfaceFastSetter(ChunkAccess chunk) {
        this.chunk = chunk;
        this.minSectionY = chunk.getMinSection();
        this.maxSectionY = chunk.getMaxSection(); // exclusive en algunas versiones
        // El rango puede ir de getMinSection() a getMaxSection() inclusive — pero usamos cache indexada por sección lógica.
        int size = maxSectionY - minSectionY + 1;
        this.sectionCache = new LevelChunkSection[size];
        this.setters = new FastBlockSetter[size];
    }

    /**
     * P1-I4e: devuelve el LevelChunkSection correspondiente al Y absoluto,
     * cacheando el resultado para evitar getSection repetidos.
     */
    private LevelChunkSection getOrCacheSection(int absY) {
        int sectionIdx = chunk.getSectionIndex(absY);
        int cacheIdx = sectionIdx - minSectionY;
        if (cacheIdx < 0 || cacheIdx >= sectionCache.length) {
            // Fuera de rango del chunk — debería no pasar durante SURFACE, pero defensivo.
            return chunk.getSection(sectionIdx);
        }
        LevelChunkSection s = sectionCache[cacheIdx];
        if (s != null) return s;
        s = chunk.getSection(sectionIdx);
        sectionCache[cacheIdx] = s;
        touchedSectionIndices.add(sectionIdx);
        recordSectionCached();
        // Pre-inicializar FastBlockSetter con un estado placeholder (stone por defecto).
        // Cada section puede tener un default distinto — el mixin lo setea via initFor().
        FastBlockSetter fbs = new FastBlockSetter();
        setters[cacheIdx] = fbs;
        if (s != null) {
            // P1-#8: priming palette con el set del RulePruner (si está disponible),
            // sino fallback al genérico STONE/WATER/LAVA. P1-I4c fix: palette-only,
            // sin escrituras visibles en el BitStorage.
            BlockState[] states = primeStates.toArray(new BlockState[0]);
            if (states.length == 0) {
                states = new BlockState[]{
                        net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(),
                        net.minecraft.world.level.block.Blocks.WATER.defaultBlockState(),
                        net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState()
                };
            }
            fbs.primePaletteOnly(s, states);
        }
        return s;
    }

    /**
     * P1-I4a: escribir un bloque en (x,y,z). Bypassa ProtoChunk.setBlockState.
     * Devuelve true si se pudo escribir, false si falló (caller hace fallback a vanilla).
     */
    public boolean set(int x, int y, int z, BlockState state) {
        if (closed) return false;
        int sectionIdx = chunk.getSectionIndex(y);
        int cacheIdx = sectionIdx - minSectionY;
        if (cacheIdx < 0 || cacheIdx >= setters.length) {
            return false; // fuera de rango, fallback a vanilla
        }
        LevelChunkSection s = sectionCache[cacheIdx];
        if (s == null) {
            s = getOrCacheSection(y);
            if (s == null) return false;
        }
        FastBlockSetter fbs = setters[cacheIdx];
        if (fbs == null || !fbs.isReady()) {
            return false;
        }
        boolean wrote = fbs.set(x, y, z, state);
        if (!wrote) return false;

        // P1-I4c: tracking de columna → heightmap diferido.
        // Vanilla actualiza el heightmap en cada setBlockState (~6 tipos × 164 bloques
        // por columna × 256 columnas = 251K updates por chunk). heightmap.update() solo
        // SUBE el height si el state es no-aire → el PRIMER no-aire por columna (en orden
        // descendente) define el nuevo top. Detectarlo y actualizar UNA vez por columna.
        if (x != lastColumnX || z != lastColumnZ) {
            lastColumnX = x;
            lastColumnZ = z;
            firstNonAirInColumn = false;
        }
        if (!firstNonAirInColumn && !new VanillaBlockStateRef(state).isAir()) {
            markHeightmapsAt(x, y, z, state);
            firstNonAirInColumn = true;
        }

        return true;
    }

    /**
     * P1-I4c: actualiza TODOS los heightmaps persistidos para esta posición una sola vez.
     * Equivalente al loop vanilla (heightmapsAfter) pero ejecutado UNA vez por columna
     * en lugar de por cada bloque.
     */
    @SuppressWarnings("unchecked")
    private void markHeightmapsAt(int x, int y, int z, BlockState state) {
        if (chunkHeightmapsField == null) {
            recordMarkHeightmaps(false);
            return;
        }
        try {
            Object heightmapsMap = chunkHeightmapsField.get(chunk);
            if (!(heightmapsMap instanceof java.util.Map)) {
                recordMarkHeightmaps(false);
                return;
            }
            java.util.Map<Heightmap.Types, Heightmap> heightmaps =
                    (java.util.Map<Heightmap.Types, Heightmap>) heightmapsMap;

            // Tipos a actualizar vienen del chunk status (mismo que vanilla).
            EnumSet<Heightmap.Types> types = chunk.getPersistedStatus().heightmapsAfter();
            for (Heightmap.Types type : types) {
                Heightmap hm = heightmaps.get(type);
                if (hm != null) {
                    // Vanilla usa section-relative coords (i1, j, k1).
                    int localX = x & 15;
                    int localY = y & 15;
                    int localZ = z & 15;
                    hm.update(localX, y, localZ, state);
                }
            }
            recordMarkHeightmaps(true);
        } catch (Exception e) {
            LOGGER.warn("[SurfaceFastSetter] markHeightmapsAt failed: {}", e.getMessage());
            recordMarkHeightmaps(false);
        }
    }

    /**
     * P1-I4d: aplicar deltas de contadores a las sections tocadas (O(1) por section)
     * en lugar de recalcBlockCounts() (O(N) scan del BitStorage).
     * Si la reflection falla, fallback a recalcBlockCounts.
     */
    public void close() {
        if (closed) return;
        closed = true;
        int cached = 0, applied = 0, recalced = 0;
        for (Integer sectionIdx : touchedSectionIndices) {
            int cacheIdx = sectionIdx - minSectionY;
            if (cacheIdx < 0 || cacheIdx >= setters.length) continue;
            LevelChunkSection s = sectionCache[cacheIdx];
            FastBlockSetter fbs = setters[cacheIdx];
            if (s != null) {
                // FIX BUG PASTO->PIEDRA: si hubo resize de paleta a mitad de surface,
                // los deltas quedaron zerados (refreshStorageFromPalette) -> los counts
                // requieren recalc completo, no aplicar deltas parciales.
                if (fbs != null && fbs.isReady() && !fbs.needsFullRecalc()) {
                    // P1-I4d: aplicar deltas directos. Si falla, applyCountsTo
                    // ya hace fallback interno a recalcBlockCounts.
                    fbs.applyCountsTo(s);
                    applied++;
                    recordApplyDeltas(true);
                } else {
                    // Fallback por si el FastSetter no estǭ listo.
                    s.recalcBlockCounts();
                    recalced++;
                    recordApplyDeltas(false);
                }
            }
            cached++;
        }
        LOGGER.debug("[SurfaceFastSetter] close chunk={} sections cached={} deltas={} recalc={}",
                chunk.getPos(), cached, applied, recalced);
        // FIX BUG W2.6 (detectado 2026-08-24: pasto->piedra en mundos guardados):
        // el bypass escribe SIN pasar por ProtoChunk.setBlockState, que es quien
        // marca el chunk dirty en vanilla. Si el auto-save corria entre NOISE-complete
        // y SURFACE-complete, el archivo quedaba con terreno de piedra puro y los
        // cambios de superficie NUNCA se persistian (dirty ya limpiado por el save).
        chunk.setUnsaved(true);
        recordChunkProcessed();
    }
}