// [DELTA] (2026-10-29) - Module: neoforge
package team.visceral.organellium.render.chunk.sorting;

import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.buffer.AreaBuffer;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static org.lwjgl.vulkan.VK10.*;

/**
 * G3: el orden del translucido de una seccion, calculado en la GPU. (o_o)
 *
 * <p><b>QUE SUSTITUYE</b>: hasta hoy cada frame que la camara se movia mas de 2 bloques se agendaban
 * hasta 15 {@code SortTransparencyTask} (techo duro en {@code WorldRenderer}), cada uno de los cuales
 * LEE los centros de los quads, calcula distancias, hace un mergeSort y vuelve a subir el index
 * buffer de la seccion. Aqui ese trabajo se convierte en un despacho de computo por seccion: la CPU
 * solo pasa un push de 48 B y no toca ni los centros ni los indices.</p>
 *
 * <p><b>QUE NO HACE</b>: no decide QUE se dibuja ni en que orden van las AREAS (eso sigue en la cola de
 * CPU, que ordena por distancia a la camara). Solo ordena los quads DENTRO de cada seccion, que es
 * exactamente lo que hacia el camino de CPU. La paridad es con ESA pieza, no con el dibujo entero.</p>
 *
 * <p><b>POR QUE SE VERIFICA EN VIVO</b>: "el sort corre" y "el sort ordena como la CPU" se ven igual en
 * el log. El kernel deja su orden en un buffer de verificacion y la CPU compara contra
 * {@code ChunkBufferSorter.computeOrder} — la MISMA funcion que usa el camino de CPU cuando esta
 * encendido — sobre los MISMOS datos y la MISMA camara. Se hace las primeras veces y despues se calla;
 * con la bandera apagada no cuesta ni un store.</p>
 */
public final class TranslucentSortGpu {

    /**
     * Bandera de la fase. [DELTA] TAMIZ (2026-12-25): ON por defecto tras validar la puerta en
     * humo (`[sort-gpu] PUERTA: orden valido 2/2 | index del draw valido 2/2 | monotono=true |
     * diferencia de orden 0/274`, 0 errores); kill-switch `-Dorganellium.render.translucent.sort.gpu=false`
     * deja el camino de CPU byte a byte. Si el kernel no puede con una seccion, `submit` devuelve
     * false y el llamante cae a `resortTransparency` de CPU. (o_o)
     */
    public static final boolean ENABLED = bool("organellium.render.translucent.sort.gpu", true);

    /** Techo por seccion: es el tamano del shared del kernel (1024 * 2 arrays * 4 B = 8 KB). (o_o) */
    public static final int MAX_QUADS = 1024;

    /** Cuantos sorts se comparan contra la CPU al arrancar. 0 = sin verificacion. (o_o) */
    private static final int VERIFY_SORTS = integer("organellium.render.translucent.sort.verify", 6);

    private static final int QUAD_INDICES = 6;
    private static final int PUSH_BYTES = 48;
    private static final int MAX_JOBS = 512;
    private static final int VERIFY_SLOTS = 4;

    private static ComputePipeline pipeline;
    private static boolean pipelineFailed;

    // --- trabajos del frame -------------------------------------------------------------------
    private static final RenderSection[] JOBS = new RenderSection[MAX_JOBS];
    private static final float[] JOBS_CAMERA = new float[MAX_JOBS * 3];
    private static int jobCount;

    /** Buffers ya vistos en el frame, para emitir UNA barrera por buffer y no una por trabajo. (o_o) */
    private static final long[] SEEN = new long[MAX_JOBS * 2];
    private static int seenCount;

    // --- verificacion -------------------------------------------------------------------------
    private static StorageBuffer[] verifyBuffers;
    private static StorageBuffer[] mirrorBuffers;
    private static int[][] pendingQuads;
    private static int[][][] pendingExpected;
    private static int[][] pendingSlot;
    private static String[][] pendingSection;
    private static int[][] pendingFirstIndex;
    private static int[][] pendingVertexOffset;
    private static int lastFrame = -1;
    private static int verifications;
    private static int verified;
    private static int mismatches;
    private static int indicesVerified;
    private static int indexMismatches;
    private static int permutations;
    private static int permutationFailures;
    private static int cpuDiffs;
    private static int keyDiffs;
    private static int keyCompared;
    private static int orderNotMonotonic;

