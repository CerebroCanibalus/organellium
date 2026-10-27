// [DELTA] Ribosoma Fase 1 (ADR 0011): puente OreFeature.doPlace -> Rust.
package team.visceral.organellium.ribosome;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.BulkSectionAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import net.minecraft.world.level.WorldGenLevel;

/**
 * Ejecuta la parte computacional de {@code OreFeature.doPlace} en Rust para
 * configs ELEGIBLES (discard == 0 y todos los targets TagMatchTest), con la
 * semantica exacta de vanilla:
 *
 * <ul>
 *   <li>Node-gen (lineas 77-88) replica en Java con el MISMO RandomSource ->
 *       la secuencia de RNG del stream compartido queda intacta.</li>
 *   <li>Los tests (state.is(tag)) corren en Rust con bitsets exportados
 *       (OreTagTables).</li>
 *   <li>ensureCanWrite replicado con el mismo criterio (chessboard radius,
 *       upgrade bounds) usando el chunk central via accessor.</li>
 *   <li>Lecturas con BulkSectionAccess (lifecycle acquire/release identico)
 *       y escrituras con section.setBlockState(..., false) - el mismo estilo
 *       crudo de vanilla (sin heightmap).</li>
 * </ul>
 */
public final class OreRustBridge {

    private OreRustBridge() {}

    /** Estado por doPlace: bulk vivo + cache de block ids. */
    private static final class Call {
        final WorldGenLevel level;
        final BulkSectionAccess bulk;
        final BlockPos.MutableBlockPos mut = new BlockPos.MutableBlockPos();

        Call(WorldGenLevel level) {
            this.level = level;
            this.bulk = new BulkSectionAccess(level);
        }

        int read(int count, MemorySegment pos, MemorySegment out) {
            for (int i = 0; i < count; i++) {
                int x = pos.get(ValueLayout.JAVA_INT, i * 12L);
                int y = pos.get(ValueLayout.JAVA_INT, i * 12L + 4);
                int z = pos.get(ValueLayout.JAVA_INT, i * 12L + 8);
                mut.set(x, y, z);
                LevelChunkSection sec = bulk.getSection(mut);
                int id = -1;
                if (sec != null) {
                    id = blockId(sec.getBlockState(x & 15, y & 15, z & 15));
                }
                out.set(ValueLayout.JAVA_INT, i * 4L, id);
            }
            return count;
        }

        void close() {
            bulk.close();
        }
    }

    /** state -> block id (estados canonicos; mapa plana y concurrente). */
    private static final ConcurrentHashMap<BlockState, Integer> BLOCK_IDS = new ConcurrentHashMap<>();

    private static int blockId(BlockState st) {
        Integer id = BLOCK_IDS.get(st);
        if (id == null) {
            id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getId(st.getBlock());
            BLOCK_IDS.put(st, id);
        }
        return id;
    }

    /** Scratch nativo por thread (arena global, crece bajo demanda). */
    private static final class Scratch {
        MemorySegment nodes;
        MemorySegment tagData;
        MemorySegment tagPtrs;
        MemorySegment out;
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private static MemorySegment ensure(MemorySegment cur, long bytes) {
        if (cur != null && cur.byteSize() >= bytes) {
            return cur;
        }
        return Arena.global().allocate(bytes, 8);
    }

    /** Clase elegible Fase 1: descartes == 0 y todos los targets TagMatchTest. */
    public static boolean eligible(OreConfiguration config) {
        if (config.discardChanceOnAirExposure != 0.0F) {
            return false;
        }
        if (!OreRustFFM.isAvailable()) {
            return false;
        }
        return OreTagTables.exportable(config);
    }

