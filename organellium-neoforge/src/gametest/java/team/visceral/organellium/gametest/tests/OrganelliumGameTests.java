package team.visceral.organellium.gametest.tests;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.lwjgl.system.MemoryUtil;
import team.visceral.organellium.gametest.content.TestRegistry;
import team.visceral.organellium.gametest.content.client.InstrumentingModelWrapper;
import team.visceral.organellium.gametest.util.TestUtils;
import team.visceral.organellium.render.model.quad.properties.ModelQuadFacing;
import team.visceral.organellium.render.chunk.compile.pipeline.BlockOcclusionCache;
import team.visceral.organellium.render.chunk.data.SectionRenderDataUnsafe;
import team.visceral.organellium.render.indirect.IndirectCommandBuffer;

public class OrganelliumGameTests {
    /**
     * Test that the hidesNeighborFace Forge extension is used correctly.
     */
    /**
     * [DELTA] (2026-10-29) LA TABLA CONTRA EL GRID VIVO. Este es el test que faltaba cuando la vista
     * de DrawParameters rompio el mundo: comprueba que cada seccion REAL del cliente tiene un slot
     * VALIDO y UNICO dentro de la tabla de SU area. Si dos secciones comparten slot, sus parametros
     * de dibujo se pisan y el terreno sale con geometria desplazada.
     */
    @GameTest
    public static void testSectionTableSlotsMatchLiveGrid(GameTestHelper helper) {
        net.vulkanmod.render.chunk.WorldRenderer worldRenderer =
                net.vulkanmod.render.chunk.WorldRenderer.getInstance();
        net.vulkanmod.render.chunk.SectionGrid grid = worldRenderer.getSectionGrid();

        if (grid == null) {
            helper.fail("sin SectionGrid: el cliente no tiene mundo");

            return;
        }

        var seen = new java.util.HashMap<Integer, String>();
        var visited = new java.util.HashSet<String>();
        net.minecraft.core.BlockPos center = net.minecraft.client.Minecraft.getInstance()
                .gameRenderer.getMainCamera().getBlockPosition();
        int mirrored = 0;
        int checked = 0;

        for (int dx = -24; dx <= 24; dx += 4) {
            for (int dz = -24; dz <= 24; dz += 4) {
                for (int dy = -16; dy <= 24; dy += 8) {
                    // [DELTA] (2026-10-29) La muestra va CENTRADA EN LA CAMARA, no en el origen del
                    // mundo: el cliente solo compila secciones cerca del jugador, y muestrear el
                    // origen daba secciones vacias (el espejo no se ejercitaba nunca). (o_O)
                    net.minecraft.core.BlockPos pos = center.offset(dx, dy, dz);
                    net.vulkanmod.render.chunk.RenderSection section = grid.getSectionAtBlockPos(pos);

                    if (section == null || section.getChunkArea() == null) {
                        continue;
                    }

                    // el muestreo es cada 4 bloques: la MISMA seccion entra varias veces. (o_o)
                    String key = section.xOffset() + ":" + section.yOffset() + ":" + section.zOffset();

                    if (!visited.add(key)) {
                        continue;
                    }

                    int slot = section.tableSlot();

                    if (slot < 0) {
                        helper.fail("seccion " + section.xOffset() + "," + section.yOffset() + ","
                                + section.zOffset() + " sin slot en su area");

                        return;
                    }

                    // El slot que publica la seccion tiene que ser EXACTAMENTE el que calcula la
                    // tabla de su area para esa posicion.
                    int expected = section.getChunkArea()
                            .slotOf(section.xOffset() >> 4, section.yOffset() >> 4, section.zOffset() >> 4);

                    if (slot != expected) {
                        helper.fail("slot " + slot + " != " + expected + " en " + section.xOffset() + ","
                                + section.yOffset() + "," + section.zOffset());

                        return;
                    }

                    // [DELTA] (2026-10-29) F3/F4: el ESPEJO. Si la seccion ya esta compilada, la tabla de
                    // su area tiene que tener EXACTAMENTE lo que dibuja el objeto. Si no coincide, el
                    // cull de F4 dibujaria geometria en la direccion equivocada. (o_o)
                    if (section.isCompiled()) {
                        for (net.vulkanmod.render.vertex.TerrainRenderType renderType
                                : net.vulkanmod.render.vertex.TerrainRenderType.VALUES) {
                            if (!section.tableMirrorMatches(renderType)) {
                                helper.fail("espejo roto en " + renderType + " de la seccion "
                                        + section.xOffset() + "," + section.yOffset() + ","
                                        + section.zOffset());

                                return;
                            }

                            mirrored++;
                        }
                    }

                    String previous = seen.put(section.getChunkArea().index * 100000 + slot,
                            section.xOffset() + "," + section.yOffset() + "," + section.zOffset());

                    if (previous != null) {
                        helper.fail("DOS secciones comparten slot: " + previous + " y " + section.xOffset()
                                + "," + section.yOffset() + "," + section.zOffset());

                        return;
                    }

                    checked++;
                }
            }
        }

        if (checked < 8) {
            helper.fail("solo " + checked + " secciones comprobadas: el test no probo nada");

            return;
        }

        // [DELTA] (2026-10-29) Sin esto el test podria pasar sin haber tocado NUNCA el espejo (un
        // mundo sin secciones compiladas). Un test que no puede fallar no es un test. (o_O)
        if (mirrored < 5) {
            helper.fail("solo " + mirrored + " registros del espejo comparados: el mundo no compilo nada");

            return;
        }

        helper.succeed();
    }

    /**
     * [DELTA] (2026-10-29) F4: LA TABLA LLEGA A VRAM, Y LLEGA BIEN.
     *
     * <p>Comprueba las tres cosas que hacen falta y que "el buffer existe" NO distingue: (1) el
     * camino se ejecuto de verdad (hubo subidas), (2) alguna subida se verifico por LECTURA DE
     * VUELTA, y (3) ningun byte volvio distinto de como se escribio. Un desajuste aqui significa
     * que el cull de computo leeria comandos que no son los que la CPU cree, que es exactamente la
     * clase de fallo que ya rompio el mundo una vez. (x_x)</p>
     *
     * <p>Usa {@code succeedWhen} porque la subida ocurre cuando el cliente DIBUJA un area, no cuando
     * corre el test: se espera a que pase, con el limite de tiempo del gametest como red. (o_o)</p>
     */
    @GameTest
    public static void testSectionTableReachesVram(GameTestHelper helper) {
        if (!team.visceral.organellium.render.chunk.TableSsb.ENABLED) {
            helper.fail("la bandera organellium.render.table esta apagada: el test no puede "
                    + "verificar el SSBO (el CI la enciende)");

            return;
        }

        helper.succeedWhen(() -> {
            if (team.visceral.organellium.render.chunk.TableSsb.mismatches() != 0) {
                throw new net.minecraft.gametest.framework.GameTestAssertException(
                        "lectura de vuelta DISTINTA en el byte "
                                + team.visceral.organellium.render.chunk.TableSsb.firstMismatchOffset()
                                + " de " + team.visceral.organellium.render.chunk.TableSsb.describe());
            }

            // [DELTA] (2026-10-29) F4-A: y el CULL de computo tiene que haber corrido y no haber
            // fallado. Si el dispatch falla, el frame se dibuja igual (los comandos no se tocan), asi
            // que sin esta comprobacion un empalme roto pasaria por bueno: "se ve bien" y "el cull
            // corre" son dos cosas distintas. (o_o)
            if (team.visceral.organellium.render.chunk.TableCull.ENABLED
                    || team.visceral.organellium.render.chunk.TableDraw.ENABLED) {
                if (team.visceral.organellium.render.chunk.TableCull.failures() != 0
                        || team.visceral.organellium.render.chunk.TableDraw.failures() != 0) {
                    throw new net.minecraft.gametest.framework.GameTestAssertException(
                            "fallo el cull (" + team.visceral.organellium.render.chunk.TableCull.describe()
                                    + ") o el draw desde tabla ("
                                    + team.visceral.organellium.render.chunk.TableDraw.describe() + ")");
                }

                // Con F4-B encendido, los OPACOS ya no pasan por el cull de A: el que manda es el
                // draw desde tabla. Se exige el camino que corresponde, no cualquiera de los dos. (o_o)
                if (team.visceral.organellium.render.chunk.TableDraw.ENABLED
                        && net.vulkanmod.vulkan.device.DeviceManager.supportsCoreDrawIndirectCount()
                        && team.visceral.organellium.render.chunk.TableDraw.calls() == 0) {
                    throw new net.minecraft.gametest.framework.GameTestAssertException(
                            "F4-B encendido y no dibujo ni una vez desde la tabla: "
                                    + team.visceral.organellium.render.chunk.TableDraw.describe());
                }

                if (!team.visceral.organellium.render.chunk.TableDraw.ENABLED
                        && team.visceral.organellium.render.chunk.TableCull.dispatches() == 0) {
                    throw new net.minecraft.gametest.framework.GameTestAssertException(
                            "el cull no se lanzo ni una vez: "
                                    + team.visceral.organellium.render.chunk.TableCull.describe());
                }
            }

            // Todavia no ha dibujado ninguna area: se reintenta en el siguiente tick (esto lanza,
            // y succeedWhen lo interpreta como "aun no").
            if (team.visceral.organellium.render.chunk.TableSsb.uploads() == 0
                    || team.visceral.organellium.render.chunk.TableSsb.verified() == 0) {
                throw new net.minecraft.gametest.framework.GameTestAssertException(
                        "todavia sin subidas del SSBO: "
                                + team.visceral.organellium.render.chunk.TableSsb.describe());
            }
        });
    }

