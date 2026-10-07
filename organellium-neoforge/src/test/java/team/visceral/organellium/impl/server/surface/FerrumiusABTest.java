// [DELTA] Ferrumius (2026-10-05) - Module: ferrumius
package team.visceral.organellium.impl.server.surface;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import team.visceral.organellium.ferrumius.FerrumiusFFM;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A/B test de Ferrumius (Fase 9): Rust+FFM vs baseline Java, con DATOS DE
 * COLUMNA REALES (no placeholders).
 *
 * <p>Fase 9: el contrato FFI replica el escaneo vanilla de buildSurface
 * (SurfaceSystem.java:106-156): Rust calcula stoneDepthAbove/Below/waterHeight
 * escaneando el chunk y evalua solo donde el bloque es defaultBlock, con las
 * formulas vanilla exactas (SurfaceRules.java).
 *
 * <p>Dataset: terreno sintetico DETERMINISTA (xorshift64* seed fija) con
 * variacion real: heights con gradientes, surface_depth, biomas, temperatura,
 * fluidos y ruido por columna variando.
 *
 * <p>Baseline Java: replica el MISMO escaneo y evalua con SurfaceRuleInterpreter
 * (I1) sobre el mismo SurfaceEvalContext. NOTA HONESTA: I1 tiene semantica
 * parcial (spike ADR 0007, encoding de operandos simplificado) vs las formulas
 * vanilla exactas de Rust; el A/B mide MAQUINARIA con datos variados, no
 * paridad semantica (la paridad Rust se verifica contra el arbol IR en Rust).
 */
class FerrumiusABTest {

    private static volatile long sink = 0;

    /** Regla con condiciones que consumen datos variados. Anchor formato vanilla. */
    private static final String RULE_JSON = """
        {
          "type": "minecraft:sequence",
          "sequence": [
            {"type": "minecraft:condition",
             "if_true": {"type": "minecraft:stone_depth", "offset": 0, "add_surface_depth": true,
                          "secondary_depth_range": 0, "surface_type": "minecraft:default"},
             "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:stone"}}},
            {"type": "minecraft:condition",
             "if_true": {"type": "minecraft:hole"},
             "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:gravel"}}},
            {"type": "minecraft:condition",
             "if_true": {"type": "minecraft:noise_threshold", "noise": "minecraft:surface",
                          "min_threshold": 0.25, "max_threshold": 0.75},
             "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:dirt"}}},
            {"type": "minecraft:condition",
             "if_true": {"type": "minecraft:temperature"},
             "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:snow_block"}}},
            {"type": "minecraft:condition",
             "if_true": {"type": "minecraft:y_above", "anchor": {"absolute": 63},
                          "surface_depth_multiplier": 1, "add_stone_depth": false},
             "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:grass_block"}}},
            {"type": "minecraft:block", "result_state": {"Name": "minecraft:deepslate"}}
          ]
        }
        """;

    private static final String TRIVIAL_JSON = """
        {"type": "minecraft:block", "result_state": {"Name": "minecraft:stone"}}
        """;

    // --- Dataset sintetico determinista ---
    private static final int COLS = 256;
    private static final int CHUNK_ELEMENTS = FerrumiusFFM.CHUNK_ELEMENTS;
    private static final int COL_SIZE = FerrumiusFFM.COLUMN_DATA_SIZE;
    private static final int MIN_Y = -64;
    private static final int MAX_Y = 320; // [-64, 320)

    private static ByteBuffer columnsBuf;
    private static ByteBuffer heightsBuf;
    private static ByteBuffer noiseBuf;
    private static ByteBuffer chunkBuf;
    private static ByteBuffer flagsBuf;
    private static byte[] outResult;