    /** Estado del oraculo y camara de cada hueco, para calcular la distancia de UN quad concreto. (o_o) */
    private static net.vulkanmod.render.vertex.QuadSorter.SortState[][] pendingSortState;
    private static float[][] pendingCamera;
    private static int cpuCompared;

    /** Marca de quads ya vistos al validar la permutacion (se reusa, sin allocar). (o_o) */
    private static final boolean[] permutationSeen = new boolean[MAX_QUADS];

    /** Patron de indices de un quad, el MISMO que ChunkBufferSorter.writeOrder. (o_o) */
    private static final int[] QUAD_INDEX_PATTERN = {0, 1, 2, 2, 3, 0};
    private static int firstMismatchIndex = -1;
    private static int firstMismatchGot = -1;
    private static int firstMismatchWant = -1;

    // --- cuentas ------------------------------------------------------------------------------
    private static int sorts;
    private static int rejectsBig;
    private static int rejectsOdd;
    private static int rejectsFormat;
    private static int failures;
    private static boolean loggedFirst;

    /** Pasadas de decision (una por evento de "camara movida") y cada cuantas se publica. (o_o) */
    private static int passes;
    private static final int PASS_LOG_PERIOD = 512;

    private TranslucentSortGpu() {
    }

    public static boolean isUsable() {
        return ENABLED && ensurePipeline();
    }

    /**
     * Apunta una seccion para que se ordene en GPU en el {@link #flush} de este frame.
     *
     * <p>Devuelve true si la acepto (el llamante NO debe agendar el trabajo de CPU: los dos caminos
     * escribirian el mismo index buffer). Devuelve false si no puede: tamano, alineacion o estado. Un
     * false NO es un fallo, es la senal de "sigue por la CPU". (o_o)</p>
     */
    public static boolean submit(RenderSection section, double camX, double camY, double camZ) {
        if (!isUsable() || section == null || jobCount >= MAX_JOBS) {
            return false;
        }

        // SOLO las DYNAMIC. Las NONE no tienen orden que dar y las STATIC ya llevan el suyo escrito en
        // el mallado (una proyeccion sobre la normal compartida): reciclarlas por DISTANCIA lo
        // DESTRUIRIA y el resultado seria peor que no tocarlas. Es el mismo filtro que el camino de
        // CPU, y por eso el sort de GPU puede sustituirlo. (x_x)
        final var compiled = section.getCompiledSection();

        if (compiled == null || !compiled.requiresDynamicSorting()) {
            return false;
        }

        final DrawBuffers.DrawParameters drawParameters = section.getDrawParameters(TerrainRenderType.TRANSLUCENT);

        if (drawParameters.indexCount() <= 0) {
            return false;
        }

        // Sin multiplo de 6 no es una lista de quads: no se toca (y no es un error, es otro formato).
        if (drawParameters.indexCount() % QUAD_INDICES != 0) {
            rejectsFormat++;

            return false;
        }

        final int quads = drawParameters.indexCount() / QUAD_INDICES;

        if (quads > MAX_QUADS) {
            rejectsBig++;

            return false;
        }

        // El kernel escribe el index buffer como uints (2 indices por uint), asi que el primer indice
        // tiene que ser PAR. Es la unica precondicion que no se puede relajar desde el shader. (x_x)
        if (drawParameters.firstIndex() < 0 || (drawParameters.firstIndex() & 1) != 0
                || drawParameters.vertexOffset() < 0) {
            rejectsOdd++;

            return false;
        }

        JOBS[jobCount] = section;
        JOBS_CAMERA[jobCount * 3] = (float) camX;
        JOBS_CAMERA[jobCount * 3 + 1] = (float) camY;
        JOBS_CAMERA[jobCount * 3 + 2] = (float) camZ;
        jobCount++;

        return true;
    }