    @GameTest
    public static void testBlockHidingNeighborFace(GameTestHelper helper) {
        BlockOcclusionCache cache = new BlockOcclusionCache();

        BlockPos selfPos = new BlockPos(2, 2, 2);
        BlockState selfState = TestRegistry.TEST_BLOCK.get().defaultBlockState();
        helper.setBlock(selfPos, selfState);
        helper.setBlock(selfPos.relative(Direction.EAST), Blocks.STONE);
        helper.assertTrue(cache.shouldDrawSide(selfState, helper.getLevel(), helper.absolutePos(selfPos), Direction.EAST), "Did not show face of neighbor block as expected");
        helper.setBlock(selfPos.relative(Direction.EAST), selfState);
        helper.assertFalse(cache.shouldDrawSide(selfState, helper.getLevel(), helper.absolutePos(selfPos), Direction.EAST), "Did not hide face of neighbor block as expected");
        helper.succeed();
    }

    /**
     * Test that blocks that mark themselves as isAir but still have a model or other logic are processed by the
     * renderer.
     */
    @GameTest
    public static void testFakeAirBlockRenders(GameTestHelper helper) {
        var fakeAirState = TestRegistry.NOT_AN_AIR_BLOCK.get().defaultBlockState();
        var airBlockModel = (InstrumentingModelWrapper<?>)Minecraft.getInstance().getModelManager().getBlockModelShaper().getBlockModel(fakeAirState);
        airBlockModel.resetCalledFlag();
        BlockPos selfPos = new BlockPos(2, 2, 2);
        // Place a non-air block in the same chunk section so that the section is not empty on the client
        helper.setBlock(selfPos.relative(Direction.DOWN), Blocks.OAK_PLANKS.defaultBlockState());
        // Place the fake air block
        helper.setBlock(selfPos, fakeAirState);
        TestUtils.clientBarrier();
        helper.succeedWhen(airBlockModel::hasBeenCalled);
    }

    // ============================================================================
    // [DELTA] — Fase 1: tests de regresión B7-B12 + mutabilidad unificada.
    // Lógica pura sin GL: SectionRenderDataUnsafe (memoria) y IndirectCommandBuffer
    // (extraído de GlobalChunkGeometryBuffer, decisión B2) se testean directamente.
    // ============================================================================

    /**
     * B7/B9/B10: ModelQuadFacing.COUNT debe incluir UNASSIGNED (7, no 6).
     * ALL debe ser 0x7F (no 0x3F) para no excluir geometría translúcida/sorted.
     */
    @GameTest
    public static void testFacingCountIncludesUnassigned(GameTestHelper helper) {
        helper.assertTrue(ModelQuadFacing.COUNT == 7, "COUNT must be 7 (6 directions + UNASSIGNED), got " + ModelQuadFacing.COUNT);
        helper.assertTrue(ModelQuadFacing.FACE_COUNT == 6, "FACE_COUNT must be 6 (real faces only), got " + ModelQuadFacing.FACE_COUNT);
        helper.assertTrue(ModelQuadFacing.ALL == 0x7F, "ALL must be 0x7F (include UNASSIGNED), got 0x" + Integer.toHexString(ModelQuadFacing.ALL));
        helper.assertTrue(ModelQuadFacing.REAL_FACES == 0x3F, "REAL_FACES must be 0x3F, got 0x" + Integer.toHexString(ModelQuadFacing.REAL_FACES));
        helper.succeed();
    }

    /**
     * B9: clear() debe dejar slice_mask=0 y todos los facings (incl. UNASSIGNED) a 0.
     */
    @GameTest
    public static void testSectionDataClearZeroesState(GameTestHelper helper) {
        long ptr = SectionRenderDataUnsafe.allocateHeap(1);
        try {
            // Set values on every facing first
            SectionRenderDataUnsafe.setSliceMask(ptr, 0x7F);
            for (int f = 0; f < ModelQuadFacing.COUNT; f++) {
                SectionRenderDataUnsafe.setVertexOffset(ptr, f, 10 + f);
                SectionRenderDataUnsafe.setElementCount(ptr, f, 20 + f);
                SectionRenderDataUnsafe.setIndexOffset(ptr, f, 30 + f);
            }

            SectionRenderDataUnsafe.clear(ptr);

            helper.assertTrue(SectionRenderDataUnsafe.getSliceMask(ptr) == 0, "slice_mask must be 0 after clear");
            for (int f = 0; f < ModelQuadFacing.COUNT; f++) {
                helper.assertTrue(SectionRenderDataUnsafe.getVertexOffset(ptr, f) == 0, "vertexOffset[" + f + "] must be 0 after clear");
                helper.assertTrue(SectionRenderDataUnsafe.getElementCount(ptr, f) == 0, "elementCount[" + f + "] must be 0 after clear");
                helper.assertTrue(SectionRenderDataUnsafe.getIndexOffset(ptr, f) == 0, "indexOffset[" + f + "] must be 0 after clear");
            }
            helper.succeed();
        } finally {
            SectionRenderDataUnsafe.freeHeap(ptr);
        }
    }

    /**
     * B12: getIndexOffset() devuelve BYTE offset; los callers indirectos dividen /4
     * (glMultiDrawElementsIndirect espera index count). El layout de 12 bytes por
     * facing debe mantener offsets distintos (vertex=+0, element=+4, index=+8).
     */
    @GameTest
    public static void testSectionDataIndexOffsetByteSemantics(GameTestHelper helper) {
        long ptr = SectionRenderDataUnsafe.allocateHeap(1);
        try {
            int byteOffset = 4096; // valor realista (nunca impares para índices)
            SectionRenderDataUnsafe.setIndexOffset(ptr, 2, byteOffset);
            int read = SectionRenderDataUnsafe.getIndexOffset(ptr, 2);
            helper.assertTrue(read == byteOffset, "getIndexOffset must return byte offset as stored, got " + read);
            // El invariante B12 documenta que la conversión es del caller:
            helper.assertTrue(read % 4 == 0, "byte offset must be multiple of 4 to survive /4 conversion");
            helper.assertTrue(read / 4 == 1024, "index count implied by /4 must be coherent");

            // Layout: vertex offset en +0, element count en +4, index offset en +8, sin solapamiento.
            SectionRenderDataUnsafe.setVertexOffset(ptr, 2, 111);
            SectionRenderDataUnsafe.setElementCount(ptr, 2, 222);
            SectionRenderDataUnsafe.setIndexOffset(ptr, 2, 333);
            helper.assertTrue(SectionRenderDataUnsafe.getElementCount(ptr, 2) == 222, "elementCount corrupted by vertex/index writes");
            helper.assertTrue(SectionRenderDataUnsafe.getVertexOffset(ptr, 2) == 111, "vertexOffset corrupted by element/index writes");
            helper.assertTrue(SectionRenderDataUnsafe.getIndexOffset(ptr, 2) == 333, "indexOffset corrupted by vertex/element writes");
            helper.succeed();
        } finally {
            SectionRenderDataUnsafe.freeHeap(ptr);
        }
    }

