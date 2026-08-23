package team.visceral.organellium.impl.server;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
// [DELTA] — P1 SUPERFICIE: bypass setBlockState (I4-a+b inicial).
public final class SurfaceFastSetter {
    private static final Logger LOGGER = LoggerFactory.getLogger("SurfaceFastSetter");

    // Runtime kill switch: -Dorganellium.fastsetter=false desactiva el bypass.
    private static final boolean ENABLED = Boolean.parseBoolean(
            System.getProperty("organellium.fastsetter", "true"));

    // ThreadLocal: solo activo en thread que ejecuta buildSurface en SURFACE phase.
    private static final ThreadLocal<SurfaceFastSetter> ACTIVE = new ThreadLocal<>();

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
        if (!ENABLED) return null;
        SurfaceFastSetter s = new SurfaceFastSetter(chunk);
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

    // Estado del setter (un chunk por thread)
    private final ChunkAccess chunk;
    private final int minSectionY;
    private final int maxSectionY; // exclusive
    // P1-I4e: cache de LevelChunkSection por sección. Cero llamadas a getSection() por bloque.
    private final LevelChunkSection[] sectionCache;
    // Set de sections tocadas, para recalcBlockCounts al cerrar (P1-I4d).
    private final Set<Integer> touchedSectionIndices = new HashSet<>();
    // FastBlockSetter reusado por sección (creado en getOrCreate).
    private final FastBlockSetter[] setters;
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
        // Pre-inicializar FastBlockSetter con un estado placeholder (stone por defecto).
        // Cada section puede tener un default distinto — el mixin lo setea via initFor().
        FastBlockSetter fbs = new FastBlockSetter();
        setters[cacheIdx] = fbs;
        if (s != null) {
            // Inicializar con defaultBlock genérico (STONE) — el priming genérico se
            // hace al primer set() de cualquier state; el cache state→id evita
            // resizes después.
            fbs.init(s, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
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
        return fbs.set(x, y, z, state);
    }

    /**
     * P1-I4d: recalcBlockCounts en todas las sections tocadas.
     * Llamar UNA VEZ al final del fill de SURFACE para ese chunk.
     */
    public void close() {
        if (closed) return;
        closed = true;
        int cached = 0, recalced = 0;
        for (Integer sectionIdx : touchedSectionIndices) {
            int cacheIdx = sectionIdx - minSectionY;
            if (cacheIdx < 0 || cacheIdx >= setters.length) continue;
            LevelChunkSection s = sectionCache[cacheIdx];
            if (s != null) {
                s.recalcBlockCounts();
                recalced++;
            }
            cached++;
        }
        LOGGER.debug("[SurfaceFastSetter] close chunk={} sections cached={} recalc={}",
                chunk.getPos(), cached, recalced);
    }
}