    /** Despacha los sorts apuntados y deja el index buffer listo para el dibujo. (o_o) */
    public static void flush(VkCommandBuffer commandBuffer) {
        // El inicio de frame corre SIEMPRE, aunque no haya trabajos: es donde se leen las
        // verificaciones que ya terminaron. Si estuviera detras del `jobCount == 0`, dejar de mover la
        // camara congelaria la verificacion a medias. (o_o)
        beginFrame();

        if (commandBuffer == null || jobCount == 0) {
            jobCount = 0;

            return;
        }

        if (!ensurePipeline()) {
            jobCount = 0;

            return;
        }

        try {
            // [DELTA] (2026-10-29) Se despacha al principio del frame, FUERA del render pass principal
            // (lo llama `Renderer.beginRenderPass`, junto al trabajo de GPU de inicio de frame). Aqui
            // ya no se cierra ni se abre ningun pase: hacerlo con loadOp DONT_CARE puede tirar lo ya
            // dibujado, y cerrarlo a media capa es peor que no ordenar. (x_x)
            dispatchAll(commandBuffer);
        } catch (Throwable t) {
            failures++;
            Initializer.LOGGER.error("[sort-gpu] fallo el sort en GPU; el frame sigue por el camino de CPU", t);
        } finally {
            jobCount = 0;
        }
    }

    private static void dispatchAll(VkCommandBuffer commandBuffer) {
        final AreaBuffer vertices = translucentVertices(JOBS[0]);
        final AreaBuffer indices = areaIndices(JOBS[0]);

        if (vertices == null || indices == null) {
            rejectsFormat++;
            logUnsupportedOnce();

            return;
        }

        final int vertexSize = Renderer.getInstance().getPipelineManager().TERRAIN_VERTEX_FORMAT.getVertexSize();
        // [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): formato de 16 B = flags.x 2 (posicion 12 bits
        // 1/128, sin sesgo) para que el kernel lea los mismos centros que la CPU. (o_-)
        final boolean v16 = Renderer.getInstance().getPipelineManager().TERRAIN_VERTEX_FORMAT
                == CustomVertexFormat.COMPRESSED_TERRAIN16;
        final boolean compressed = Renderer.getInstance().getPipelineManager().TERRAIN_VERTEX_FORMAT
                == CustomVertexFormat.COMPRESSED_TERRAIN;
        final float scale = v16 ? (1.0f / 128.0f) : (compressed ? (1.0f / 2048.0f) : 1.0f);
        final float posOffset = v16 ? 0.0f : (compressed ? 4.0f : 0.0f);

        if (vertexSize <= 0 || vertexSize % 4 != 0) {
            rejectsFormat++;
            logUnsupportedOnce();

            return;
        }

        final int strideUints = vertexSize / 4;
        final float camX = JOBS_CAMERA[0];
        final float camY = JOBS_CAMERA[1];
        final float camZ = JOBS_CAMERA[2];

        // Una sola barrera para TODOS los buffers que el compute va a leer o escribir. Los vertices
        // los escribio una transferencia (subida de seccion) y los indices tambien: sin esto la GPU
        // puede leer el frame anterior. (x_x)
        seenCount = 0;

        for (int job = 0; job < jobCount; job++) {
            remember(vertices.getId());
            remember(indices.getId());
        }

        preBarrier(commandBuffer);

        final int verifyBase = beginVerification();
        final StorageBuffer mirror = verifyBase >= 0 ? mirrorBufferForFrame() : null;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            final StorageBuffer verify = verifyBufferForFrame();

            for (int job = 0; job < jobCount; job++) {
                final RenderSection section = JOBS[job];
                final DrawBuffers.DrawParameters drawParameters =
                        section.getDrawParameters(TerrainRenderType.TRANSLUCENT);
                final int quads = drawParameters.indexCount() / QUAD_INDICES;

                ByteBuffer push = stack.malloc(PUSH_BYTES);
                push.putFloat(0, quads);
                push.putFloat(4, drawParameters.vertexOffset());
                push.putFloat(8, drawParameters.firstIndex());
                push.putFloat(12, strideUints);

                final int verifySlot = verifySlot(job, verifyBase);
                push.putInt(16, v16 ? 2 : (compressed ? 1 : 0));
                push.putInt(20, verifySlot);
                // El POS_OFFSET viaja como bits de float: el kernel lo necesita DENTRO del decode de
                // cada vertice, no sumado al final (ver el comentario de quadCenter en el .csh). (x_x)
                push.putInt(24, Float.floatToRawIntBits(posOffset));
                push.putInt(28, 0);

                // [DELTA] (2026-10-29) CAMARA RELATIVA A LA SECCION, que es exactamente lo que usa la
                // CPU ('setupQuadSorting(camX - section.xOffset(), ...)'). Antes se pasaba el origen
                // relativo a la camara y la distancia salia bien pero la CUENTA no era la misma: en
                // coma flotante eso se ve como un ulp, y un ulp reordena dos quads casi equidistantes.
                // (x_x)
                push.putFloat(32, camX - section.xOffset());
                push.putFloat(36, camY - section.yOffset());
                push.putFloat(40, camZ - section.zOffset());
                push.putFloat(44, scale);

                pipeline.bind(commandBuffer);
                pipeline.bindResourcesCached(commandBuffer,
                        new ComputePipeline.BufferResource(vertices.getId(), 0, VK_WHOLE_SIZE),
                        new ComputePipeline.BufferResource(indices.getId(), 0, VK_WHOLE_SIZE),
                        new ComputePipeline.BufferResource(verify.getId(), 0, VK_WHOLE_SIZE));

                pipeline.pushConstants(commandBuffer, push);
                pipeline.dispatch(commandBuffer, 1, 1, 1);

                // [DELTA] (2026-10-29) LA COSECHA: se COPIA el tramo del index buffer que acaba de
                // escribir el kernel. El orden de `verify` prueba la CUENTA; esto prueba los BYTES que
                // el draw va a leer. Son cosas distintas: un kernel correcto que escribiera en otro
                // sitio (offset equivocado, buffer equivocado) se veria igual de bien en el log y en
                // pantalla, porque los indices del mallado tambien son validos. (x_x)
                if (mirror != null && verifySlot > 0) {
                    copyIndexRange(commandBuffer, stack, indices, drawParameters.firstIndex(), quads,
                            (long) (verifySlot - 1) * MAX_QUADS * QUAD_INDICES * 2L, mirror);
                }

                sorts++;
            }

            // Igual que el primer encendido de F4-B: al principio se dibujaba mal y no habia log que
            // lo dijera. Una linea la primera vez que esto corre es lo minimo. (o_o)
            if (!loggedFirst) {
                loggedFirst = true;
                Initializer.LOGGER.info("[sort-gpu] primer sort en GPU: trabajos={} cuadrosPorSeccion={} "
                        + "escala={} desplazamiento={} verificacion={}", jobCount, quadsOf(JOBS[0]), scale,
                        posOffset, VERIFY_SORTS);
            }

            if (sorts % 2048 == 0) {
                Initializer.LOGGER.info("[sort-gpu] {}", describe());
            }
        }