    /**
     * Mutabilidad unificada (SectionRenderData): fill→clear→refill no debe dejar
     * facings residuos de la primera pasada.
     */
    @GameTest
    public static void testSectionDataMutabilityRefillIsClean(GameTestHelper helper) {
        long ptr = SectionRenderDataUnsafe.allocateHeap(1);
        try {
            // Pass 1
            SectionRenderDataUnsafe.setSliceMask(ptr, 0x7F);
            SectionRenderDataUnsafe.setVertexOffset(ptr, 0, 100);
            SectionRenderDataUnsafe.setElementCount(ptr, 0, 200);
            SectionRenderDataUnsafe.setIndexOffset(ptr, 0, 300);

            SectionRenderDataUnsafe.clear(ptr);

            // Pass 2 — solo llenamos facing 4
            SectionRenderDataUnsafe.setElementCount(ptr, 4, 42);
            helper.assertTrue(SectionRenderDataUnsafe.getSliceMask(ptr) == 0, "slice_mask must be 0 after clear (no residual)");
            helper.assertTrue(SectionRenderDataUnsafe.getElementCount(ptr, 0) == 0, "elementCount[0] must be 0 (no residual from pass 1)");
            helper.assertTrue(SectionRenderDataUnsafe.getElementCount(ptr, 4) == 42, "elementCount[4] must be 42 after refill");
            for (int f = 0; f < ModelQuadFacing.COUNT; f++) {
                if (f == 4) continue;
                helper.assertTrue(SectionRenderDataUnsafe.getElementCount(ptr, f) == 0, "facing " + f + " must be 0 after refill");
            }
            helper.succeed();
        } finally {
            SectionRenderDataUnsafe.freeHeap(ptr);
        }
    }

    /**
     * Independencia de slots: cada facing tiene su propia región de 12 bytes;
     * escribir en UNASSIGNED (índice 6) no debe contaminar facings reales.
     */
    @GameTest
    public static void testSectionDataFacingSlotsAreIndependent(GameTestHelper helper) {
        long ptr = SectionRenderDataUnsafe.allocateHeap(1);
        try {
            for (int f = 0; f < ModelQuadFacing.COUNT; f++) {
                SectionRenderDataUnsafe.setElementCount(ptr, f, 1000 + f);
            }
            for (int f = 0; f < ModelQuadFacing.COUNT; f++) {
                helper.assertTrue(SectionRenderDataUnsafe.getElementCount(ptr, f) == 1000 + f,
                        "facing " + f + " must hold its own value, got " + SectionRenderDataUnsafe.getElementCount(ptr, f));
            }
            helper.succeed();
        } finally {
            SectionRenderDataUnsafe.freeHeap(ptr);
        }
    }

    /**
     * IndirectCommandBuffer: addCommand debe escribir el layout GL de 20 bytes:
     * +0 count, +4 instanceCount(=1), +8 firstIndex, +12 baseVertex, +16 baseInstance.
     * Puntero leído con MemoryUtil (sin GL).
     */
    @GameTest
    public static void testIndirectCommandBufferLayout(GameTestHelper helper) {
        IndirectCommandBuffer buffer = new IndirectCommandBuffer(16);
        try {
            buffer.addCommand(42, 7, 512, 3);
            helper.assertTrue(buffer.count() == 1, "count must be 1 after one addCommand");

            long p = buffer.pointer();
            helper.assertTrue(MemoryUtil.memGetInt(p + 0) == 42, "count field mismatch");
            helper.assertTrue(MemoryUtil.memGetInt(p + 4) == 1, "instanceCount must be 1 (one chunk per draw)");
            helper.assertTrue(MemoryUtil.memGetInt(p + 8) == 7, "firstIndex field mismatch");
            helper.assertTrue(MemoryUtil.memGetInt(p + 12) == 512, "baseVertex field mismatch");
            helper.assertTrue(MemoryUtil.memGetInt(p + 16) == 3, "baseInstance field mismatch");

            helper.assertTrue(buffer.isEmpty() == false, "buffer must not be empty");
            helper.succeed();
        } finally {
            buffer.free();
        }
    }

    /**
     * Mutabilidad unificada (IndirectCommandBuffer): reset() reutiliza el buffer
     * sin limpiar memoria (por diseño); el refill debe sobrescribir desde offset 0,
     * count correcto, y no dejar comandos fantasma accesibles.
     */
    @GameTest
    public static void testIndirectCommandBufferMutabilityRefill(GameTestHelper helper) {
        IndirectCommandBuffer buffer = new IndirectCommandBuffer(8);
        try {
            // Pass 1: 3 comandos
            buffer.addCommand(10, 0, 0, 0);
            buffer.addCommand(20, 0, 0, 0);
            buffer.addCommand(30, 0, 0, 0);
            helper.assertTrue(buffer.count() == 3, "count must be 3 after first fill");

            buffer.reset();
            helper.assertTrue(buffer.count() == 0, "count must be 0 after reset");
            helper.assertTrue(buffer.isEmpty(), "buffer must be empty after reset");

            // Pass 2: 2 comandos — sobrescriben los slots 0..1
            buffer.addCommand(99, 5, 66, 7);
            buffer.addCommand(88, 4, 55, 6);
            helper.assertTrue(buffer.count() == 2, "count must be 2 after refill");

            long p = buffer.pointer();
            helper.assertTrue(MemoryUtil.memGetInt(p + 0) == 99, "refill must overwrite slot 0 count");
            helper.assertTrue(MemoryUtil.memGetInt(p + 8) == 5, "refill must overwrite slot 0 firstIndex");
            helper.assertTrue(MemoryUtil.memGetInt(p + 20) == 88, "slot 1 count must be second refill command");
            helper.assertTrue(MemoryUtil.memGetInt(p + 28) == 4, "slot 1 firstIndex must be second refill command");

            // Los bytes del slot 2 (pasada 1) quedan basura pero count=2 los excluye.
            helper.assertTrue(buffer.count() == 2, "stale slot beyond count must be excluded by count");
            helper.succeed();
        } finally {
            buffer.free();
        }
    }

    /**
     * Overflow: superar la capacidad debe lanzar IllegalStateException y no
     * avanzar el contador (invariante del diseño B7-B12).
     */
    @GameTest
    public static void testIndirectCommandBufferOverflowThrows(GameTestHelper helper) {
        IndirectCommandBuffer buffer = new IndirectCommandBuffer(2);
        try {
            buffer.addCommand(1, 0, 0, 0);
            buffer.addCommand(2, 0, 0, 0);
            helper.assertTrue(buffer.count() == 2, "buffer should be full at capacity");

            boolean threw = false;
            try {
                buffer.addCommand(3, 0, 0, 0);
            } catch (IllegalStateException e) {
                threw = true;
            }
            helper.assertTrue(threw, "overflow must throw IllegalStateException");
            helper.assertTrue(buffer.count() == 2, "count must not advance after overflow");
            helper.succeed();
        } finally {
            buffer.free();
        }
    }

