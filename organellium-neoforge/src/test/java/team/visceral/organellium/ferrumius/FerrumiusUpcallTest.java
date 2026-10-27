// [DELTA] Ferrumius (2026-10-06) - Module: ferrumius
package team.visceral.organellium.ferrumius;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.ferrumius.FerrumiusFFM.SurfaceContextProvider;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Fase 9b-G (contrato v2): upcalls LazyY Java <-> Rust.
 *
 * <p>Vanilla resuelve biome ({@code BiomeCondition}), temperature
 * ({@code TemperatureHelperCondition}) y el random del gradiente
 * ({@code VerticalGradientCondition}) POR POSICION en Context.updateY; los tres
 * son LazyY en la regla overworld real (39 + 1 + 2 nodos - verificado contra
 * data/minecraft/worldgen/noise_settings/overworld.json). Este test verifica:</p>
 * <ol>
 *   <li>biome/temperature via {@code column_context} con coordenadas ABSOLUTAS
 *       (chunk origin + local) y mapa de biomas de MC en compile_rules;</li>
 *   <li>gradiente end-to-end: anchors resueltos + random posicional + getters
 *       FFI (gradientCount/gradientName) para las PositionalRandomFactory;</li>
 *   <li>fallback sin upcalls = contrato Fase 9 intacto (compat).</li>
 * </ol>
 */
class FerrumiusUpcallTest {

    private static final int COLS = 256;
    private static final int CHUNK_ELEMENTS = FerrumiusFFM.CHUNK_ELEMENTS;
    private static final int ORIGIN_X = 500;
    private static final int ORIGIN_Z = 600;
    private static final int HEIGHT_RAW = 319; // escanea y_abs [319..-64] = 384 alturas

    private static final String BIOME_RULE = """
        {"type": "minecraft:condition",
         "if_true": {"type": "minecraft:biome", "biome_is": ["minecraft:plains"]},
         "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:stone"}}}
        """;

    private static final String GRADIENT_RULE = """
        {"type": "minecraft:condition",
         "if_true": {"type": "minecraft:vertical_gradient",
             "random_name": "minecraft:bedrock_floor",
             "true_at_and_below": {"above_bottom": 0},
             "false_at_and_above": {"above_bottom": 5}},
         "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:bedrock"}}}
        """;

    private static final String TEMPERATURE_RULE = """
        {"type": "minecraft:condition",
         "if_true": {"type": "minecraft:temperature"},
         "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:snow_block"}}}
        """;

    private static ByteBuffer columnsBuf;
    private static ByteBuffer heightsBuf;
    private static ByteBuffer noiseBuf;
    private static ByteBuffer chunkBuf;
    private static ByteBuffer flagsBuf;
    private static byte[] out;

    @BeforeAll
    static void setup() {
        assertTrue(FerrumiusFFM.isLoaded(),
            "Native de Ferrumius no cargo (buildRustLib + recursos /natives)");

        columnsBuf = ByteBuffer.allocateDirect(COLS * FerrumiusFFM.COLUMN_DATA_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN);
        heightsBuf = ByteBuffer.allocateDirect(COLS * 2).order(ByteOrder.LITTLE_ENDIAN);
        noiseBuf = ByteBuffer.allocateDirect(COLS * 8).order(ByteOrder.LITTLE_ENDIAN);
        chunkBuf = ByteBuffer.allocateDirect(CHUNK_ELEMENTS).order(ByteOrder.LITTLE_ENDIAN);
        flagsBuf = ByteBuffer.allocateDirect(256).order(ByteOrder.LITTLE_ENDIAN);
        out = new byte[CHUNK_ELEMENTS];

        // Columnas: heightmap 319, resto por defecto (biome/cold los pone el upcall)
        for (int i = 0; i < COLS; i++) {
            int off = i * FerrumiusFFM.COLUMN_DATA_SIZE;
            columnsBuf.putInt(off, 0);                     // surface_depth
            columnsBuf.putInt(off + 4, 63);                // min_surface_level
            columnsBuf.putShort(off + 8, (short) 0);       // biome_id (legacy)
            columnsBuf.putShort(off + 10, (short) HEIGHT_RAW); // height_wg
            columnsBuf.put(off + 12, (byte) 0);            // temperature_cold (legacy)
            columnsBuf.put(off + 13, (byte) 0);
            columnsBuf.put(off + 14, (byte) 0);
            columnsBuf.put(off + 15, (byte) 0);
            columnsBuf.putDouble(off + 16, 0.0);           // surface_secondary
            heightsBuf.putShort(i * 2, (short) HEIGHT_RAW);
        }
        // Chunk todo default-block (id 0 = stone)
        for (int i = 0; i < CHUNK_ELEMENTS; i++) {
            chunkBuf.put(i, (byte) 0);
        }
        for (int i = 0; i < 256; i++) {
            flagsBuf.put(i, (byte) 0);
        }
        flagsBuf.put(0, (byte) FerrumiusFFM.FLAG_DEFAULT);
    }