        postBarrier(commandBuffer);
    }

    private static int quadsOf(RenderSection section) {
        return section.getDrawParameters(TerrainRenderType.TRANSLUCENT).indexCount() / QUAD_INDICES;
    }

    private static void remember(long id) {
        for (int i = 0; i < seenCount; i++) {
            if (SEEN[i] == id) {
                return;
            }
        }

        if (seenCount < SEEN.length) {
            SEEN[seenCount++] = id;
        }
    }

    private static void preBarrier(VkCommandBuffer commandBuffer) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferMemoryBarrier.Buffer barriers = VkBufferMemoryBarrier.calloc(Math.max(seenCount, 1), stack);

            for (int i = 0; i < seenCount; i++) {
                VkBufferMemoryBarrier entry = barriers.get(i);
                entry.sType$Default();
                entry.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
                entry.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
                entry.buffer(SEEN[i]);
                entry.offset(0L);
                entry.size(VK_WHOLE_SIZE);
                entry.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_HOST_WRITE_BIT
                        | VK_ACCESS_SHADER_WRITE_BIT);
                entry.dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
            }

            barriers.limit(seenCount);

            vkCmdPipelineBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_HOST_BIT
                            | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, barriers, null);
        }
    }

    private static void postBarrier(VkCommandBuffer commandBuffer) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferMemoryBarrier.Buffer barriers = VkBufferMemoryBarrier.calloc(Math.max(seenCount, 1), stack);

            for (int i = 0; i < seenCount; i++) {
                VkBufferMemoryBarrier entry = barriers.get(i);
                entry.sType$Default();
                entry.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
                entry.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
                entry.buffer(SEEN[i]);
                entry.offset(0L);
                entry.size(VK_WHOLE_SIZE);
                entry.srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT);
                entry.dstAccessMask(VK_ACCESS_INDEX_READ_BIT | VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT
                        | VK_ACCESS_SHADER_READ_BIT);
            }

            barriers.limit(seenCount);

            vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    0, null, barriers, null);
        }
    }

    private static AreaBuffer translucentVertices(RenderSection section) {
        final var buffers = section.getChunkArea() != null ? section.getChunkArea().getDrawBuffers() : null;

        return buffers == null ? null : buffers.getAreaBuffer(TerrainRenderType.TRANSLUCENT);
    }

    private static AreaBuffer areaIndices(RenderSection section) {
        final var buffers = section.getChunkArea() != null ? section.getChunkArea().getDrawBuffers() : null;

        return buffers == null ? null : buffers.getIndexBuffer(TerrainRenderType.TRANSLUCENT);
    }

    // --- verificacion: el orden de la GPU contra el de la CPU, sobre los mismos datos -----------

    /** Devuelve el hueco de verificacion de este trabajo (0 = no se verifica). (o_o) */
    private static int verifySlot(int jobOrdinal, int verifyBase) {
        if (verifyBase < 0) {
            return 0;
        }

        if (jobOrdinal >= VERIFY_SLOTS) {
            return 0;
        }

        final RenderSection section = JOBS[jobOrdinal];
        final var compiled = section.getCompiledSection();
        final var sortState = compiled == null ? null : compiled.sortState();

        if (sortState == null) {
            return 0;
        }

        final int quads = quadsOf(section);

        // El plan de la CPU: LA MISMA funcion que usa SortTransparencyTask, con la MISMA camara
        // (relativa al origen de seccion). Si esto se reimplementara aqui, la comparacion seria de una
        // copia contra el original y no una verificacion. (x_x)
        final int[] expected = sortState.order(quads,
                JOBS_CAMERA[jobOrdinal * 3] - section.xOffset(),
                JOBS_CAMERA[jobOrdinal * 3 + 1] - section.yOffset(),
                JOBS_CAMERA[jobOrdinal * 3 + 2] - section.zOffset());

        final int frame = Renderer.getCurrentFrame();
        final int slot = pendingSlot[frame][0]++;

        pendingQuads[frame][slot] = quads;
        pendingExpected[frame][slot] = expected;
        pendingSection[frame][slot] = String.format("%d,%d,%d", section.xOffset(), section.yOffset(),
                section.zOffset());
        pendingFirstIndex[frame][slot] = section.getDrawParameters(TerrainRenderType.TRANSLUCENT).firstIndex();
        pendingVertexOffset[frame][slot] = section.getDrawParameters(TerrainRenderType.TRANSLUCENT).vertexOffset();
        pendingSortState[frame][slot] = sortState;
        pendingCamera[frame][slot * 3] = JOBS_CAMERA[jobOrdinal * 3] - section.xOffset();
        pendingCamera[frame][slot * 3 + 1] = JOBS_CAMERA[jobOrdinal * 3 + 1] - section.yOffset();
        pendingCamera[frame][slot * 3 + 2] = JOBS_CAMERA[jobOrdinal * 3 + 2] - section.zOffset();
        verifications++;

        return slot + 1;
    }

    /**
     * Inicio de frame: asegura los buffers de verificacion y LEE los del frame anterior del anillo (N
     * frames despues: la GPU ya termino con ellos, que es la misma espera que usa el banco para el
     * resto de sondas).
     */
    private static void beginFrame() {
        final int frames = Renderer.getFramesNum();

        if (verifyBuffers == null || verifyBuffers.length != frames) {
            if (verifyBuffers != null) {
                for (StorageBuffer buffer : verifyBuffers) {
                    buffer.freeBuffer();
                }
            }

            verifyBuffers = new StorageBuffer[frames];
            mirrorBuffers = new StorageBuffer[frames];
            pendingQuads = new int[frames][VERIFY_SLOTS];
            pendingExpected = new int[frames][VERIFY_SLOTS][];
            pendingSlot = new int[frames][VERIFY_SLOTS];
            pendingSection = new String[frames][VERIFY_SLOTS];
            pendingFirstIndex = new int[frames][VERIFY_SLOTS];
            pendingVertexOffset = new int[frames][VERIFY_SLOTS];
            pendingSortState = new net.vulkanmod.render.vertex.QuadSorter.SortState[frames][VERIFY_SLOTS];
            pendingCamera = new float[frames][VERIFY_SLOTS * 3];

            for (int i = 0; i < frames; i++) {
                verifyBuffers[i] = new StorageBuffer(VERIFY_SLOTS * MAX_QUADS * 2 * 4, MemoryTypes.HOST_MEM);
                mirrorBuffers[i] = new StorageBuffer(VERIFY_SLOTS * MAX_QUADS * QUAD_INDICES * 2,
                        MemoryTypes.HOST_MEM);
            }
        }

        final int frame = Renderer.getCurrentFrame();
        readPending(frame);

        lastFrame = frame;
    }

    /** Presupuesto de verificacion: cuantos huecos quedan en este frame (0 = este sort no se verifica). */
    private static int beginVerification() {
        return verifications >= VERIFY_SORTS ? -1 : 0;
    }

    private static void readPending(int frame) {
        final int slots = pendingSlot[frame][0];

        if (slots <= 0) {
            return;
        }

        // [DELTA] (2026-10-29) LITTLE_ENDIAN EXPLICITO. `ByteBuffer.allocateDirect` nace BIG_ENDIAN y
        // la GPU escribe little-endian: el primer gate leyo 0x20000000 donde la GPU habia escrito 32
        // (el mismo numero con los bytes al reves) y lo publico como "desajuste". El instrumento mentia
        // y el kernel estaba bien; esta linea es la que separa las dos cosas. (x_x)
        ByteBuffer readback = ByteBuffer.allocateDirect(VERIFY_SLOTS * MAX_QUADS * 2 * 4)
                .order(ByteOrder.LITTLE_ENDIAN);
        verifyBuffers[frame].readInto(readback, VERIFY_SLOTS * MAX_QUADS * 2 * 4);
        readback.rewind();

        // La copia del tramo REAL del index buffer (la que lee el draw), con el mismo orden de bytes. (o_o)
        final int mirrorBytes = VERIFY_SLOTS * MAX_QUADS * QUAD_INDICES * 2;
        ByteBuffer indexReadback = ByteBuffer.allocateDirect(mirrorBytes).order(ByteOrder.LITTLE_ENDIAN);
        mirrorBuffers[frame].readInto(indexReadback, mirrorBytes);
        indexReadback.rewind();

        for (int slot = 0; slot < slots; slot++) {
            final int[] expected = pendingExpected[frame][slot];

            if (expected == null) {
                continue;
            }

            final int quads = pendingQuads[frame][slot];
            final int orderBase = slot * MAX_QUADS * 2;
            final int keyBase = orderBase + MAX_QUADS;
            final int indexBase = slot * MAX_QUADS * QUAD_INDICES * 2;

            // --- 1) el ORDEN es una permutacion valida -----------------------------------------
            boolean permutationOk = true;
            int repeated = -1;
            int outOfRange = -1;

            Arrays.fill(permutationSeen, false);

            for (int position = 0; position < quads; position++) {
                final int quad = readback.getInt((orderBase + position) * 4);

                if (quad < 0 || quad >= quads) {
                    permutationOk = false;
                    outOfRange = quad;

                    break;
                }

                if (permutationSeen[quad]) {
                    permutationOk = false;
                    repeated = quad;

                    break;
                }

                permutationSeen[quad] = true;
            }

            // --- 2) los BYTES del index buffer -------------------------------------------------
            boolean indicesOk = true;
            Arrays.fill(permutationSeen, false);

            for (int position = 0; position < quads && indicesOk; position++) {
                final int base = indexBase + position * QUAD_INDICES * 2;
                final int first = indexReadback.getShort(base) & 0xFFFF;

                // Los indices de un quad son 4q + {0,1,2,2,3,0}: el primero tiene que ser multiplo de 4
                // y el quad, estar en rango y sin repetir.
                if ((first & 3) != 0) {
                    indicesOk = false;

                    break;
                }

                final int quad = first >> 2;

                if (quad >= quads || permutationSeen[quad]) {
                    indicesOk = false;

                    break;
                }

                permutationSeen[quad] = true;

                final int[] pattern = QUAD_INDEX_PATTERN;

                for (int k = 0; k < QUAD_INDICES; k++) {
                    final int got = indexReadback.getShort(base + k * 2) & 0xFFFF;

                    if (got != quad * 4 + pattern[k]) {
                        indicesOk = false;

                        break;
                    }
                }
            }

            // --- 3) diferencia con la CPU: DATO, no veredicto ---------------------------------
            int distintos = 0;

            for (int position = 0; position < quads; position++) {
                if (readback.getInt((orderBase + position) * 4) != expected[position]) {
                    distintos++;
                }
            }

            cpuDiffs += distintos;
            cpuCompared += quads;

            // --- 4) la CLAVE: dice si el kernel vio los mismos vertices -------------------------
            // Si la distancia que publica el kernel para la posicion p coincide con la que calcula la
            // CPU para el quad que el kernel puso en p, los dos leen el mismo dato. Si no coincide, el
            // kernel esta mirando otro tramo del buffer (offset mal) y ESO si es un bug de verdad. (x_x)
            final net.vulkanmod.render.vertex.QuadSorter.SortState state = pendingSortState[frame][slot];
            final float[] centers = state == null ? null : state.centers();
            final float cx = pendingCamera[frame][slot * 3];
            final float cy = pendingCamera[frame][slot * 3 + 1];
            final float cz = pendingCamera[frame][slot * 3 + 2];

            long previousKey = -1L;
            boolean monotonic = true;

            if (centers != null && centers.length >= quads * 3) {
                for (int position = 0; position < quads; position++) {
                    final long key = Integer.toUnsignedLong(readback.getInt((keyBase + position) * 4));

                    if (previousKey >= 0L && key < previousKey) {
                        monotonic = false;
                    }

                    previousKey = key;

                    final int quad = readback.getInt((orderBase + position) * 4);
                    final float dX = centers[quad * 3] - cx;
                    final float dY = centers[quad * 3 + 1] - cy;
                    final float dZ = centers[quad * 3 + 2] - cz;
                    final float distSq = dX * dX + dY * dY + dZ * dZ;
                    final long expectedKey = ~sortableKey(distSq);

                    keyCompared++;

                    if (key != expectedKey) {
                        keyDiffs++;
                    }
                }
            }

            if (!monotonic) {
                orderNotMonotonic++;
            }

            if (permutationOk) {
                permutations++;
            } else {
                permutationFailures++;

                Initializer.LOGGER.error("[sort-gpu] ORDEN INVALIDO: seccion={} quads={} repetido={} "
                                + "fueraDeRango={}", pendingSection[frame][slot], quads, repeated, outOfRange);
            }

            if (indicesOk) {
                indicesVerified++;
            } else {
                indexMismatches++;

                Initializer.LOGGER.error("[sort-gpu] INDICES INVALIDOS: seccion={} quads={} "
                                + "firstIndex={} vertexOffset={}", pendingSection[frame][slot], quads,
                        pendingFirstIndex[frame][slot], pendingVertexOffset[frame][slot]);
            }

            pendingExpected[frame][slot] = null;
            pendingQuads[frame][slot] = 0;
            pendingSection[frame][slot] = null;
            pendingFirstIndex[frame][slot] = 0;
            pendingVertexOffset[frame][slot] = 0;
            pendingSortState[frame][slot] = null;
        }

        pendingSlot[frame][0] = 0;

        if (permutations > 0 || indicesVerified > 0) {
            Initializer.LOGGER.info("[sort-gpu] PUERTA: orden valido {}/{} | index del draw valido {}/{} | "
                            + "monotono={} | CLAVE distinta de la CPU {}/{} | diferencia de orden {}/{}",
                    permutations, permutations + permutationFailures, indicesVerified,
                    indicesVerified + indexMismatches, orderNotMonotonic == 0, keyDiffs, keyCompared,
                    cpuDiffs, cpuCompared);
        }
    }

    private static StorageBuffer verifyBufferForFrame() {
        final int frame = Renderer.getCurrentFrame();

        return verifyBuffers[frame];
    }

    private static StorageBuffer mirrorBufferForFrame() {
        final int frame = Renderer.getCurrentFrame();

        return mirrorBuffers[frame];
    }

    /**
     * Copia el tramo del index buffer que el kernel acaba de escribir a un buffer legible por la CPU.
     *
     * <p>Es la mitad que faltaba de la verificacion: el orden que el kernel CALCULA se comprueba con
     * `verify`, y los BYTES que el draw va a LEER se comprueban aqui. Sin esto, escribir en el offset
     * equivocado (o en el buffer equivocado) daria exactamente el mismo log verde y la misma imagen,
     * porque el orden del mallado tambien dibuja geometria valida. (x_x)</p>
     */
    private static void copyIndexRange(VkCommandBuffer commandBuffer, MemoryStack stack, AreaBuffer indices,
                                       int firstIndex, int quads, long dstOffset, StorageBuffer mirror) {
        final long size = (long) quads * QUAD_INDICES * 2L;

        try (MemoryStack local = MemoryStack.stackPush()) {
            VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(1, local);
            barrier.get(0).sType$Default();
            barrier.get(0).srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            barrier.get(0).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            barrier.get(0).buffer(indices.getId());
            barrier.get(0).offset(0L);
            barrier.get(0).size(VK_WHOLE_SIZE);
            barrier.get(0).srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT);
            barrier.get(0).dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT);

            vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, barrier, null);

            VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, local);
            region.get(0).srcOffset((long) firstIndex * 2L);
            region.get(0).dstOffset(dstOffset);
            region.get(0).size(size);

            vkCmdCopyBuffer(commandBuffer, indices.getId(), mirror.getId(), region);

            barrier.get(0).buffer(mirror.getId());
            barrier.get(0).offset(dstOffset);
            barrier.get(0).size(size);
            barrier.get(0).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            barrier.get(0).dstAccessMask(VK_ACCESS_HOST_READ_BIT);

            vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_HOST_BIT, 0, null, barrier, null);
        }
    }

    private static void logUnsupportedOnce() {
        if (rejectsFormat == 1) {
            Initializer.LOGGER.warn("[sort-gpu] formato de vertice no soportado por el kernel "
                    + "(tamano/alineacion); el translucido sigue ordenandose en CPU");
        }
    }

    /**
     * La MISMA transformacion que el kernel: float -> uint ordenable, y complemento porque el orden es
     * de lejos a cerca. Si esta cuenta y la del shader divergen, la comparacion de claves miente. (x_x)
     */
    private static long sortableKey(float distanceSquared) {
        final int bits = Float.floatToRawIntBits(distanceSquared);
        final int ordered = bits < 0 ? ~bits : (bits | 0x80000000);

        return Integer.toUnsignedLong(~ordered);
    }

    private static boolean ensurePipeline() {
        if (pipeline != null) {
            return true;
        }

        if (pipelineFailed) {
            return false;
        }

        try {
            pipeline = new ComputePipeline("basic/translucent_sort/translucent_sort",
                    new int[]{
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                    },
                    PUSH_BYTES);

            return true;
        } catch (Throwable t) {
            pipelineFailed = true;
            Initializer.LOGGER.error("[sort-gpu] no se pudo crear el pipeline del sort", t);

            return false;
        }
    }

    public static int sorts() {
        return sorts;
    }

    /**
     * [DELTA] (2026-10-29) La linea que separa "la bandera esta apagada" de "no habia nada que
     * ordenar". Sin ella, un run sin `[sort-gpu]` es indistinguible de un run donde el sort corrio y no
     * encontro ni una seccion DYNAMIC (que es lo que paso en el banco de paisaje). Se imprime la
     * PRIMERA pasada y luego una de cada {@link #PASS_LOG_PERIOD}. (x_x)
     */
    public static void notePass(int inspected, int accepted) {
        if (!ENABLED) {
            return;
        }

        passes++;

        if (passes == 1 || passes % PASS_LOG_PERIOD == 0) {
            Initializer.LOGGER.info("[sort-gpu] pasada {}: inspeccionadas={} aceptadas={} {}", passes,
                    inspected, accepted, describe());
        }
    }

    public static int failures() {
        return failures;
    }

    public static int verified() {
        return verified;
    }

    public static int mismatches() {
        return mismatches;
    }

    public static String describe() {
        return String.format("sorts=%d grandes=%d impares=%d formato=%d fallos=%d "
                        + "orden_ok=%d orden_mal=%d index_ok=%d index_mal=%d dif_cpu=%d/%d "
                        + "cpu_tareas=%d cpu_ms=%.2f", sorts, rejectsBig, rejectsOdd, rejectsFormat,
                failures, permutations, permutationFailures, indicesVerified, indexMismatches,
                cpuDiffs, cpuCompared,
                net.vulkanmod.render.chunk.build.task.SortTransparencyTask.cpuTasks(),
                net.vulkanmod.render.chunk.build.task.SortTransparencyTask.cpuMillis());
    }

    private static boolean bool(String key, boolean defaultValue) {
        final String value = System.getProperty(key);

        return value == null ? defaultValue : Boolean.parseBoolean(value);
    }

    private static int integer(String key, int defaultValue) {
        final String value = System.getProperty(key);

        if (value == null) {
            return defaultValue;
        }

        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            Initializer.LOGGER.warn("[sort-gpu] valor invalido para {}: {} (se usa {})", key, value, defaultValue);

            return defaultValue;
        }
    }
}