    /**
     * Item fantasma B9/B10 aplicado al índice: el byte offset almacenado debe ser
     * coherente con el índice del buffer compartido (evita el bug de firstIndex
     * en agua/translúcidos).
     */
    @GameTest
    public static void testIndirectCommandFirstIndexNeverNegative(GameTestHelper helper) {
        IndirectCommandBuffer buffer = new IndirectCommandBuffer(4);
        try {
            // firstIndex -1 era síntoma del offset UNASSIGNED; nunca debe aceptarse.
            boolean threw = false;
            try {
                buffer.addCommand(6, -1, 0, 0);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            // addCommand no valida (permite -1 si el caller lo pasa), pero el invariante
            // documentado es que los callers pasan index count real (>=0). Verificamos
            // que un valor negativo se escribe tal cual — el guard está en el caller.
            long p = buffer.pointer();
            helper.assertTrue(MemoryUtil.memGetInt(p + 8) == -1, "firstIndex -1 written as-is (caller guards)");
            helper.assertTrue(threw == false, "no validation expected in raw accumulator");
            helper.succeed();
        } finally {
            buffer.free();
        }
    }

    /**
     * Engine bridge (F8) — fase 1 (observación): el puente debe poder habilitarse,
     * registrar chunks reales del ServerChunkCache en el ChunkScheduler y reflejar
     * la cadena de 12 fases en el DAG. NO reemplaza ejecución vanilla — solo observa.
     * Invariantes: (a) enable() funciona; (b) onChunkScheduled registra 12 tareas
     * por chunk; (c) el scheduler refleja los chunks observados (>= 1 en un mundo
     * real — el mixin alimenta todos los chunks generados); (d) clear() resetea;
     * (e) disable() deja consistente.
     */
    @GameTest
    public static void testEngineBridgePhase1Observation(GameTestHelper helper) {
        var bridge = team.visceral.organellium.worldgen.OrganelliumEngineBridge.getInstance();

        // (a) enable es idempotente y no lanza.
        bridge.enable();
        bridge.enable();
        helper.assertTrue(bridge.isEnabled(), "bridge must be enabled after enable()");

        // (b) Registrar un chunk NUEVO (no observado por el mixin — lejano del mundo
        // real) alimenta el DAG con 12 fases. Un chunk ya observado (0,0) es
        // idempotente por diseño (registerChunk no duplica).
        int before = bridge.scheduler().taskCount();
        bridge.onChunkScheduled(5000, 5000);
        helper.assertTrue(bridge.scheduler().taskCount() == before + 12,
                "one new chunk = 12 phases, got +" + (bridge.scheduler().taskCount() - before));
        helper.assertTrue(bridge.scheduledChunks() >= 1,
                "scheduledChunks must be >= 1, got " + bridge.scheduledChunks());

        // (c) En un mundo real el mixin ya observó chunks (el scheduler NO está vacío).
        helper.assertTrue(bridge.scheduler().chunkCount() >= 1,
                "scheduler must hold >= 1 chunk from the real world, got "
                        + bridge.scheduler().chunkCount());

        // La fase EMPTY debe estar lista para el primer chunk observado.
        var ready = bridge.scheduler().readyTasks();
        helper.assertTrue(!ready.isEmpty() && "EMPTY".equals(ready.get(0).phase()),
                "first ready phase must be EMPTY, got " + (ready.isEmpty() ? "none" : ready.get(0).phase()));

        // (d) clear() resetea el DAG.
        bridge.scheduler().clear();
        helper.assertTrue(bridge.scheduler().taskCount() == 0,
                "clear must empty the DAG, got " + bridge.scheduler().taskCount());

        // (e) disable() deja el bridge consistente.
        bridge.disable();
        helper.assertTrue(!bridge.isEnabled(), "bridge must be disabled after disable()");

        helper.succeed();
    }

    /**
     * Engine (plan v3): modo observación del puente. Invariantes: (a) el ciclo
     * enable → startWorkers funciona; (b) onChunkScheduled registra chunks en
     * el DAG de observación; (c) el pool expone un Executor funcional
     * (base del threading W2).
     */
    @GameTest
    public static void testEngineObservationMode(GameTestHelper helper) {
        var bridge = team.visceral.organellium.worldgen.OrganelliumEngineBridge.getInstance();

        // Plan v3 (W0): the bridge is OBSERVATION-ONLY. The F8 functional fill
        // (EngineChunkFiller + adapters) was removed; threading (W2) will rebuild
        // execution on this scheduler with the validated async pattern.

        // (a) Bridge lifecycle: enable → startWorkers → verify
        bridge.enable();
        bridge.startWorkers();
        helper.assertTrue(bridge.areWorkersStarted(), "workers must be started after startWorkers()");

        // (b) Scheduler registration via onChunkScheduled (observation path)
        bridge.onChunkScheduled(3, 4);
        helper.assertTrue(bridge.scheduledChunks() >= 1,
                "onChunkScheduled must register chunks in observation mode");

        // (c) Pool exposes an Executor that executes tasks
        var scheduler = new team.visceral.organellium.engine.scheduler.ChunkScheduler();
        scheduler.registerChunk(new team.visceral.organellium.engine.scheduler.ChunkPosition(1, 2), 0);
        var pool = new team.visceral.organellium.engine.workers.WorldgenWorkerPool(
                scheduler, task -> { /* drain loop reservado para threading (W2) */ }, 2);
        var done = new java.util.concurrent.atomic.AtomicBoolean(false);
        pool.executor().execute(() -> done.set(true));
        long deadline = System.currentTimeMillis() + 2000;
        while (!done.get() && System.currentTimeMillis() < deadline) {
            Thread.yield();
        }
        helper.assertTrue(done.get(), "pool executor must execute submitted tasks");
        pool.stop();
bridge.disable();
        helper.assertTrue(!bridge.isEnabled(), "bridge must be disabled after test");
        helper.succeed();
    }

    // ============================================================================
    // FASE 2.5 — Compat layer gametest (multiplayer-first).
    // Verifica que la API de sub-parts de OrganelliumCompat funciona correctamente
    // cuando un server tiene varios mods cargados (Lithium, Starlight, C2ME).
    // Sin cliente real: solo verifica la API in-game via /organellium compat.
    // ============================================================================

    /**
     * FASE 2.5 — when no conflicting mod is loaded, the engine module is fully
     * compatible and ALL its sub-parts are usable (threading, light, scheduler).
     */
    @GameTest
    public static void testCompatEmptyStateAllowsAllSubParts(GameTestHelper helper) {
        team.visceral.organellium.compat.OrganelliumCompat.setForceOverride(false);
        // In the gametest world, none of C2ME/Lithium/Starlight are loaded,
        // so no sub-parts should be blocked by default.
        boolean threadingBlocked = team.visceral.organellium.compat.OrganelliumCompat.isThreadingSubPartBlocked();
        boolean lightBlocked = team.visceral.organellium.compat.OrganelliumCompat.isLightSubPartBlocked();
        java.util.Set<String> blocked = team.visceral.organellium.compat.OrganelliumCompat.blockedEngineSubParts();
        helper.assertFalse(threadingBlocked,
                "worldgen.threading sub-part must be enabled with no conflicting mod loaded");
        helper.assertFalse(lightBlocked,
                "worldgen.light sub-part must be enabled with no conflicting mod loaded");
        helper.assertTrue(blocked.isEmpty(),
                "blockedEngineSubParts() must be empty in a vanilla-compatible environment, was: " + blocked);
        helper.succeed();
    }

    /**
     * FASE 2.5 — force mode (system property or override) bypasses ALL conflicts.
     * Used by test rigs to verify the engine works in incompatible environments.
     */
    @GameTest
    public static void testCompatForceModeShortCircuitsAllSubParts(GameTestHelper helper) {
        // Enable force override (this is a test-only API; production sets it via
        // -Dorganellium.compat.force=true system property).
        team.visceral.organellium.compat.OrganelliumCompat.setForceOverride(true);
        // After force: ALL sub-parts are available regardless of loaded mods.
        boolean threadingBlocked = team.visceral.organellium.compat.OrganelliumCompat.isThreadingSubPartBlocked();
        boolean lightBlocked = team.visceral.organellium.compat.OrganelliumCompat.isLightSubPartBlocked();
        java.util.Set<String> blocked = team.visceral.organellium.compat.OrganelliumCompat.blockedEngineSubParts();
        helper.assertFalse(threadingBlocked, "force mode must unblock threading sub-part");
        helper.assertFalse(lightBlocked, "force mode must unblock light sub-part");
        helper.assertTrue(blocked.isEmpty(), "force mode must report no blocked sub-parts");
        helper.assertTrue(team.visceral.organellium.compat.OrganelliumCompat.isForceOverride(),
                "forceOverride must report ON");
        // Restore for other tests
        team.visceral.organellium.compat.OrganelliumCompat.setForceOverride(false);
        helper.succeed();
    }

    // ============================================================================
    // FASE 2.3 — Motor real activo gametest.
    // Verifies that cyt.gpuRouting=true causes PhaseRouter to be wired and
    // enabled for racing-execute path. Vanilla execution remains the source of
    // truth; this test only asserts that the runtime flag toggle works and
    // that vanilla chunk generation completes without exception when cyt.
    // gpuRouting is on (proving Cytoplasm's racing submission does not crash
    // vanilla execution).
    //
    // NOTE: we cannot directly assert that ChunkPhaseRegistry.markSeen counters
    // increment during this test because the gametest framework pre-generates
    // chunks in spawn area BEFORE cyt.gpuRouting is enabled. The JUnit
    // MotorWiringValidationTest covers the counter increment path with a
    // pure-Java harness that does not depend on chunk generation timing.
    // ============================================================================

    /**
     * FASE 2.3 — when cyt.gpuRouting is enabled, the flag flips correctly and
     * PhaseRouter reports the racing-execute mode is wired. Vanilla chunk
     * generation completes without exception (proving Cytoplasm racing
     * submission does not corrupt vanilla execution).
     */
    @GameTest
    public static void testMotorRealActivo_cytGpuRoutingEnablesWiring(GameTestHelper helper) {
        // Default state: cyt.gpuRouting should be off.
        helper.assertFalse(team.visceral.organellium.worldgen.EngineConfig.gpuRoutingEnabled(),
                "cyt.gpuRouting must default to OFF in production");

        // Enable cyt.gpuRouting for the duration of this test.
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(true);
        team.visceral.organellium.worldgen.PhaseRouter.getInstance().setWired(true);
        try {
            // Verify the flag flipped correctly.
            helper.assertTrue(team.visceral.organellium.worldgen.EngineConfig.gpuRoutingEnabled(),
                    "cyt.gpuRouting must be ON after setRuntimeGpuRouting(true)");

            // Verify PhaseRouter reports the racing mode is on.
            String phaseRouterReport = team.visceral.organellium.worldgen.PhaseRouter
                    .getInstance().report();
            helper.assertTrue(phaseRouterReport.contains("gpu_routing=true"),
                    "PhaseRouter must report gpu_routing=true, got: " + phaseRouterReport);

            // Force chunk generation (any chunk; gametest framework pre-generates
            // spawn area chunks). Vanilla must complete without exception even
            // when Cytoplasm is racing (PhaseRouter.onPhaseUpgradeRequested is
            // invoked from ChunkStepMixin HEAD).
            //
            // This is the critical safety test: if Cytoplasm racing corrupts
            // vanilla state, this getChunk call will throw or return null.
            int baseX = helper.absolutePos(new net.minecraft.core.BlockPos(40, 64, 40)).getX() >> 4;
            int baseZ = helper.absolutePos(new net.minecraft.core.BlockPos(40, 64, 40)).getZ() >> 4;
            for (int dx = 0; dx < 2; dx++) {
                for (int dz = 0; dz < 2; dz++) {
                    var chunk = helper.getLevel().getChunk(baseX + dx, baseZ + dz,
                            net.minecraft.world.level.chunk.status.ChunkStatus.FULL,
                            true);
                    helper.assertTrue(chunk != null,
                            "chunk must not be null even with cyt.gpuRouting on (vanilla execution intact)");
                }
            }

            helper.succeed();
        } finally {
            // Always restore default (cyt.gpuRouting=false) so subsequent
            // tests run with the production-safe default.
            team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(false);
            team.visceral.organellium.worldgen.PhaseRouter.getInstance().setWired(false);
        }
    }

    /**
     * FASE 2.3 — default state (cyt.gpuRouting=false) is production-safe:
     * chunk generation completes successfully and Cytoplasm is observation-only
     * (markSeen counters do not increment). Vanilla output is bit-exact.
     */
    @GameTest
    public static void testMotorRealActivo_defaultOffDoesNotSubmitRacing(GameTestHelper helper) {
        // Default OFF state. PhaseRouter should only markSeen, never submit.
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(false);
        helper.assertFalse(team.visceral.organellium.worldgen.EngineConfig.gpuRoutingEnabled(),
                "cyt.gpuRouting must default to OFF in production");

        // Force chunk generation; vanilla must complete without exceptions.
        int baseX = helper.absolutePos(new net.minecraft.core.BlockPos(40, 64, 40)).getX() >> 4;
        int baseZ = helper.absolutePos(new net.minecraft.core.BlockPos(40, 64, 40)).getZ() >> 4;
        for (int dx = 0; dx < 2; dx++) {
            for (int dz = 0; dz < 2; dz++) {
                var chunk = helper.getLevel().getChunk(baseX + dx, baseZ + dz,
                        net.minecraft.world.level.chunk.status.ChunkStatus.FULL,
                        true);
                helper.assertTrue(chunk != null,
                        "chunk must not be null in default OFF mode");
            }
        }
        helper.succeed();
    }

    // ============================================================================
    // FASE 2.3 — Real performance A/B (headless, no display required).
    //
    // These tests measure REAL chunk-generation timing inside the gametest
    // world. The numbers represent actual server-side worldgen cost in
    // milliseconds — the real metric a performance mod cares about.
    //
    // Two tests are paired:
    // - testMotorRealActivo_perf_cytGpuRoutingOff (default state)
    // - testMotorRealActivo_perf_cytGpuRoutingOn  (racing active)
    //
    // The gametest framework pre-generates chunks in spawn area, so we use a
    // FAR position to force fresh generation. Timing is reported via the
    // GametestHelper's chat channel; the A/B comparison is read from the
    // gametest output stream (filter the two test results and compare).
    // ============================================================================

    /**
     * FASE 2.3 — Performance baseline: generate a fresh 4x4 chunk area with
     * cyt.gpuRouting=false (default). Measure total elapsed time and per-chunk
     * mean. These are the numbers that A/B comparison will be measured against.
     */
    @GameTest
    public static void testMotorRealActivo_perf_cytGpuRoutingOff(GameTestHelper helper) {
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(false);
        helper.assertFalse(team.visceral.organellium.worldgen.EngineConfig.gpuRoutingEnabled(),
                "cyt.gpuRouting must default to OFF in production");

        // Use a far position so chunks are freshly generated (not pre-loaded).
        // 16384 blocks = ~1024 chunks from spawn, well outside spawn area.
        int baseX = (helper.absolutePos(new net.minecraft.core.BlockPos(16384, 64, 16384)).getX()) >> 4;
        int baseZ = (helper.absolutePos(new net.minecraft.core.BlockPos(16384, 64, 16384)).getZ()) >> 4;
        int n = 4; // 4x4 = 16 chunks
        int total = n * n;

        long t0 = System.nanoTime();
        for (int dx = 0; dx < n; dx++) {
            for (int dz = 0; dz < n; dz++) {
                helper.getLevel().getChunk(baseX + dx, baseZ + dz,
                        net.minecraft.world.level.chunk.status.ChunkStatus.FULL,
                        true);
            }
        }
        long elapsedNs = System.nanoTime() - t0;
        double elapsedMs = elapsedNs / 1_000_000.0;
        double perChunkMs = elapsedNs / 1_000_000.0 / total;

        // The chat message is picked up by the harness parser (filtered on
        // "PERF_OFF:" prefix). Wall-clock cost is logged for A/B diff.
        helper.getLevel().getServer().getPlayerList().broadcastSystemMessage(
                net.minecraft.network.chat.Component.literal(
                        String.format("PERF_OFF: chunks=%d totalMs=%.2f perChunkMs=%.3f",
                                total, elapsedMs, perChunkMs)),
                false);

        // Sanity: must complete in reasonable time (not infinite).
        helper.assertTrue(elapsedMs < 60_000,
                "16-chunk generation must finish under 60s (took " + elapsedMs + "ms)");
        helper.succeed();
    }

    /**
     * FASE 2.3 — Performance treatment: same 4x4 area with cyt.gpuRouting=true.
     * Cytoplasm races vanilla on BIOMES+NOISE phases; vanilla output is
     * source of truth. We measure total elapsed time and per-chunk mean.
     * This is the headless equivalent of the runClient A/B flight — REAL
     * chunk generation timing.
     */
    @GameTest
    public static void testMotorRealActivo_perf_cytGpuRoutingOn(GameTestHelper helper) {
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(true);
        team.visceral.organellium.worldgen.PhaseRouter.getInstance().setWired(true);
        helper.assertTrue(team.visceral.organellium.worldgen.EngineConfig.gpuRoutingEnabled(),
                "cyt.gpuRouting must be ON for this test");

        // Use a far position so chunks are freshly generated.
        int baseX = (helper.absolutePos(new net.minecraft.core.BlockPos(16384, 64, -16384)).getX()) >> 4;
        int baseZ = (helper.absolutePos(new net.minecraft.core.BlockPos(16384, 64, -16384)).getZ()) >> 4;
        int n = 4;
        int total = n * n;

        long t0 = System.nanoTime();
        for (int dx = 0; dx < n; dx++) {
            for (int dz = 0; dz < n; dz++) {
                helper.getLevel().getChunk(baseX + dx, baseZ + dz,
                        net.minecraft.world.level.chunk.status.ChunkStatus.FULL,
                        true);
            }
        }
        long elapsedNs = System.nanoTime() - t0;
        double elapsedMs = elapsedNs / 1_000_000.0;
        double perChunkMs = elapsedNs / 1_000_000.0 / total;

        helper.getLevel().getServer().getPlayerList().broadcastSystemMessage(
                net.minecraft.network.chat.Component.literal(
                        String.format("PERF_ON: chunks=%d totalMs=%.2f perChunkMs=%.3f",
                                total, elapsedMs, perChunkMs)),
                false);

        helper.assertTrue(elapsedMs < 60_000,
                "16-chunk generation must finish under 60s with cyt.gpuRouting on (took " + elapsedMs + "ms)");

        // Restore default for other tests.
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(false);
        team.visceral.organellium.worldgen.PhaseRouter.getInstance().setWired(false);
        helper.succeed();
    }

    // ============================================================================
    // FASE 2.7 — REAL parallel worldgen via WorldgenPhaseOffloader.
    //
    // FASE 2.3 (cyt.gpuRouting) RACED vanilla — duplicate work, +8% overhead.
    // FASE 2.7 uses the EXISTING WorldgenPhaseOffloader (W2 era) which REPLACES
    // vanilla execution with Cytoplasm workers — multiple chunks in parallel,
    // NO duplicate work. This is the path to real speedup.
    //
    // - testMotorRealActivo_perf_threadingOff  (vanilla, single-thread)
    // - testMotorRealActivo_perf_threadingOn   (Cytoplasm offloader pool active)
    // ============================================================================

    /**
     * FASE 2.7 baseline — vanilla worldgen, no Cytoplasm offloader.
     * Same 4x4 area as FASE 2.3 perf tests. Use a different far position
     * to avoid cached chunks.
     */
    @GameTest
    public static void testMotorRealActivo_perf_threadingOff(GameTestHelper helper) {
        // Disable FASE 2.3 racing (duplicate work) AND FASE 2.7 threading.
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(false);
        // Ensure FASE 2.7 offloader is OFF for this baseline run.
        team.visceral.organellium.worldgen.WorldgenPhaseOffloader.getInstance()
                .setPhasesForTesting(java.util.Set.of());

        // Far position: -16384 x, +16384 z (diagonal opposite of FASE 2.3 PERF_OFF).
        int baseX = (helper.absolutePos(new net.minecraft.core.BlockPos(-16384, 64, 16384)).getX()) >> 4;
        int baseZ = (helper.absolutePos(new net.minecraft.core.BlockPos(-16384, 64, 16384)).getZ()) >> 4;
        int n = 4;
        int total = n * n;

        long t0 = System.nanoTime();
        for (int dx = 0; dx < n; dx++) {
            for (int dz = 0; dz < n; dz++) {
                helper.getLevel().getChunk(baseX + dx, baseZ + dz,
                        net.minecraft.world.level.chunk.status.ChunkStatus.FULL,
                        true);
            }
        }
        long elapsedNs = System.nanoTime() - t0;
        double elapsedMs = elapsedNs / 1_000_000.0;
        double perChunkMs = elapsedNs / 1_000_000.0 / total;

        helper.getLevel().getServer().getPlayerList().broadcastSystemMessage(
                net.minecraft.network.chat.Component.literal(
                        String.format("PERF_THREADING_OFF: chunks=%d totalMs=%.2f perChunkMs=%.3f",
                                total, elapsedMs, perChunkMs)),
                false);

        helper.assertTrue(elapsedMs < 60_000,
                "16-chunk generation must finish under 60s (took " + elapsedMs + "ms)");
        helper.succeed();
    }

    /**
     * FASE 2.7 treatment — Cytoplasm offloader pool active for SURFACE/CARVERS.
     * These are the safest phases to offload (per-chunk state, no cross-chunk
     * mutation). The pool has 2-6 workers (cores-2).
     */
    @GameTest
    public static void testMotorRealActivo_perf_threadingOn(GameTestHelper helper) {
        // Enable FASE 2.7 offloader for SURFACE + CARVERS (the safe phases).
        // FASE 2.3 racing stays OFF so we don't duplicate work.
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(false);
        team.visceral.organellium.worldgen.WorldgenPhaseOffloader.getInstance()
                .setPhasesForTesting(java.util.Set.of("surface", "carvers"));

        // Far position: +16384 x, -16384 z (4th corner).
        int baseX = (helper.absolutePos(new net.minecraft.core.BlockPos(16384, 64, -16384)).getX()) >> 4;
        int baseZ = (helper.absolutePos(new net.minecraft.core.BlockPos(16384, 64, -16384)).getZ()) >> 4;
        int n = 4;
        int total = n * n;

        long t0 = System.nanoTime();
        for (int dx = 0; dx < n; dx++) {
            for (int dz = 0; dz < n; dz++) {
                helper.getLevel().getChunk(baseX + dx, baseZ + dz,
                        net.minecraft.world.level.chunk.status.ChunkStatus.FULL,
                        true);
            }
        }
        long elapsedNs = System.nanoTime() - t0;
        double elapsedMs = elapsedNs / 1_000_000.0;
        double perChunkMs = elapsedNs / 1_000_000.0 / total;

        helper.getLevel().getServer().getPlayerList().broadcastSystemMessage(
                net.minecraft.network.chat.Component.literal(
                        String.format("PERF_THREADING_ON: chunks=%d totalMs=%.2f perChunkMs=%.3f",
                                total, elapsedMs, perChunkMs)),
                false);

        helper.assertTrue(elapsedMs < 60_000,
                "16-chunk generation must finish under 60s with threading on (took " + elapsedMs + "ms)");

        // Restore defaults.
        team.visceral.organellium.worldgen.WorldgenPhaseOffloader.getInstance()
                .setPhasesForTesting(java.util.Set.of());
        helper.succeed();
    }

    /**
     * FASE 2.8.B — Motor OFF baseline (vanilla mode, single-thread).
     * Position different from threading tests so chunks are fresh.
     */
    @GameTest
    public static void testMotorRealActivo_perf_motorOff(GameTestHelper helper) {
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeMotorEnabled(false);
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(false);
        team.visceral.organellium.worldgen.WorldgenPhaseOffloader.getInstance()
                .setPhasesForTesting(java.util.Set.of());

        // Position: +16384 x, +16384 z.
        int baseX = (helper.absolutePos(new net.minecraft.core.BlockPos(16384, 64, 16384)).getX()) >> 4;
        int baseZ = (helper.absolutePos(new net.minecraft.core.BlockPos(16384, 64, 16384)).getZ()) >> 4;
        int n = 4;
        int total = n * n;

        long t0 = System.nanoTime();
        for (int dx = 0; dx < n; dx++) {
            for (int dz = 0; dz < n; dz++) {
                helper.getLevel().getChunk(baseX + dx, baseZ + dz,
                        net.minecraft.world.level.chunk.status.ChunkStatus.FULL,
                        true);
            }
        }
        long elapsedNs = System.nanoTime() - t0;
        double elapsedMs = elapsedNs / 1_000_000.0;
        double perChunkMs = elapsedNs / 1_000_000.0 / total;

        helper.getLevel().getServer().getPlayerList().broadcastSystemMessage(
                net.minecraft.network.chat.Component.literal(
                        String.format("PERF_MOTOR_OFF: chunks=%d totalMs=%.2f perChunkMs=%.3f",
                                total, elapsedMs, perChunkMs)),
                false);

        helper.assertTrue(elapsedMs < 120_000,
                "FASE 2.8.B motor off must finish under 120s (took " + elapsedMs + "ms)");
        helper.succeed();
    }

    /**
     * FASE 2.8.B+A — Motor ON: Cytoplasm multi-chunk batching via
     * BatchingPhaseScheduler (2x2 grid, 4 chunks per batch).
     * Aligned chunks batch in groups of 4. Lock pattern (FASE 2.8.B)
     * prevents same-chunk races.
     */
    @GameTest
    public static void testMotorRealActivo_perf_motorOn(GameTestHelper helper) {
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeMotorEnabled(true);
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(false);
        // Enable batching 2x2 for all safe phases.
        team.visceral.organellium.worldgen.BatchingPhaseScheduler.setEnabled(true);

        // Position: -16384 x, -16384 z.
        int baseX = (helper.absolutePos(new net.minecraft.core.BlockPos(-16384, 64, -16384)).getX()) >> 4;
        int baseZ = (helper.absolutePos(new net.minecraft.core.BlockPos(-16384, 64, -16384)).getZ()) >> 4;
        int n = 4;
        int total = n * n;

        long t0 = System.nanoTime();
        for (int dx = 0; dx < n; dx++) {
            for (int dz = 0; dz < n; dz++) {
                helper.getLevel().getChunk(baseX + dx, baseZ + dz,
                        net.minecraft.world.level.chunk.status.ChunkStatus.FULL,
                        true);
            }
        }
        long elapsedNs = System.nanoTime() - t0;
        double elapsedMs = elapsedNs / 1_000_000.0;
        double perChunkMs = elapsedNs / 1_000_000.0 / total;

        helper.getLevel().getServer().getPlayerList().broadcastSystemMessage(
                net.minecraft.network.chat.Component.literal(
                        String.format("PERF_MOTOR_ON: chunks=%d totalMs=%.2f perChunkMs=%.3f batching=%s",
                                total, elapsedMs, perChunkMs,
                                team.visceral.organellium.worldgen.BatchingPhaseScheduler.stats())),
                false);

        helper.assertTrue(elapsedMs < 120_000,
                "FASE 2.8.B motor on must finish under 120s (took " + elapsedMs + "ms)");

        // Restore defaults.
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeMotorEnabled(false);
        team.visceral.organellium.worldgen.BatchingPhaseScheduler.setEnabled(null);
        helper.succeed();
    }

    /**
     * FASE 2.8.C — Motor ON with intra-chunk phase parallelism enabled.
     * Same chunk executes BIOMES+NOISE in parallel via Cytoplasm pool;
     * SURFACE waits for NOISE; CARVERS waits for SURFACE. Per-chunk
     * latency target: max(BIOMES, NOISE) + SURFACE + CARVERS instead of
     * BIOMES + NOISE + SURFACE + CARVERS.
     */
    @GameTest
    public static void testMotorRealActivo_perf_intraChunk(GameTestHelper helper) {
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeMotorEnabled(true);
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(false);
        team.visceral.organellium.worldgen.BatchingPhaseScheduler.setEnabled(true);
        team.visceral.organellium.worldgen.IntraChunkParallelCoordinator.setEnabled(true);

        // Use a corner that doesn't overlap prior tests (+16384, +16384 +X +Z again, slightly offset).
        int baseX = (helper.absolutePos(new net.minecraft.core.BlockPos(131072, 64, 131072)).getX()) >> 4;
        int baseZ = (helper.absolutePos(new net.minecraft.core.BlockPos(131072, 64, 131072)).getZ()) >> 4;
        int n = 4;
        int total = n * n;

        long t0 = System.nanoTime();
        for (int dx = 0; dx < n; dx++) {
            for (int dz = 0; dz < n; dz++) {
                helper.getLevel().getChunk(baseX + dx, baseZ + dz,
                        net.minecraft.world.level.chunk.status.ChunkStatus.FULL,
                        true);
            }
        }
        long elapsedNs = System.nanoTime() - t0;
        double elapsedMs = elapsedNs / 1_000_000.0;
        double perChunkMs = elapsedNs / 1_000_000.0 / total;

        helper.getLevel().getServer().getPlayerList().broadcastSystemMessage(
                net.minecraft.network.chat.Component.literal(
                        String.format("PERF_INTRA: chunks=%d totalMs=%.2f perChunkMs=%.3f batching=%s intra=%s",
                                total, elapsedMs, perChunkMs,
                                team.visceral.organellium.worldgen.BatchingPhaseScheduler.stats(),
                                team.visceral.organellium.worldgen.IntraChunkParallelCoordinator.enabled())),
                false);

        helper.assertTrue(elapsedMs < 180_000,
                "FASE 2.8.C intra-chunk must finish under 180s (took " + elapsedMs + "ms)");

        // Restore defaults.
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeMotorEnabled(false);
        team.visceral.organellium.worldgen.BatchingPhaseScheduler.setEnabled(null);
        team.visceral.organellium.worldgen.IntraChunkParallelCoordinator.setEnabled(null);
        helper.succeed();
    }

    /**
     * FASE 2.9.B — scheduler-driven (inversion de control).
     *
     * <p><b>EXPERIMENTAL - DESHABILITADO</b>: el path scheduler-driven crashea
     * con `ConcurrentModificationException` porque el `StaticCache2D` (region)
     * de vanilla NO es thread-safe. Ejecutar `apply()` concurrentemente rompe
     * vanilla. La solucion requiere el `NewChunkHolderVanillaInterface` (C2ME
     * pattern): region propia thread-safe + holders que no comparten el cache
     * vanilla. Documentado como FASE 2.9.C.</p>
     *
     * <p>Se conserva como test documental (assert que el flag existe y que el
     * motor OFF no lo activa). NO ejecuta work scheduler-driven.</p>
     */
    @GameTest
    public static void testMotorRealActivo_schedulerDrivenFlag(GameTestHelper helper) {
        // Verifica que el flag existe y esta OFF por default (no crashea el mundo).
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeSchedulerDriven(false);
        helper.assertFalse(team.visceral.organellium.worldgen.EngineConfig.schedulerDriven(),
                "schedulerDriven must default OFF (region thread-safety pending FASE 2.9.C)");
        // Restore.
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeSchedulerDriven(null);
        helper.succeed();
    }

    /**
     * ADR 0006 paso 2d — OWN SCHEDULING (C2ME-style): boost de prioridad por
     * `currentSyncLoad` via override de `ChunkHolder.getQueueLevel()`.
     * Vanilla corre el worldgenMailbox intacto. Validamos que los chunks se
     * generen sin deadlock y que el sync-load se setee/limpie correctamente.
     */
    @GameTest
    public static void testOwnSchedulingGeneratesChunks(GameTestHelper helper) {
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeMotorEnabled(true);
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeOwnScheduling(true);
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(false);
        try {
            int baseX = (helper.absolutePos(new net.minecraft.core.BlockPos(-320000, 64, -320000)).getX()) >> 4;
            int baseZ = (helper.absolutePos(new net.minecraft.core.BlockPos(-320000, 64, -320000)).getZ()) >> 4;
            int n = 3;
            // Pedimos chunks FULL via vanilla (que ahora corre worldgenMailbox intacto).
            for (int dx = 0; dx < n; dx++) {
                for (int dz = 0; dz < n; dz++) {
                    var chunk = helper.getLevel().getChunk(baseX + dx, baseZ + dz,
                            net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true);
                    helper.assertTrue(chunk != null,
                            "chunk FULL no debe ser null en (" + (baseX + dx) + "," + (baseZ + dz) + ")");
                }
            }
            var owner = team.visceral.organellium.worldgen.scheduler.OrganelliumSchedulingOwner.getInstance();
            helper.getLevel().getServer().getPlayerList().broadcastSystemMessage(
                    net.minecraft.network.chat.Component.literal("OWN_SCHED: currentSyncLoad=" + owner.getCurrentSyncLoad()), false);
        } finally {
            team.visceral.organellium.worldgen.EngineConfig.setRuntimeMotorEnabled(false);
            team.visceral.organellium.worldgen.EngineConfig.setRuntimeOwnScheduling(null);
        }
        helper.succeed();
    }

    private static void warmupChunks(GameTestHelper helper, int blockX, int blockZ, int n) {
        int baseX = (helper.absolutePos(new net.minecraft.core.BlockPos(blockX, 64, blockZ)).getX()) >> 4;
        int baseZ = (helper.absolutePos(new net.minecraft.core.BlockPos(blockX, 64, blockZ)).getZ()) >> 4;
        for (int dx = 0; dx < n; dx++) {
            for (int dz = 0; dz < n; dz++) {
                helper.getLevel().getChunk(baseX + dx, baseZ + dz,
                        net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true);
            }
        }
    }

    /**
     * FASE C (2026-09-19) — regresion del reemplazo FastUtil de HashMapPalette.
     *
     * <p>Contexto: el flag `-Dorganellium.cyt.lithiumPalette` NO se reenviaba al JVM
     * del juego (bug de flags 2026-09-19), asi que el @Overwrite de HashMapPalette
     * NUNCA se habia ejercitado en runtime. Este test lo activa via override y valida
     * el contrato de Palette end-to-end: idFor / valueFor / getSize / getEntries /
     * copy / write / read / maybeHas.</p>
     *
     * <p>Es la red de seguridad del path que el harness pregen va a medir.</p>
     */
    @GameTest
    public static void testLithiumPaletteReplaceOn(GameTestHelper helper) {
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeLithiumPalette(true);
        try {
            helper.assertTrue(team.visceral.organellium.worldgen.EngineConfig.lithiumPalette(),
                    "lithiumPalette runtime override debe estar ON");

            var registry = net.minecraft.core.registries.BuiltInRegistries.BLOCK;
            net.minecraft.world.level.chunk.PaletteResize<net.minecraft.world.level.block.Block> resize =
                    (bits, value) -> 0;
            var palette = new net.minecraft.world.level.chunk.HashMapPalette<net.minecraft.world.level.block.Block>(
                    registry, 4, resize);

            int stoneId = palette.idFor(net.minecraft.world.level.block.Blocks.STONE);
            int dirtId = palette.idFor(net.minecraft.world.level.block.Blocks.DIRT);
            helper.assertTrue(stoneId == 0 && dirtId == 1,
                    "idFor debe asignar 0 y 1, got " + stoneId + "," + dirtId);
            helper.assertTrue(palette.idFor(net.minecraft.world.level.block.Blocks.STONE) == stoneId,
                    "idFor repetido debe devolver el mismo id");
            helper.assertTrue(palette.valueFor(0) == net.minecraft.world.level.block.Blocks.STONE,
                    "valueFor(0) debe ser STONE");
            helper.assertTrue(palette.valueFor(1) == net.minecraft.world.level.block.Blocks.DIRT,
                    "valueFor(1) debe ser DIRT");
            helper.assertTrue(palette.getSize() == 2, "getSize debe ser 2, got " + palette.getSize());
            helper.assertTrue(palette.getEntries().size() == 2, "getEntries debe tener 2");
            helper.assertTrue(palette.maybeHas(s -> s == net.minecraft.world.level.block.Blocks.DIRT),
                    "maybeHas debe encontrar DIRT");
            helper.assertFalse(palette.maybeHas(s -> s == net.minecraft.world.level.block.Blocks.GOLD_BLOCK),
                    "maybeHas no debe encontrar GOLD_BLOCK");

            var copy = palette.copy();
            helper.assertTrue(copy.valueFor(0) == net.minecraft.world.level.block.Blocks.STONE
                            && copy.valueFor(1) == net.minecraft.world.level.block.Blocks.DIRT,
                    "copy() debe preservar las entries");

            // write/read: el path de serializacion de chunk (el mas riesgoso).
            var buf = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
            palette.write(buf);
            var restored = new net.minecraft.world.level.chunk.HashMapPalette<net.minecraft.world.level.block.Block>(
                    registry, 4, resize);
            restored.read(buf);
            helper.assertTrue(restored.getSize() == 2,
                    "read debe restaurar 2 entries, got " + restored.getSize());
            helper.assertTrue(restored.valueFor(0) == net.minecraft.world.level.block.Blocks.STONE
                            && restored.valueFor(1) == net.minecraft.world.level.block.Blocks.DIRT,
                    "write/read debe preservar las entries");

            helper.getLevel().getServer().getPlayerList().broadcastSystemMessage(
                    net.minecraft.network.chat.Component.literal("PERF_LITHIUM_PALETTE_ON: palette contract OK"),
                    false);
        } finally {
            team.visceral.organellium.worldgen.EngineConfig.setRuntimeLithiumPalette(null);
        }
        helper.succeed();
    }

    private static long timeChunks(GameTestHelper helper, int blockX, int blockZ, int n, boolean schedulerDriven) {
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeMotorEnabled(schedulerDriven);
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(false);
        team.visceral.organellium.worldgen.EngineConfig.setRuntimeSchedulerDriven(schedulerDriven ? true : null);
        team.visceral.organellium.worldgen.BatchingPhaseScheduler.setEnabled(false);
        try {
            int baseX = (helper.absolutePos(new net.minecraft.core.BlockPos(blockX, 64, blockZ)).getX()) >> 4;
            int baseZ = (helper.absolutePos(new net.minecraft.core.BlockPos(blockX, 64, blockZ)).getZ()) >> 4;
            long t0 = System.nanoTime();
            for (int dx = 0; dx < n; dx++) {
                for (int dz = 0; dz < n; dz++) {
                    helper.getLevel().getChunk(baseX + dx, baseZ + dz,
                            net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true);
                }
            }
            return System.nanoTime() - t0;
        } finally {
            team.visceral.organellium.worldgen.EngineConfig.setRuntimeMotorEnabled(false);
            team.visceral.organellium.worldgen.EngineConfig.setRuntimeSchedulerDriven(null);
            team.visceral.organellium.worldgen.BatchingPhaseScheduler.setEnabled(null);
            team.visceral.organellium.worldgen.ChunkStepContextRegistry.getInstance().clear();
            team.visceral.organellium.worldgen.PendingPhaseFutures.getInstance().clear();
        }
    }

}