    @AfterAll
    static void teardown() {
        FerrumiusFFM.setSurfaceContextProvider(null);
    }

    @Test
    void biomeUpcallUsesAbsoluteCoordinatesAndMcRegistryIds() {
        long h = FerrumiusFFM.compileRules(BIOME_RULE, "{\"minecraft:plains\": 7}");
        assertNotEquals(0, h, "mapa de biomas completo debe compilar");

        // Mapa incompleto (plains ausente) -> handle 0 (caller cae a vanilla)
        assertEquals(0, FerrumiusFFM.compileRules(BIOME_RULE, "{\"minecraft:desert\": 3}"),
            "bioma de la regla ausente del mapa -> handle 0");
        // Sin mapa -> modo interno (compat Fase 9)
        long legacy = FerrumiusFFM.compileRules(BIOME_RULE);
        assertNotEquals(0, legacy, "modo interno sigue funcionando");

        AtomicReference<int[]> first = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        FerrumiusFFM.setSurfaceContextProvider(new SurfaceContextProvider() {
            @Override
            public long columnContext(int x, int y, int z) {
                if (calls.getAndIncrement() == 0) {
                    first.set(new int[]{x, y, z});
                }
                return 7L | (1L << 16); // biome plains (7), cold=1
            }

            @Override
            public float gradientRandom(int x, int y, int z, int gradientId) {
                return 1.0f;
            }
        });

        int matched = FerrumiusFFM.evaluateChunkBatchWithUpcalls(h, ORIGIN_X, ORIGIN_Z,
            columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, out);
        assertEquals(CHUNK_ELEMENTS, matched, "biome 7 via upcall matchea todo");

        assertNotNull(first.get(), "el upcall debe haberse llamado");
        assertEquals(ORIGIN_X, first.get()[0], "X ABSOLUTO (chunk origin + local)");
        assertEquals(ORIGIN_Z, first.get()[2], "Z ABSOLUTO");
        assertEquals(HEIGHT_RAW, first.get()[1], "primer y = top del escaneo");

        // Biome id fuera de biome_is -> 0 matches
        FerrumiusFFM.setSurfaceContextProvider(new SurfaceContextProvider() {
            @Override
            public long columnContext(int x, int y, int z) {
                return 9L; // no esta en ["minecraft:plains"]
            }

            @Override
            public float gradientRandom(int x, int y, int z, int gradientId) {
                return 1.0f;
            }
        });
        int matched2 = FerrumiusFFM.evaluateChunkBatchWithUpcalls(h, ORIGIN_X, ORIGIN_Z,
            columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, out);
        assertEquals(0, matched2, "biome 9 no esta en biome_is");
        for (byte b : out) {
            assertEquals((byte) 0xFF, b, "sin match = 0xFF");
        }

        FerrumiusFFM.freeCompiledRules(h);
        FerrumiusFFM.freeCompiledRules(legacy);
    }