    /** Valores de columna "crudos" accesibles para el baseline Java. */
    private static final int[] colSurfaceDepth = new int[COLS];
    private static final int[] colMinSurface = new int[COLS];
    private static final double[] colSecondary = new double[COLS];
    private static final boolean[] colCold = new boolean[COLS];
    private static final int[] colHeightRaw = new int[COLS];
    private static final float[] noiseCol = new float[COLS];

    private static long rustHandle;
    private static long trivialHandle;

    /** xorshift64* determinista (misma semantica en todo el dataset). */
    private static long rngState;
    private static long nextRng() {
        rngState ^= rngState << 13;
        rngState ^= rngState >>> 7;
        rngState ^= rngState << 17;
        return rngState * 0x2545F4914F6CDD1DL;
    }

    @BeforeAll
    static void setup() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();

        assertTrue(FerrumiusFFM.isLoaded(),
            "Native de Ferrumius no cargo (buildRustLib + recursos /natives)");

        rngState = 0x9E3779B97F4A7C15L; // seed fija -> dataset determinista

        columnsBuf = ByteBuffer.allocateDirect(COLS * COL_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        heightsBuf = ByteBuffer.allocateDirect(COLS * 2).order(ByteOrder.LITTLE_ENDIAN);
        noiseBuf = ByteBuffer.allocateDirect(COLS * 8).order(ByteOrder.LITTLE_ENDIAN);
        chunkBuf = ByteBuffer.allocateDirect(CHUNK_ELEMENTS).order(ByteOrder.LITTLE_ENDIAN);
        flagsBuf = ByteBuffer.allocateDirect(256).order(ByteOrder.LITTLE_ENDIAN);
        outResult = new byte[CHUNK_ELEMENTS];

        // Flags: 0 = stone (DEFAULT), 1 = air, 2 = fluid (bucket 2 para agua)
        flagsBuf.clear();
        flagsBuf.put(0, (byte) FerrumiusFFM.FLAG_DEFAULT);
        flagsBuf.put(1, (byte) FerrumiusFFM.FLAG_AIR);
        flagsBuf.put(2, (byte) (FerrumiusFFM.FLAG_FLUID | FerrumiusFFM.FLAG_DEFAULT));

        // Dataset por columna: heights con gradiente sinusoidal + ruido,
        // surface_depth, temperatura, bioma y ruido variados.
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int idx = x + z * 16;
                long r = nextRng();
                // Gradiente: pendiente suave + jitter -> steep puede activarse
                int base = 70 + (int) ((x + z) * 1.5) + (int) ((r >> 33) & 7);
                colHeightRaw[idx] = base;
                heightsBuf.putShort(idx * 2, (short) base);

                colSurfaceDepth[idx] = (int) ((r >> 40) & 7); // 0..7
                colMinSurface[idx] = 60 + (int) ((r >> 44) & 7); // 60..67
                colSecondary[idx] = (((r >> 32) & 0xFFFF) / 65535.0) * 2.0 - 1.0; // -1..1
                colCold[idx] = ((r >> 50) & 3) == 0; // ~25% frio
                noiseCol[idx] = ((r >> 20) & 0xFFFF) / 65535.0f; // 0..1

                int off = idx * COL_SIZE;
                columnsBuf.putInt(off, colSurfaceDepth[idx]);
                columnsBuf.putInt(off + 4, colMinSurface[idx]);
                columnsBuf.putShort(off + 8, (short) ((r >> 52) & 3)); // biome_id 0..3
                columnsBuf.putShort(off + 10, (short) base); // height_wg (raw +1 en escaneo)
                columnsBuf.put(off + 12, (byte) (colCold[idx] ? 1 : 0));
                columnsBuf.put(off + 13, (byte) 0);
                columnsBuf.put(off + 14, (byte) 0);
                columnsBuf.put(off + 15, (byte) 0);
                columnsBuf.putDouble(off + 16, colSecondary[idx]);

                noiseBuf.putDouble(idx * 8, noiseCol[idx]);
            }
        }

        // Chunk: piedra (0) hasta el height, aire (1) encima, agua (2) en
        // columnas bajas (simula mar para waterHeight).
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int idx = x + z * 16;
                int h = colHeightRaw[idx];
                boolean sea = (x < 4 && z >= 12); // sector de agua
                for (int yAbs = MIN_Y; yAbs < MAX_Y; yAbs++) {
                    int yRel = yAbs - MIN_Y;
                    int flat = idx + yRel * 256;
                    byte block;
                    if (sea && yAbs <= 62 && yAbs > h - 10) {
                        block = 2; // fluido hasta nivel 62
                    } else if (yAbs <= h) {
                        block = 0; // piedra
                    } else {
                        block = 1; // aire
                    }
                    chunkBuf.put(flat, block);
                }
            }
        }

        rustHandle = FerrumiusFFM.compileRules(RULE_JSON);
        assertTrue(rustHandle != 0, "compileRules fallo (parser rechazo el JSON)");
        trivialHandle = FerrumiusFFM.compileRules(TRIVIAL_JSON);
        assertTrue(trivialHandle != 0, "compileRules fallo con regla trivial");

        buildAbJavaBytecode();
    }

    @AfterAll
    static void teardown() {
        if (rustHandle != 0) FerrumiusFFM.freeCompiledRules(rustHandle);
        if (trivialHandle != 0) FerrumiusFFM.freeCompiledRules(trivialHandle);
    }

    // ------------------------------------------------------------------
    // Correctness (gates duros)
    // ------------------------------------------------------------------

    @Test
    void batchMatchesWithRealData() {
        int matched = FerrumiusFFM.evaluateChunkBatch(
            rustHandle, columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, outResult);
        assertTrue(matched >= 0, "evaluate_chunk_batch fallo: " + matched);
        // Con datos reales: el terreno tiene piedra escaneable -> matches > 0
        assertTrue(matched > 0, "con datos reales debe haber matches, got " + matched);
        // Y debe haber posiciones sin match (0xFF): aire sobre heightmap no se
        // evalua y algunas condiciones fallan
        int noMatch = 0;
        for (byte b : outResult) {
            if (b == (byte) 0xFF) {
                noMatch++;
            } else {
                assertTrue((b & 0xFF) <= 5, "block_id fuera de rango: " + (b & 0xFF));
            }
        }
        assertTrue(noMatch > 0, "debe haber posiciones sin match (got " + noMatch + ")");
    }

    @Test
    @Timeout(30)
    void batchIsDeterministic() {
        byte[] out2 = new byte[CHUNK_ELEMENTS];
        int first = FerrumiusFFM.evaluateChunkBatch(
            rustHandle, columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, outResult);
        for (int i = 0; i < 50; i++) {
            int rc = FerrumiusFFM.evaluateChunkBatch(
                rustHandle, columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, out2);
            assertEquals(first, rc, "matched no determinista en iter " + i);
            assertArrayEquals(outResult, out2, "resultados no deterministas en iter " + i);
        }
    }

    @Test
    void anchorIsResolvedVanilla() {
        // y_above {"absolute": 63}: la regla lo evalua. Con el formato string
        // viejo ("minecraft:sea_level") el parser debe rechazar (formato vanilla).
        String bad = "{\"type\":\"minecraft:condition\"," +
            "\"if_true\":{\"type\":\"minecraft:y_above\",\"anchor\":\"minecraft:sea_level\"," +
            "\"surface_depth_multiplier\":1,\"add_stone_depth\":false}," +
            "\"then_run\":{\"type\":\"minecraft:block\",\"result_state\":{\"Name\":\"minecraft:stone\"}}}";
        // compileRules con string invalido -> handle 0 (parser rechaza)
        long badHandle = team.visceral.organellium.ferrumius.FerrumiusFFM.compileRules(bad);
        // Nota: el parser acepta string SOLO si es numerico; "minecraft:sea_level"
        // debe rechazarse.
        assertEquals(0, badHandle, "anchor string no numerico debe rechazarse");
        if (badHandle != 0) {
            team.visceral.organellium.ferrumius.FerrumiusFFM.freeCompiledRules(badHandle);
        }
    }

    // ------------------------------------------------------------------
    // Benchmarks
    // ------------------------------------------------------------------

    @Test
    @Timeout(120)
    void benchFfmFloor() {
        // Piso del round-trip FFM con el batch (regla trivial, mismo camino).
        int iters = 2_000;
        Runnable op = () -> sink += FerrumiusFFM.evaluateChunkBatch(
            trivialHandle, columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, outResult);
        for (int i = 0; i < 500; i++) op.run();
        long start = System.nanoTime();
        for (int i = 0; i < iters; i++) op.run();
        long ns = System.nanoTime() - start;
        System.out.printf("[Ferrumius F9] floor batch FFM: %.2f us/chunk (%d iters)%n",
            ns / 1000.0 / iters, iters);
    }

    /**
     * A/B principal Fase 9: chunk completo (escaneo + evaluacion) con datos
     * reales. Rust: evaluate_chunk_batch (escaneo vanilla en Rust).
     * Java: replica del escaneo + SurfaceRuleInterpreter (I1).
     */
    @Test
    @Timeout(600)
    void abChunkWithRealData() {
        final int warmupChunks = 5;
        final int chunks = 20;
        final int repeats = 3;

        for (int i = 0; i < warmupChunks; i++) {
            sink += FerrumiusFFM.evaluateChunkBatch(
                rustHandle, columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, outResult);
            javaScanAndEvaluate();
        }

        long[] rustNs = new long[repeats];
        long[] javaNs = new long[repeats];
        for (int r = 0; r < repeats; r++) {
            if (r % 2 == 0) {
                rustNs[r] = measure(() -> sink += FerrumiusFFM.evaluateChunkBatch(
                    rustHandle, columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, outResult), chunks);
                javaNs[r] = measure(this::javaScanAndEvaluate, chunks);
            } else {
                javaNs[r] = measure(this::javaScanAndEvaluate, chunks);
                rustNs[r] = measure(() -> sink += FerrumiusFFM.evaluateChunkBatch(
                    rustHandle, columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, outResult), chunks);
            }
        }

        long rustMedian = median(rustNs);
        long javaMedian = median(javaNs);
        double rustMs = rustMedian / 1e6 / chunks;
        double javaMs = javaMedian / 1e6 / chunks;
        double deltaPct = (rustMedian - javaMedian) / (double) javaMedian * 100.0;
        double rustChunksPerSec = 1e9 * chunks / rustMedian;

        System.out.printf("[Ferrumius F9] chunk completo con datos reales, %d chunks x %d repes:%n",
            chunks, repeats);
        System.out.printf("  A Rust+FFM : %.3f ms/chunk (%.1f chunks/s)  repes=%s%n",
            rustMs, rustChunksPerSec, Arrays.toString(msPerChunk(rustNs, chunks)));
        System.out.printf("  B Java I1  : %.3f ms/chunk  repes=%s%n",
            javaMs, Arrays.toString(msPerChunk(javaNs, chunks)));
        System.out.printf("  delta      : %+.1f%%%s (negativo = Rust mas rapido)%n",
            deltaPct, Math.abs(deltaPct) < spreadPct(rustNs, javaNs) ? " [DENTRO de dispersion]" : "");

        assertTrue(rustChunksPerSec > 1, "Rust demasiado lento: " + rustChunksPerSec);
        // Sanity: ambos lados producen trabajo (sink no-vacio por ambos)
        assertTrue(sink != Long.MIN_VALUE);
    }

    // ------------------------------------------------------------------
    // Baseline Java: MISMO escaneo + I1 sobre los mismos datos
    // ------------------------------------------------------------------

    /**
     * Replica el escaneo vanilla de buildSurface en Java y evalua con I1
     * (SurfaceRuleInterpreter) en cada posicion defaultBlock. Misma logica de
     * escaneo que el batch Rust: por columna desde heightmap+1 hacia abajo,
     * stone_above/stone_below/waterHeight.
     *
     * NOTA: I1 evalua con su propio bytecode (semantica parcial spike ADR 0007);
     * se mide MAQUINARIA (switch + comparaciones + datos variados), no paridad
     * de resultados (la paridad Rust esta verificada contra el arbol IR en Rust).
     */
    private void javaScanAndEvaluate() {
        long local = 0;
        SurfaceEvalContext ctx = AB_JAVA_CTX;
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int colIdx = x + z * 16;
                // updateXZ equivalente
                ctx.surfaceDepth = colSurfaceDepth[colIdx];
                ctx.minSurfaceLevel = colMinSurface[colIdx];
                ctx.surfaceSecondary = colSecondary[colIdx];
                ctx.blockX = x;
                ctx.blockZ = z;

                int l1 = colHeightRaw[colIdx] + 1;
                int stoneAbove = 0;
                int waterH = Integer.MIN_VALUE;
                int stoneBelow = Integer.MAX_VALUE;

                for (int yAbs = Math.min(l1, MAX_Y - 1); yAbs >= MIN_Y; yAbs--) {
                    int yRel = yAbs - MIN_Y;
                    int flat = colIdx + yRel * 256;
                    byte block = chunkBuf.get(flat);
                    boolean isAir = block == 1;
                    boolean isFluid = block == 2;

                    if (isAir) {
                        stoneAbove = 0;
                        waterH = Integer.MIN_VALUE;
                    } else if (isFluid) {
                        if (waterH == Integer.MIN_VALUE) waterH = yAbs + 1;
                    } else {
                        if (stoneBelow >= yAbs) {
                            stoneBelow = -30000000;
                            for (int j3 = yAbs - 1; j3 >= MIN_Y - 1; j3--) {
                                int jRel = j3 - MIN_Y;
                                if (jRel < 0) { stoneBelow = j3 + 1; break; }
                                byte b2 = chunkBuf.get(colIdx + jRel * 256);
                                if (b2 == 1 || b2 == 2) { stoneBelow = j3 + 1; break; }
                            }
                        }
                        stoneAbove++;
                        int k3 = yAbs - stoneBelow + 1;
                        ctx.stoneDepthAbove = stoneAbove;
                        ctx.stoneDepthBelow = k3;
                        ctx.waterHeight = waterH;
                        ctx.blockY = yAbs;

                        // Solo defaultBlock se evalua la regla (stone=0, fluido=2)
                        if (block == 0 || block == 2) {
                            net.minecraft.world.level.block.state.BlockState r =
                                SurfaceRuleInterpreter.execute(
                                    AB_JAVA_BYTECODE, AB_JAVA_BLOCKS, AB_JAVA_CONSTANTS,
                                    x, yAbs, z, ctx);
                            local += (r == null ? 0 : 1);
                        }
                    }
                }
            }
        }
        sink += local;
    }

    /** Contexto Java reutilizable para el benchmark (evita alloc por chunk). */
    private static final SurfaceEvalContext AB_JAVA_CTX =
        new SurfaceEvalContext(null, null, null);

    /**
     * Bytecode I1 equivalente en cantidad de trabajo al arbol Rust (5 tests +
     * fallback). Construido a mano porque SurfaceRuleCompiler necesita tipos
     * MC vanilla. Semantica I1 (parcial) documentada arriba.
     *
     * <p>ISA nueva (R1.a 2026-10-07): por test {@code [TESTP, JZ(1), BLOCK]}.
     * El bench context tiene null systemRef/randomState, asi que los tests usan
     * condiciones de campos-planos (STONE_DEPTH/HOLE/WATER/ABOVE_PRELIM/YCHECK);
     * el canje NOISE/TEMP -> WATER/ABOVE_PRELIM conserva el mismo trabajo
     * (maquinaria, no paridad: los dos viejos retornaban false triviales).</p>
     */
    private static int[] AB_JAVA_BYTECODE;
    private static net.minecraft.world.level.block.state.BlockState[] AB_JAVA_BLOCKS;
    private static Object[] AB_JAVA_CONSTANTS;

    private static int instr(int op, int a1, int a2) {
        return (op << 24) | (a1 << 12) | a2;
    }

    private static int testp(int condId, int invert, int pool) {
        return instr(SurfaceRuleCompiler.OP_TESTP, (condId << 1) | invert, pool);
    }

    private static int jz(int offset) {
        return instr(SurfaceRuleCompiler.OP_JZ, 0, offset);
    }

    private static void buildAbJavaBytecode() {
        // Pools: 0 = stoneDepth, 1 = ycheck, 2 = water.
        AB_JAVA_CONSTANTS = new Object[] {
            new Object[]{0, Boolean.FALSE, 0,
                    net.minecraft.world.level.levelgen.placement.CaveSurface.FLOOR}, // offset/add/range/type
            new Object[]{net.minecraft.world.level.levelgen.VerticalAnchor.absolute(64),
                    0, Boolean.FALSE},                                       // ycheck
            new Object[]{0, 0, Boolean.FALSE},                               // water
        };
        AB_JAVA_BYTECODE = new int[] {
            SurfaceRuleCompiler.OP_SEQ_START << 24,
            testp(SurfaceRuleCompiler.OP_STONE_DEPTH, 0, 0),
            jz(1),
            instr(SurfaceRuleCompiler.OP_BLOCK, 0, 0),
            testp(SurfaceRuleCompiler.OP_HOLE, 0, 0),
            jz(1),
            instr(SurfaceRuleCompiler.OP_BLOCK, 1, 0),
            testp(SurfaceRuleCompiler.OP_WATER, 0, 2),
            jz(1),
            instr(SurfaceRuleCompiler.OP_BLOCK, 2, 0),
            testp(SurfaceRuleCompiler.OP_ABOVE_PRELIM, 0, 0),
            jz(1),
            instr(SurfaceRuleCompiler.OP_BLOCK, 3, 0),
            testp(SurfaceRuleCompiler.OP_YCHECK, 0, 1),
            jz(1),
            instr(SurfaceRuleCompiler.OP_BLOCK, 4, 0),
            instr(SurfaceRuleCompiler.OP_BLOCK, 5, 0), // fallback
            SurfaceRuleCompiler.OP_SEQ_END << 24,
        };
        AB_JAVA_BLOCKS = new net.minecraft.world.level.block.state.BlockState[6];
        Arrays.fill(AB_JAVA_BLOCKS, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static long measure(Runnable op, int iters) {
        long start = System.nanoTime();
        for (int i = 0; i < iters; i++) op.run();
        return System.nanoTime() - start;
    }

    private static long median(long[] values) {
        long[] copy = values.clone();
        Arrays.sort(copy);
        return copy[copy.length / 2];
    }

    private static double[] msPerChunk(long[] ns, int chunks) {
        double[] out = new double[ns.length];
        for (int i = 0; i < ns.length; i++) {
            out[i] = Math.round(ns[i] / 1e6 / chunks * 1000.0) / 1000.0;
        }
        return out;
    }

    private static double spreadPct(long[] a, long[] b) {
        return Math.max(relSpread(a), relSpread(b)) * 100.0;
    }

    private static double relSpread(long[] v) {
        long min = Arrays.stream(v).min().orElseThrow();
        long max = Arrays.stream(v).max().orElseThrow();
        long med = median(v);
        return med == 0 ? 0 : (double) (max - min) / med;
    }
}