    /** Corre doPlace en Rust; lanza en cualquier error (el mixin cae a vanilla). */
    public static boolean run(WorldGenLevel level, RandomSource random, OreConfiguration config,
            double d0, double d1, double d2, double d3, double d4, double d5,
            int k, int l, int i1, int j1, int k1) throws Throwable {
        if (!(level instanceof WorldGenRegion wgr)) {
            throw new IllegalStateException("doPlace fuera de WorldGenRegion");
        }

        // --- Node-gen: mirror EXACTO de vanilla lineas 77-88 (con RNG) ---
        int size = config.size;
        Scratch s = SCRATCH.get();
        long nodeBytes = (long) size * 4 * Long.BYTES;
        s.nodes = ensure(s.nodes, nodeBytes);
        for (int n = 0; n < size; n++) {
            float f = (float) n / (float) size;
            double a = Mth.lerp((double) f, d0, d1);
            double b = Mth.lerp((double) f, d4, d5);
            double c = Mth.lerp((double) f, d2, d3);
            double r = random.nextDouble() * (double) size / 16.0;
            double w = ((double) (Mth.sin((float) Math.PI * f) + 1.0F) * r + 1.0) / 2.0;
            s.nodes.set(ValueLayout.JAVA_DOUBLE, (n * 4) * 8L, a);
            s.nodes.set(ValueLayout.JAVA_DOUBLE, (n * 4 + 1) * 8L, b);
            s.nodes.set(ValueLayout.JAVA_DOUBLE, (n * 4 + 2) * 8L, c);
            s.nodes.set(ValueLayout.JAVA_DOUBLE, (n * 4 + 3) * 8L, w);
        }

        // --- Centro de la region + estado de upgrade (ensureCanWrite) ---
        // API publica: getChunk(center) devuelve el chunk central (mismo
        // acceso que vanilla hace con su campo privado center). NO se usa
        // cast a clase-mixin: ModLauncher rechaza cargar mixin classes como
        // clases normales (NoClassDefFoundError "is invalid").
        var cpos = wgr.getCenter();
        ChunkAccess center = wgr.getChunk(cpos.x, cpos.z);
        boolean upgrading = center.isUpgrading();
        int genMin = center.getHeightAccessorForGeneration().getMinBuildHeight();
        int genMax = center.getHeightAccessorForGeneration().getMaxBuildHeight();

        // --- Tablas de tag -> segmento nativo + ptrs ---
        var targets = config.targetStates;
        int tc = targets.size();
        int blockCount = net.minecraft.core.registries.BuiltInRegistries.BLOCK.size();
        long words = (blockCount + 63) >> 6;
        s.tagData = ensure(s.tagData, (long) tc * words * Long.BYTES);
        for (int t = 0; t < tc; t++) {
            long[] tab = OreTagTables.tableFor(targets.get(t).target);
            if (tab == null) {
                throw new IllegalStateException("target no exportable");
            }
            for (int w = 0; w < tab.length; w++) {
                s.tagData.set(ValueLayout.JAVA_LONG, (t * words + w) * 8L, tab[w]);
            }
        }
        s.tagPtrs = ensure(s.tagPtrs, (long) tc * 8);
        for (int t = 0; t < tc; t++) {
            s.tagPtrs.set(ValueLayout.ADDRESS, t * 8L,
                s.tagData.asSlice(t * words * Long.BYTES, words * Long.BYTES));
        }

        // --- out: cap = bits del bitset (j1*j1*k1) + margen ---
        long outCap = Math.max(16L, (long) j1 * j1 * k1 + 8L);
        s.out = ensure(s.out, outCap * 4L * Integer.BYTES);

        // --- Invoke con bulk vivo ---
        Call call = new Call(level);
        try {
            int wc = OreRustFFM.oreDoPlace(
                    size, s.nodes,
                    k, l, i1, j1, k1,
                    cpos.x, cpos.z, 1,
                    level.getMinBuildHeight(), level.getMaxBuildHeight(),
                    upgrading, genMin, genMax,
                    s.tagPtrs, tc, blockCount,
                    call::read,
                    s.out, (int) outCap);
            if (wc < 0) {
                throw new IllegalStateException("ore_do_place devolvio " + wc);
            }

            // --- Escrituras: mismo estilo que vanilla (seccion directa) ---
            for (int w = 0; w < wc; w++) {
                int x = s.out.get(ValueLayout.JAVA_INT, w * 16L);
                int y = s.out.get(ValueLayout.JAVA_INT, w * 16L + 4);
                int z = s.out.get(ValueLayout.JAVA_INT, w * 16L + 8);
                int t = s.out.get(ValueLayout.JAVA_INT, w * 16L + 12);
                call.mut.set(x, y, z);
                LevelChunkSection sec = call.bulk.getSection(call.mut);
                if (sec == null) {
                    continue;
                }
                sec.setBlockState(x & 15, y & 15, z & 15, targets.get(t).state, false);
            }
            return wc > 0;
        } finally {
            call.close();
        }
    }

    /** Para diagnostics. */
    public static int blockIdCacheSize() {
        return BLOCK_IDS.size();
    }
}