    @Test
    void gradientAnchorsRandomAndNameGetters() {
        long h = FerrumiusFFM.compileRules(GRADIENT_RULE);
        assertNotEquals(0, h);

        // Getters FFI: Java resuelve PositionalRandomFactory por nombre
        assertEquals(1, FerrumiusFFM.gradientCount(h), "un gradiente");
        assertEquals("minecraft:bedrock_floor", FerrumiusFFM.gradientName(h, 0));
        assertNull(FerrumiusFFM.gradientName(h, 1), "OOB -> null");

        // Anclas: above_bottom 0 -> i=-64; above_bottom 5 -> j=-59 (vanilla
        // VerticalAnchor: min_y + offset). Escaneo y_abs [319..-64].
        final float[] random = {1.0f};
        FerrumiusFFM.setSurfaceContextProvider(new SurfaceContextProvider() {
            @Override
            public long columnContext(int x, int y, int z) {
                return 0L;
            }

            @Override
            public float gradientRandom(int x, int y, int z, int gradientId) {
                assertEquals(0, gradientId, "gradient_id = indice FFI");
                return random[0];
            }
        });

        // random=1.0: nunca < d0 (d0 <= 1) -> solo y <= -64 -> 256 posiciones
        int m1 = FerrumiusFFM.evaluateChunkBatchWithUpcalls(h, 0, 0,
            columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, out);
        assertEquals(256, m1, "solo y=-64 (y<=i) con random=1.0");

        // random=0.0: rama media true -> y en [-64..-60] = 5 * 256
        random[0] = 0.0f;
        int m2 = FerrumiusFFM.evaluateChunkBatchWithUpcalls(h, 0, 0,
            columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, out);
        assertEquals(5 * 256, m2, "anchors resueltos: -64..-60 true, >=-59 false");

        // Sin upcalls (contrato Fase 9): placeholder true -> todo el escaneo
        int m3 = FerrumiusFFM.evaluateChunkBatch(h,
            columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, out);
        assertEquals(CHUNK_ELEMENTS, m3, "fallback sin upcall = true (compat)");

        FerrumiusFFM.freeCompiledRules(h);
    }

    @Test
    void temperaturePerPositionViaUpcallAndLegacyFallback() {
        long h = FerrumiusFFM.compileRules(TEMPERATURE_RULE);
        assertNotEquals(0, h);

        // Legacy (sin upcall): cold=0 por columna -> 0 matches (contrato Fase 9)
        int mLegacy = FerrumiusFFM.evaluateChunkBatch(h,
            columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, out);
        assertEquals(0, mLegacy, "legacy: temperature_cold=0 -> sin match");

        // Upcall: cold=1 por posicion -> todo matchea
        FerrumiusFFM.setSurfaceContextProvider(new SurfaceContextProvider() {
            @Override
            public long columnContext(int x, int y, int z) {
                return 1L << 16; // cold=1, biome 0
            }

            @Override
            public float gradientRandom(int x, int y, int z, int gradientId) {
                return 1.0f;
            }
        });
        int mUpcall = FerrumiusFFM.evaluateChunkBatchWithUpcalls(h, 0, 0,
            columnsBuf, noiseBuf, 1, heightsBuf, chunkBuf, flagsBuf, out);
        assertEquals(CHUNK_ELEMENTS, mUpcall, "upcall cold=1 -> todas las posiciones");

        FerrumiusFFM.freeCompiledRules(h);
    }

    /**
     * Fase 9b-G: tablas FFI exportadas — ruido con id DENSO (stride noise_id*256
     * exigia ids 0-based; el next_id compartido lo rompia con la regla real) y
     * bloques con Properties preservadas (11 result_state del overworld).
     */
    @Test
    void tablesExposedByFfi() {
        String rule = """
            {"type": "minecraft:sequence", "sequence": [
              {"type": "minecraft:condition",
               "if_true": {"type": "minecraft:noise_threshold", "noise": "minecraft:temperature",
                            "min_threshold": 0.2, "max_threshold": 0.8},
               "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:grass_block",
                            "Properties": {"snowy": "true"}}}},
              {"type": "minecraft:block", "result_state": {"Name": "minecraft:stone"}}
            ]}
            """;
        long h = FerrumiusFFM.compileRules(rule);
        assertNotEquals(0, h);

        // Ruido: id 0 denso -> noiseBuf[0*256...] es esta fila
        assertEquals(1, FerrumiusFFM.noiseCount(h), "un noise en la regla");
        assertEquals("minecraft:temperature", FerrumiusFFM.noiseName(h, 0));
        assertNull(FerrumiusFFM.noiseName(h, 1), "OOB -> null");

        // Bloques densos en orden de primera aparicion, Properties intactas
        assertEquals(2, FerrumiusFFM.blockCount(h));
        assertEquals("minecraft:grass_block", FerrumiusFFM.blockName(h, 0));
        assertEquals("snowy=true", FerrumiusFFM.blockProps(h, 0));
        assertEquals("minecraft:stone", FerrumiusFFM.blockName(h, 1));
        assertEquals("", FerrumiusFFM.blockProps(h, 1));
        assertNull(FerrumiusFFM.blockName(h, 2), "OOB -> null");

        FerrumiusFFM.freeCompiledRules(h);
    }
}
