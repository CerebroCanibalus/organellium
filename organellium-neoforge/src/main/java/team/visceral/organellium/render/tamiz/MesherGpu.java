// [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): MESHER DE TERRENO EN GPU (cubo -> vertices de 16 B).
//
// POR QUE EXISTE: `BuildTask.compile` (CPU) recorria 16^3 bloques con modelos, AO, luz suave, UV y
// color. Con TAMIZ T2-COMPUTE la emision de indices/indirectos ya era GPU pero los VERTICES seguian
// naciendo en CPU. Aqui el trabajo pasa al compute `terrain_build.csh`: un job por seccion "solo
// cubos" (ver `ExtraccionMalla`) escribe sus quads en una salida GPU y el contador se lee por
// readback HOST_MEM `framesNum` frames despues; entonces la CPU solo aparta un segmento en la arena
// compartida y graba UN `vkCmdCopyBuffer` GPU->GPU para copiar los vertices a su sitio.
//
// FLUJO POR FRAME (todo en el command buffer principal, fuera de render pass):
//   preInitFrame -> TaskDispatcher.updateSections -> recibir(CompileResult) => cola `pendientes`
//   frameStart   -> consumirResultados(slot): aplica lo despachado en el uso anterior del slot
//                   despacharPendientes(slot): escribe la rejilla/tinte en HOST_MEM y lanza el compute
// El descriptor de estados (`CatalogoCubos`) se sube una vez por la cola de transferencia.
//
// SINCRONIZACION: slot = currentFrame % framesNum. `beginFrame` espera el fence del slot antes de
// `beginRenderPass`, asi que en `frameStart` la `lectura[slot]` escrita por la GPU `framesNum`
// frames atras ya es visible. `salida`/`contadores` se reutilizan en el mismo slot con barrera WAR.
//
// Gateado por `organellium.mesher.gpu` (default true; kill-switch false). Ante cualquier fallo
// (overflow de quads, excepcion) se APAGA y deja las secciones al mesher de CPU. (o_-)
package team.visceral.organellium.render.tamiz;

import net.minecraft.client.renderer.chunk.VisibilitySet;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.chunk.buffer.UploadManager;
import net.vulkanmod.render.chunk.build.RenderRegion;
import net.vulkanmod.render.chunk.build.task.CompileResult;
import net.vulkanmod.render.chunk.build.task.CompiledSection;
import net.vulkanmod.render.profiling.ChunkBuildStats;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.IndexBuffer;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.queue.TransferQueue;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.IdentityHashMap;

import static org.lwjgl.vulkan.VK10.*;

/**
 * [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): driver del mesher de cubos por compute. (o_-)
 */
public final class MesherGpu {

    public static final boolean ACTIVO = team.visceral.organellium.glue.config.OrganelliumFlags
            .getBoolean("organellium.mesher.gpu", true);

    /** Modo VERIFICAR: el worker hace TAMBIEN la malla de CPU y se comparan los quads GPU vs CPU. (o_-) */
    public static final boolean VERIFICAR = team.visceral.organellium.glue.config.OrganelliumFlags
            .getBoolean("organellium.mesher.gpu.verificar", false);

    public static final int MAX_JOBS = 16;
    private static final int MAX_QUADS = ExtraccionMalla.MAX_QUADS;
    private static final int UINTS_GRID = ExtraccionMalla.CELDAS;
    private static final int UINTS_TINTE = ExtraccionMalla.BLOQUES;
    private static final int UINTS_VARIANTE = ExtraccionMalla.BLOQUES;
    /** [DELTA] TAMIZ T7 FORMAS (2026-12-26): mascara de caras visibles (4 bloques/uint). (o_-) */
    private static final int UINTS_MASCARA = ExtraccionMalla.BLOQUES / 4;
    private static final int MASCARA_BASE = 14080;
    /** [DELTA] TAMIZ T7 FORMAS (2026-12-26): mascara de caras del liquido. (o_-) */
    private static final int UINTS_MASCARA_FL = ExtraccionMalla.BLOQUES / 4;
    private static final int MASCARA_FL_BASE = 15104;
    /** 5832 + 4096 + 4096 = 14024 uints; mascaras en 14080..16128 (63 * 256 uints). (o_-) */
    private static final int ENTRADA_STRIDE_UINTS = 16128;
    private static final int ENTRADA_STRIDE_BYTES = ENTRADA_STRIDE_UINTS * 4;
    /** 2048 quads * 4 vertices * 16 B = 131072 B por capa; 2 capas (A opaco + B TRANSLUCENT).
     *  [DELTA] TAMIZ T6-B MULTI-CAPA (2026-12-26). (o_-) */
    private static final int SALIDA_STRIDE_UINTS = MAX_QUADS * 16 * 2;
    private static final int SALIDA_STRIDE_BYTES = SALIDA_STRIDE_UINTS * 4;
    private static final int CTR_STRIDE_UINTS = 4;
    private static final int CTR_STRIDE_BYTES = CTR_STRIDE_UINTS * 4;
    /** [DELTA] TAMIZ GPU-100 (2026-12-28): +8 B = bInicio/bFin del rango de bIdx de la parte. (^o^) */
    private static final int PUSH_BYTES = 60;
    private static final int WORKGROUPS = ExtraccionMalla.BLOQUES / 64;

    private static final class Job {
        final Trabajo trabajo;
        final CompileResult resultado;
        final ExtraccionMalla.Datos datos;
        /** [DELTA] TAMIZ GPU-100 (2026-12-28): rango [bInicio, bFin) de bIdx que emite esta parte. (^o^) */
        final int bInicio;
        final int bFin;

        Job(Trabajo trabajo, int bInicio, int bFin) {
            this.trabajo = trabajo;
            this.resultado = trabajo.resultado;
            this.datos = trabajo.datos;
            this.bInicio = bInicio;
            this.bFin = bFin;
        }
    }

    /**
     * [DELTA] TAMIZ GPU-100 (2026-12-28): una seccion emitida por la GPU. Normalmente 1 sola parte;
     * si supera `MAX_QUADS` por capa, varias partes (rangos contiguos de bIdx) que se consumen
     * juntas en el mismo slot y van a UN segmento de la arena. (^o^)
     */
    private static final class Trabajo {
        final CompileResult resultado;
        final ExtraccionMalla.Datos datos;
        final Job[] partes;

        Trabajo(CompileResult resultado, ExtraccionMalla.Datos datos, int nPartes) {
            this.resultado = resultado;
            this.datos = datos;
            this.partes = new Job[nPartes];
        }
    }

    // Flag de fallo: apaga el camino GPU hasta reiniciar; nunca deja el mundo sin terreno. (o_-)
    private static volatile boolean fallo;
    private static volatile boolean logPrimero;
    private static volatile boolean logCatalogo;

    private static ComputePipeline pipeline;
    private static boolean pipelineFallo;

    private static int buffersFrames = -1;
    private static StorageBuffer[] entrada;
    private static StorageBuffer[] salida;
    private static StorageBuffer[] contadores;
    private static StorageBuffer[] lectura;
    private static StorageBuffer[] verLectura;
    private static IntBuffer[] entradaInt;
    @SuppressWarnings("unchecked")
    private static Job[][] despachados;
    private static int[] nDespachados;

    private static StorageBuffer descBuf;
    private static int[] tablaSubida;

    private static final ArrayDeque<Job> pendientes = new ArrayDeque<>();
    private static final IdentityHashMap<RenderSection, Trabajo> ultimo = new IdentityHashMap<>();

    // Contadores del instrumento `[tamiz] build gpu`. (o_-)
    private static long totalJobs;
    private static long totalQuads;
    private static long totalAplicados;
    private static long totalFallos;
    private static long totalDescartados;
    /** [DELTA] TAMIZ GPU-100 (2026-12-28): secciones donde la GPU emitio MAS quads que el conteo de
     *  la extraccion (el conteo es una cota superior: sobrecontar es inocuo, subcontar arriesga
     *  overflow). Debe quedarse en 0. (^o^) */
    private static long totalSubestimaciones;

    private MesherGpu() {
    }

    /** [DELTA] TAMIZ GPU-100 (2026-12-28): contadores de POR QUE una seccion no intento GPU. (^o^) */
    private static final java.util.concurrent.atomic.LongAdder[] SIN_GPU =
            new java.util.concurrent.atomic.LongAdder[6];

    static {
        for (int i = 0; i < SIN_GPU.length; i++) {
            SIN_GPU[i] = new java.util.concurrent.atomic.LongAdder();
        }
    }

    /** La vuelve a llamar `BuildTask.compile` al caer al mesher CPU: anota el motivo. (^o^) */
    public static void notaSinGpu() {
        int i;
        if (!ACTIVO) {
            i = 0;
        } else if (fallo) {
            i = 1;
        } else if (!CustomVertexFormat.terrain16Activo()) {
            i = 2;
        } else if (DeviceManager.vkDevice == null) {
            i = 3;
        } else if (!DeviceManager.supportsCoreDrawIndirectCount()) {
            i = 4;
        } else {
            i = 5;
        }
        SIN_GPU[i].increment();
    }

    /** Reparto de motivos por los que una seccion acabo en el mesher CPU. (^o^) */
    public static String resumenSinGpu() {
        return "sinGpu[off=" + SIN_GPU[0].sum() + " fallo=" + SIN_GPU[1].sum()
                + " v16off=" + SIN_GPU[2].sum() + " deviceNull=" + SIN_GPU[3].sum()
                + " sinIndirect=" + SIN_GPU[4].sum() + " catalogo=" + SIN_GPU[5].sum() + "]";
    }

    /** true si una seccion puede intentar el camino GPU (catalogo/flag/limites). (o_-) */
    public static boolean puedeIntentar() {
        if (!ACTIVO || fallo || !CustomVertexFormat.terrain16Activo()) {
            return false;
        }
        if (DeviceManager.vkDevice == null || !DeviceManager.supportsCoreDrawIndirectCount()) {
            return false;
        }
        return CatalogoCubos.motivoGlobal() == null;
    }

    /** Cierra cualquier espera: el unico caso de fallo permanente es un error de GPU/datos. (o_-) */
    public static void desactivar(String motivo) {
        if (!fallo) {
            fallo = true;
            Initializer.LOGGER.error("[tamiz] build gpu: DESACTIVADO ({}); las secciones siguen por el mesher de CPU", motivo);
        }
    }

    public static boolean activoEnEjecucion() {
        return ACTIVO && !fallo;
    }

    /** Limpia las colas (cambio de mundo / `allChanged`). (o_-) */
    public static void limpiar() {
        pendientes.clear();
        ultimo.clear();
        if (despachados != null) {
            for (Job[] lista : despachados) {
                if (lista != null) {
                    java.util.Arrays.fill(lista, null);
                }
            }
        }
        if (nDespachados != null) {
            java.util.Arrays.fill(nDespachados, 0);
        }
    }

    /** Olvida el ultimo job de una seccion (lo llama el camino CPU al aplicar un resultado). (o_-) */
    public static void olvidar(RenderSection section) {
        ultimo.remove(section);
    }

    /**
     * Entrega de un resultado GPU (desde `TaskDispatcher.doSectionUpdate`, hilo de render en
     * preInitFrame). Si la seccion no tiene geometria (0 quads) se aplica AQUI como vacia y
     * devuelve true; si tiene quads queda encolada y devuelve false (se aplicara un par de frames
     * despues en `alInicioDeFrame`). (o_-)
     */
    public static boolean recibir(CompileResult compileResult) {
        if (!activoEnEjecucion()) {
            // el camino GPU se apago despues de que el worker extrajera: rehacer la seccion por CPU. (o_-)
            if (compileResult != null && compileResult.extraccionGpu != null) {
                RenderSection s = compileResult.renderSection;
                olvidar(s);
                s.setDirty(false);
            }
            return false;
        }
        ExtraccionMalla.Datos datos = compileResult.extraccionGpu;
        if (datos == null) {
            return false;
        }
        RenderSection section = compileResult.renderSection;
        if (datos.quads <= 0) {
            olvidar(section);
            aplicarSeccion(compileResult, -1, 0, -1, 0, true);
            return true;
        }
        // [DELTA] TAMIZ GPU-100 (2026-12-28): una seccion = un Trabajo con 1..N partes. (^o^)
        int[] cortes = datos.cortes;
        int nPartes = cortes == null ? 1 : cortes.length / 2;
        Trabajo trabajo = new Trabajo(compileResult, datos, nPartes);
        for (int k = 0; k < nPartes; k++) {
            int ini = cortes == null ? 0 : cortes[k * 2];
            int fin = cortes == null ? ExtraccionMalla.BLOQUES : cortes[k * 2 + 1];
            trabajo.partes[k] = new Job(trabajo, ini, fin);
        }
        ultimo.put(section, trabajo);
        for (int k = 0; k < nPartes; k++) {
            pendientes.add(trabajo.partes[k]);
        }
        totalJobs += nPartes;
        return false;
    }

    /**
     * Sube el catalogo de estados a VRAM cuando haga falta. Se llama al inicio de
     * `TaskDispatcher.updateSections` (hilo de render, antes de `submitUploads`), que es donde la
     * cola de transferencia puede recibir la subida. (o_-)
     */
    public static void sincronizarTabla() {
        if (!ACTIVO || fallo) {
            return;
        }
        if (!CatalogoCubos.listo()) {
            return;
        }
        int[] tabla = CatalogoCubos.tablaGpu();
        if (tabla == null || tabla == tablaSubida) {
            return;
        }
        try {
            int n = CatalogoCubos.nEstados();
            int bytes = tabla.length * 4;
            if (descBuf != null) {
                descBuf.freeBuffer();
            }
            descBuf = new StorageBuffer(bytes, MemoryTypes.GPU_MEM, VK_BUFFER_USAGE_TRANSFER_DST_BIT);
            ByteBuffer src = MemoryUtil.memAlloc(bytes);
            try {
                src.asIntBuffer().put(tabla);
                UploadManager.INSTANCE.recordUpload(descBuf, 0, bytes, src);
            } finally {
                MemoryUtil.memFree(src);
            }
            tablaSubida = tabla;
            if (!logCatalogo) {
                logCatalogo = true;
                Initializer.LOGGER.info(
                        "[tamiz] build gpu: catalogo subido estados={} descriptores={} descBase={} bytes={}",
                        n, CatalogoCubos.nDescriptores(), CatalogoCubos.descBaseUints(), bytes);
            }
        } catch (Throwable t) {
            desactivar("catalogo: " + t);
        }
    }

    /**
     * Punto de entrada de frame (hilo de render, dentro de `Renderer.beginRenderPass` en
     * frameStart, FUERA de render pass y con el fence del slot ya esperado). (o_-)
     */
    public static void alInicioDeFrame(VkCommandBuffer cb) {
        if (!ACTIVO || fallo || cb == null) {
            return;
        }
        if (DeviceManager.vkDevice == null) {
            return;
        }
        try {
            if (!prepararBuffers()) {
                return;
            }
            int frame = Renderer.getCurrentFrame();
            int slot = Math.floorMod(frame, buffersFrames);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                consumirResultados(cb, slot, stack);
                despacharPendientes(cb, slot, stack);
            }
        } catch (Throwable t) {
            desactivar("frame: " + t);
            Initializer.LOGGER.error("[tamiz] build gpu: fallo en el frame", t);
        }
    }

    private static boolean prepararBuffers() {
        int frames = Math.max(1, Renderer.getFramesNum());
        if (entrada != null && buffersFrames == frames) {
            return true;
        }
        liberarBuffers();
        entrada = new StorageBuffer[frames];
        salida = new StorageBuffer[frames];
        contadores = new StorageBuffer[frames];
        lectura = new StorageBuffer[frames];
        verLectura = new StorageBuffer[frames];
        entradaInt = new IntBuffer[frames];
        despachados = new Job[frames][MAX_JOBS];
        nDespachados = new int[frames];
        // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): salida/contadores se copian GPU->GPU y se
        // rellenan con `vkCmdFillBuffer`; lectura/verLectura reciben copias (TRANSFER_DST). Sin
        // estas banderas `vkCmdCopyBuffer`/`vkCmdFillBuffer` son uso invalido del buffer y las
        // copias podian no aterrizar (secciones enteras con los vertices sin copiar). (x_x)
        final int srcDst = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        for (int i = 0; i < frames; i++) {
            entrada[i] = new StorageBuffer(MAX_JOBS * ENTRADA_STRIDE_BYTES, MemoryTypes.HOST_MEM);
            salida[i] = new StorageBuffer(MAX_JOBS * SALIDA_STRIDE_BYTES, MemoryTypes.GPU_MEM, srcDst);
            contadores[i] = new StorageBuffer(MAX_JOBS * CTR_STRIDE_BYTES, MemoryTypes.GPU_MEM, srcDst);
            lectura[i] = new StorageBuffer(MAX_JOBS * CTR_STRIDE_BYTES, MemoryTypes.HOST_MEM,
                    VK_BUFFER_USAGE_TRANSFER_DST_BIT);
            if (VERIFICAR) {
                verLectura[i] = new StorageBuffer(MAX_JOBS * SALIDA_STRIDE_BYTES, MemoryTypes.HOST_MEM,
                        VK_BUFFER_USAGE_TRANSFER_DST_BIT);
            }
            entradaInt[i] = entrada[i].view().asIntBuffer();
        }
        buffersFrames = frames;
        return true;
    }

    private static void liberarBuffers() {
        liberar(entrada);
        liberar(salida);
        liberar(contadores);
        liberar(lectura);
        liberar(verLectura);
        entrada = null;
        salida = null;
        contadores = null;
        lectura = null;
        verLectura = null;
        entradaInt = null;
        despachados = null;
        nDespachados = null;
        buffersFrames = -1;
    }

    private static void liberar(StorageBuffer[] arr) {
        if (arr != null) {
            for (StorageBuffer b : arr) {
                if (b != null) {
                    b.freeBuffer();
                }
            }
        }
    }

    private static boolean asegurarPipeline() {
        if (pipeline != null) {
            return true;
        }
        if (pipelineFallo) {
            return false;
        }
        try {
            pipeline = new ComputePipeline("basic/tamiz_build/terrain_build", new int[]{
                    VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                    VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                    VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                    VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
            }, PUSH_BYTES);
            return true;
        } catch (Throwable t) {
            pipelineFallo = true;
            desactivar("pipeline: " + t);
            return false;
        }
    }

    /**
     * Lee los contadores que dejo el compute en el uso anterior de este slot y aplica cada job:
     * valida, aparta segmento en la arena compartida, graba el `vkCmdCopyBuffer` GPU->GPU y
     * publica la seccion. (o_-)
     */
    private static void consumirResultados(VkCommandBuffer cb, int slot, MemoryStack stack) {
        Job[] lista = despachados[slot];
        int n = nDespachados[slot];
        if (n <= 0) {
            return;
        }
        nDespachados[slot] = 0;
        ByteBuffer lec = lectura[slot].view();
        boolean hubo = false;
        long[] destinos = new long[TerrainRenderType.VALUES.length];
        int nDestinos = 0;
        for (int i = 0; i < n; ) {
            Job primero = lista[i];
            if (primero == null) {
                i++;
                continue;
            }
            // [DELTA] TAMIZ GPU-100 (2026-12-28): las partes de un mismo Trabajo van consecutivas en
            // el slot: se suman sus contadores (A, overflow A, B, overflow B) y se copian a UN
            // segmento de la arena con offsets acumulados. (^o^)
            Trabajo t = primero.trabajo;
            int fin = i + 1;
            while (fin < n && lista[fin] != null && lista[fin].trabajo == t) {
                fin++;
            }
            int nPartes = fin - i;
            int quads = 0;
            int quadsB = 0;
            boolean overflow = false;
            for (int k = i; k < fin; k++) {
                int qa = lec.getInt(k * CTR_STRIDE_BYTES);
                int ova = lec.getInt(k * CTR_STRIDE_BYTES + 4);
                int qb = lec.getInt(k * CTR_STRIDE_BYTES + 8);
                int ovb = lec.getInt(k * CTR_STRIDE_BYTES + 12);
                if (ova != 0 || ovb != 0 || qa > MAX_QUADS || qb > MAX_QUADS) {
                    overflow = true;
                }
                quads += qa;
                quadsB += qb;
            }
            int i0 = i;
            for (int k = i; k < fin; k++) {
                lista[k] = null;
            }
            i = fin;
            RenderSection section = t.resultado.renderSection;
            if (t != ultimo.get(section) || !t.resultado.matchesCurrentSection()) {
                totalDescartados += nPartes;
                continue;
            }
            if (quads > t.datos.quads || quadsB > t.datos.quadsB) {
                // [DELTA] TAMIZ GPU-100 (2026-12-28): el conteo de la extraccion es cota superior
                // (sobrecontar solo parte de mas); si la GPU emite mas, avisar. (^o^)
                totalSubestimaciones++;
                if (totalSubestimaciones <= 8) {
                    Initializer.LOGGER.info(
                            "[tamiz] build gpu SUBESTIMA: seccion=({},{},{}) quads={}/{} quadsB={}/{} partes={}",
                            section.xOffset(), section.yOffset(), section.zOffset(),
                            quads, t.datos.quads, quadsB, t.datos.quadsB, nPartes);
                }
            }
            if (overflow) {
                Initializer.LOGGER.info("[tamiz] build gpu overflow: seccion=({},{},{}) quads={} quadsB={} partes={} esperados={}",
                        section.xOffset(), section.yOffset(), section.zOffset(), quads, quadsB,
                        nPartes, t.datos.quads + t.datos.quadsB);
                totalFallos++;
                desactivar("overflow de quads en una seccion");
                olvidar(section);
                section.setDirty(false);
                continue;
            }
            if (VERIFICAR && t.datos.cpuVerts != null && nPartes == 1) {
                verificar(primero, quads, quadsB, slot, i0);
            }
            TerrainRenderType tipo = TerrainRenderType.VALUES[t.datos.tipo];
            long segA;
            try {
                segA = DrawBuffers.reservarSegmentoGpu(section, tipo, quads * 4 * 16, quads * 6);
            } catch (Throwable th) {
                totalFallos++;
                desactivar("sin hueco en la arena: " + th);
                olvidar(section);
                section.setDirty(false);
                continue;
            }
            if (segA < 0) {
                totalFallos++;
                desactivar("sin hueco en la arena");
                olvidar(section);
                section.setDirty(false);
                continue;
            }
            // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): TRANSLUCENT necesita tramo de indices en
            // SHARED_INDEX (el draw translucido ata ese buffer, no el universal de quads). (o_-)
            if (tipo == TerrainRenderType.TRANSLUCENT) {
                if (DrawBuffers.reservarIndicesTranslucidoGpu(section, quads) < 0) {
                    totalFallos++;
                    desactivar("sin indices translucidos en la arena");
                    olvidar(section);
                    section.setDirty(false);
                    continue;
                }
            }
            long dstBufA = DrawBuffers.sharedVertex(tipo).getId();
            long accA = 0L;
            for (int k = i0; k < fin; k++) {
                int qk = lec.getInt(k * CTR_STRIDE_BYTES);
                if (qk <= 0) {
                    continue;
                }
                TransferQueue.uploadBufferCmd(cb, salida[slot].getId(),
                        (long) k * SALIDA_STRIDE_BYTES, dstBufA, segA + accA * 64L, (long) qk * 64L);
                accA += qk;
            }
            if (quads > 0) {
                boolean visto = false;
                for (int k = 0; k < nDestinos; k++) {
                    if (destinos[k] == dstBufA) {
                        visto = true;
                        break;
                    }
                }
                if (!visto) {
                    destinos[nDestinos++] = dstBufA;
                }
            }
            // [DELTA] TAMIZ T6-B MULTI-CAPA (2026-12-26): capa B (TRANSLUCENT) del mismo job. (o_-)
            if (quadsB > 0) {
                TerrainRenderType tipoB = TerrainRenderType.VALUES[t.datos.tipoB];
                long segB;
                try {
                    segB = DrawBuffers.reservarSegmentoGpu(section, tipoB, quadsB * 4 * 16, quadsB * 6);
                } catch (Throwable th) {
                    totalFallos++;
                    desactivar("sin hueco en la arena (capa B): " + th);
                    olvidar(section);
                    section.setDirty(false);
                    continue;
                }
                if (segB < 0) {
                    totalFallos++;
                    desactivar("sin hueco en la arena (capa B)");
                    olvidar(section);
                    section.setDirty(false);
                    continue;
                }
                if (DrawBuffers.reservarIndicesTranslucidoGpu(section, quadsB) < 0) {
                    totalFallos++;
                    desactivar("sin indices translucidos en la arena (capa B)");
                    olvidar(section);
                    section.setDirty(false);
                    continue;
                }
                long dstBufB = DrawBuffers.sharedVertex(tipoB).getId();
                long accB = 0L;
                for (int k = i0; k < fin; k++) {
                    int qk = lec.getInt(k * CTR_STRIDE_BYTES + 8);
                    if (qk <= 0) {
                        continue;
                    }
                    long srcOffB = (long) k * SALIDA_STRIDE_BYTES + (long) MAX_QUADS * 64L;
                    TransferQueue.uploadBufferCmd(cb, salida[slot].getId(),
                            srcOffB, dstBufB, segB + accB * 64L, (long) qk * 64L);
                    accB += qk;
                }
                boolean visto = false;
                for (int k = 0; k < nDestinos; k++) {
                    if (destinos[k] == dstBufB) {
                        visto = true;
                        break;
                    }
                }
                if (!visto) {
                    destinos[nDestinos++] = dstBufB;
                }
            }
            hubo = true;
            olvidar(section);
            aplicarSeccion(t.resultado, t.datos.tipo, quads, t.datos.tipoB, quadsB, false);
            totalAplicados++;
            totalQuads += quads + quadsB;
        }
        if (hubo) {
            // lo copiado por la cola de transferencia debe verse en el raster y en el sort del
            // translucido (`translucent_sort.csh` lee el vertex buffer). (o_-)
            VkBufferMemoryBarrier.Buffer barr = VkBufferMemoryBarrier.calloc(nDestinos, stack);
            for (int k = 0; k < nDestinos; k++) {
                ponBarrier(barr.get(k), destinos[k], 0L, VK_WHOLE_SIZE,
                        VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT | VK_ACCESS_SHADER_READ_BIT);
            }
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    0, null, barr, null);
        }
    }

    /**
     * Escribe la rejilla/tinte de los pendientes en HOST_MEM, lanza el compute y copia los
     * contadores a `lectura[slot]` para leerlos cuando este slot se reutilice. (o_-)
     */
    private static void despacharPendientes(VkCommandBuffer cb, int slot, MemoryStack stack) {
        if (pendientes.isEmpty()) {
            return;
        }
        int[] tabla = CatalogoCubos.tablaGpu();
        if (descBuf == null || tabla == null || tablaSubida != tabla) {
            return;
        }
        if (!asegurarPipeline()) {
            return;
        }
        IntBuffer in = entradaInt[slot];
        StorageBuffer out = salida[slot];
        StorageBuffer ctr = contadores[slot];
        Job[] lista = despachados[slot];
        int n = 0;
        while (n < MAX_JOBS && !pendientes.isEmpty()) {
            Job primero = pendientes.peek();
            if (primero == null) {
                pendientes.poll();
                continue;
            }
            Trabajo trabajo = primero.trabajo;
            RenderSection section = primero.resultado.renderSection;
            int nPartes = trabajo.partes.length;
            if (trabajo != ultimo.get(section) || !primero.resultado.matchesCurrentSection()) {
                for (int k = 0; k < nPartes && !pendientes.isEmpty(); k++) {
                    pendientes.poll();
                    totalDescartados++;
                }
                continue;
            }
            if (n + nPartes > MAX_JOBS) {
                // [DELTA] TAMIZ GPU-100 (2026-12-28): las partes de un Trabajo se despachan juntas
                // en el mismo slot (asi se consumen como una seccion); si no caben, esperan. (^o^)
                break;
            }
            for (int k = 0; k < nPartes; k++) {
                Job job = pendientes.poll();
                if (job == null) {
                    break;
                }
                int base = n * ENTRADA_STRIDE_UINTS;
                in.put(base, job.datos.cuadricula, 0, UINTS_GRID);
                if (job.datos.hayTinte && job.datos.tinte != null) {
                    in.put(base + UINTS_GRID, job.datos.tinte, 0, UINTS_TINTE);
                }
                if (job.datos.variante != null) {
                    in.put(base + UINTS_GRID + UINTS_TINTE, job.datos.variante, 0, UINTS_VARIANTE);
                }
                if (job.datos.mascara != null) {
                    in.put(base + MASCARA_BASE, job.datos.mascara, 0, UINTS_MASCARA);
                }
                if (job.datos.mascaraFluido != null) {
                    in.put(base + MASCARA_FL_BASE, job.datos.mascaraFluido, 0, UINTS_MASCARA_FL);
                }
                vkCmdFillBuffer(cb, ctr.getId(), (long) n * CTR_STRIDE_BYTES, CTR_STRIDE_BYTES, 0);
                lista[n] = job;
                n++;
            }
        }
        if (n == 0) {
            return;
        }
        // 1) WAR/visibilidad: lo copiado por transferencia el frame pasado desde salida/contadores
        //    termina antes de reescribirlos; lo escrito por CPU en `entrada` (HOST_MEM) y los fills
        //    de contadores se ven antes del compute. (o_-)
        VkBufferMemoryBarrier.Buffer prev = VkBufferMemoryBarrier.calloc(3, stack);
        int np = 0;
        ponBarrier(prev.get(np++), out.getId(), 0L, (long) n * SALIDA_STRIDE_BYTES,
                VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
        ponBarrier(prev.get(np++), ctr.getId(), 0L, (long) n * CTR_STRIDE_BYTES,
                VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT,
                VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        ponBarrier(prev.get(np++), lectura[slot].getId(), 0L, (long) n * CTR_STRIDE_BYTES,
                VK_ACCESS_HOST_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
        prev.limit(np);
        vkCmdPipelineBarrier(cb,
                VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_HOST_BIT
                        | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0, null, prev, null);

        VkBufferMemoryBarrier.Buffer ent = VkBufferMemoryBarrier.calloc(2, stack);
        ponBarrier(ent.get(0), entrada[slot].getId(), 0L, (long) n * ENTRADA_STRIDE_BYTES,
                VK_ACCESS_HOST_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
        ponBarrier(ent.get(1), ctr.getId(), 0L, (long) n * CTR_STRIDE_BYTES,
                VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        vkCmdPipelineBarrier(cb,
                VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, ent, null);

        // 2) UN bind y un dispatch por job (offsets por push constant). (o_-)
        pipeline.bind(cb);
        pipeline.bindResourcesCached(cb,
                new ComputePipeline.BufferResource(descBuf.getId(), 0, VK_WHOLE_SIZE),
                new ComputePipeline.BufferResource(entrada[slot].getId(), 0, VK_WHOLE_SIZE),
                new ComputePipeline.BufferResource(out.getId(), 0, VK_WHOLE_SIZE),
                new ComputePipeline.BufferResource(ctr.getId(), 0, VK_WHOLE_SIZE));
        ByteBuffer push = stack.malloc(PUSH_BYTES);
        for (int i = 0; i < n; i++) {
            Job job = lista[i];
            push.putInt(0, i * ENTRADA_STRIDE_UINTS);
            push.putInt(4, i * ENTRADA_STRIDE_UINTS + UINTS_GRID);
            push.putInt(8, i * SALIDA_STRIDE_UINTS);
            push.putInt(12, i * CTR_STRIDE_UINTS);
            push.putInt(16, MAX_QUADS);
            // [DELTA] TAMIZ T6-C HOJAS (2026-12-26): bit2 = culling de hojas (se congela por job
            // en `Datos.hojasCull` para que conteo y emision usen la misma regla). (o_-)
            push.putInt(20, (job.datos.hayTinte ? 1 : 0) | (job.datos.quadsB > 0 ? 2 : 0)
                    | (job.datos.hojasCull ? 4 : 0));
            push.putInt(24, i * ENTRADA_STRIDE_UINTS + UINTS_GRID + UINTS_TINTE);
            push.putInt(28, CatalogoCubos.descBaseUints());
            // [DELTA] TAMIZ T5 OFFSET (2026-12-26): origen de seccion (bloques) para el jitter
            // OffsetType.XZ (`Mth.getSeed(worldX, 0, worldZ)`). (o_-)
            push.putInt(32, job.resultado.renderSection.xOffset());
            push.putInt(36, job.resultado.renderSection.zOffset());
            // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): base de la tabla SIN de `Mth.sin/cos` en el
            // SSBO de descriptores (paridad del UV de flujo). (o_-)
            push.putInt(40, CatalogoCubos.senoBaseUints());
            // [DELTA] TAMIZ T7 FORMAS (2026-12-26): base de la mascara de caras visibles. (o_-)
            push.putInt(44, i * ENTRADA_STRIDE_UINTS + MASCARA_BASE);
            // [DELTA] TAMIZ T7 FORMAS (2026-12-26): base de la mascara de caras del liquido. (o_-)
            push.putInt(48, i * ENTRADA_STRIDE_UINTS + MASCARA_FL_BASE);
            // [DELTA] TAMIZ GPU-100 (2026-12-28): rango [bInicio, bFin) de bloques de esta parte. (^o^)
            push.putInt(52, job.bInicio);
            push.putInt(56, job.bFin);
            pipeline.pushConstants(cb, push);
            pipeline.dispatch(cb, WORKGROUPS, 1, 1);
        }
        nDespachados[slot] = n;

        // 3) contadores -> lectura[slot] (HOST_MEM) y barrera para lectura de CPU tras el fence. (o_-)
        VkBufferMemoryBarrier.Buffer sal = VkBufferMemoryBarrier.calloc(2, stack);
        ponBarrier(sal.get(0), out.getId(), 0L, (long) n * SALIDA_STRIDE_BYTES,
                VK_ACCESS_SHADER_WRITE_BIT,
                VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT
                        | VK_ACCESS_SHADER_READ_BIT);
        ponBarrier(sal.get(1), ctr.getId(), 0L, (long) n * CTR_STRIDE_BYTES,
                VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_VERTEX_INPUT_BIT
                        | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0, null, sal, null);
        try (MemoryStack stack2 = MemoryStack.stackPush()) {
            org.lwjgl.vulkan.VkBufferCopy.Buffer copia =
                    org.lwjgl.vulkan.VkBufferCopy.calloc(1, stack2);
            copia.get(0).srcOffset(0L).dstOffset(0L).size((long) n * CTR_STRIDE_BYTES);
            vkCmdCopyBuffer(cb, ctr.getId(), lectura[slot].getId(), copia);
            if (VERIFICAR && verLectura[slot] != null) {
                for (int i = 0; i < n; i++) {
                    Job j = lista[i];
                    if (j != null && j.datos.cpuVerts != null && j.datos.cpuQuads > 0) {
                        int bytes = Math.min(j.datos.cpuQuads, MAX_QUADS) * 64;
                        copia.get(0).srcOffset((long) i * SALIDA_STRIDE_BYTES)
                                .dstOffset((long) i * SALIDA_STRIDE_BYTES).size(bytes);
                        vkCmdCopyBuffer(cb, out.getId(), verLectura[slot].getId(), copia);
                    }
                    if (j != null && j.datos.cpuVertsB != null && j.datos.cpuQuadsB > 0) {
                        int bytesB = Math.min(j.datos.cpuQuadsB, MAX_QUADS) * 64;
                        long offB = (long) i * SALIDA_STRIDE_BYTES + (long) MAX_QUADS * 64L;
                        copia.get(0).srcOffset(offB).dstOffset(offB).size(bytesB);
                        vkCmdCopyBuffer(cb, out.getId(), verLectura[slot].getId(), copia);
                    }
                }
            }
        }
        VkBufferMemoryBarrier.Buffer fin = VkBufferMemoryBarrier.calloc(VERIFICAR && verLectura[slot] != null ? 2 : 1, stack);
        ponBarrier(fin.get(0), lectura[slot].getId(), 0L, (long) n * CTR_STRIDE_BYTES,
                VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
        if (VERIFICAR && verLectura[slot] != null) {
            ponBarrier(fin.get(1), verLectura[slot].getId(), 0L, (long) MAX_JOBS * SALIDA_STRIDE_BYTES,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
        }
        vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_PIPELINE_STAGE_HOST_BIT, 0, null, fin, null);

        if (!logPrimero) {
            logPrimero = true;
            Initializer.LOGGER.info("[tamiz] build gpu: primer despacho jobs={} (cubo->vertices en compute)",
                    n);
        }
        int periodoLog = VERIFICAR ? 31 : 255;
        if ((totalJobs & periodoLog) < n) {
            if (VERIFICAR) {
                Initializer.LOGGER.info("[tamiz] build gpu: jobs={} aplicados={} quads={} pendientes={} fallos={} descartados={} subest={} | verificar: secciones={} iguales={} difs={} rot={} fluidas={} fluidas_ok={} mixtas={}",
                        totalJobs, totalAplicados, totalQuads, pendientes.size(), totalFallos, totalDescartados,
                        totalSubestimaciones,
                        VER_SECCIONES.get(), VER_IGUALES.get(), VER_DIFS.get(), VER_ROT.get(),
                        VER_FLUIDAS.get(), VER_FLUIDAS_OK.get(), VER_MIXTAS.get());
            } else {
                Initializer.LOGGER.info("[tamiz] build gpu: jobs={} aplicados={} quads={} pendientes={} fallos={} descartados={} subest={} | {}",
                        totalJobs, totalAplicados, totalQuads, pendientes.size(), totalFallos, totalDescartados,
                        totalSubestimaciones, ExtraccionMalla.resumen());
            }
        }
    }

    /**
     * Publica la seccion como hace `TaskDispatcher.doSectionUpdate` tras subir la geometria:
     * resetea capas sin geometria, actualiza flags/visibilidad, espeja la tabla y avisa al grafo.
     */
    private static void aplicarSeccion(CompileResult compileResult, int tipo, int quads,
                                       int tipoB, int quadsB, boolean vacia) {
        RenderSection section = compileResult.renderSection;
        net.vulkanmod.render.chunk.ChunkArea area = section.getChunkArea();
        boolean firstBuild = !section.isCompiled();
        if (area != null) {
            for (TerrainRenderType rt : TerrainRenderType.VALUES) {
                if (vacia || (rt.ordinal() != tipo && rt.ordinal() != tipoB)) {
                    section.getDrawParameters(rt).reset(area, rt);
                }
            }
        }
        compileResult.marcarVacia(vacia || (quads <= 0 && quadsB <= 0));
        compileResult.updateSection();
        for (TerrainRenderType rt : TerrainRenderType.VALUES) {
            section.publishDrawParameters(rt);
        }
        if (compileResult.dirtySinceNanos != 0L) {
            ChunkBuildStats.recordRebuildLatency(System.nanoTime() - compileResult.dirtySinceNanos,
                    compileResult.fromPlayer);
        }
        if (compileResult.scheduledNanos != 0L) {
            ChunkBuildStats.recordPipelineLatency(System.nanoTime() - compileResult.scheduledNanos);
        }
        if (firstBuild && Initializer.CONFIG.chunkFadeIn) {
            section.markFadeStart(System.nanoTime());
        }
        WorldRenderer.bumpGeometryVersion();
        WorldRenderer wr = WorldRenderer.getInstance();
        if (wr != null) {
            wr.scheduleGraphUpdate();
        }
    }

    /** [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): secciones verificadas que traen liquido. (o_-) */
    private static final java.util.concurrent.atomic.AtomicLong VER_FLUIDAS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong VER_FLUIDAS_OK =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong VER_SECCIONES =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong VER_IGUALES =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong VER_DIFS =
            new java.util.concurrent.atomic.AtomicLong();
    /** [DELTA] TAMIZ T6-C (2026-12-26): secciones donde la UNICA diferencia es el truncado de luz
     *  1/16 por ruido float de modelos rotados en la CPU (ver `soloLuzRotada`). (o_-) */
    private static final java.util.concurrent.atomic.AtomicLong VER_ROT =
            new java.util.concurrent.atomic.AtomicLong();
    /** [DELTA] TAMIZ T7 WATERLOGGED (2026-12-26): secciones verificadas con plantilla+fluido. (o_-) */
    private static final java.util.concurrent.atomic.AtomicLong VER_MIXTAS =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): compara los quads que emitio la GPU con los que
     * emitio el mesher de CPU para la misma seccion (modo VERIFICAR). Multiset de quads (64 B
     * cada uno, ordenados lexicograficamente: el orden dentro de la seccion no es determinista).
     * (o_-)
     */
    private static void verificar(Job job, int quadsA, int quadsB, int slot, int indiceSlot) {
        long nsec = VER_SECCIONES.incrementAndGet();
        ExtraccionMalla.Datos datos = job.datos;
        boolean eraFluida = datos.quadsFluido > 0;
        if (eraFluida) {
            VER_FLUIDAS.incrementAndGet();
        }
        RenderSection sec = job.resultado.renderSection;
        String donde = "sec=(" + sec.xOffset() + "," + sec.yOffset() + "," + sec.zOffset() + ")";
        // visibilidad (long de bits) CPU vs extraccion
        if (datos.cpuVis != 0L) {
            long visGpu = 0L;
            try {
                visGpu = ((net.vulkanmod.interfaces.VisibilitySetExtended) datos.visibilidad).getVisibility();
            } catch (Throwable ignored) {
            }
            if (visGpu != datos.cpuVis && VER_SECCIONES.get() < 40) {
                Initializer.LOGGER.info("[tamiz] build verificar VIS {} gpu={} cpu={}", donde,
                        Long.toHexString(visGpu), Long.toHexString(datos.cpuVis));
            }
        }
        java.nio.ByteBuffer gbuf = verLectura[slot].view().order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int ra = verificarCapa(donde, sec, datos.cpuVerts, datos.cpuQuads, datos.cpuTipo,
                quadsA, datos.tipo, gbuf, (long) indiceSlot * SALIDA_STRIDE_BYTES);
        // [DELTA] TAMIZ T6-B MULTI-CAPA (2026-12-26): capa B (TRANSLUCENT). (o_-)
        int rb = 1;
        if (ra != 0 && datos.quadsB > 0) {
            rb = verificarCapa(donde + " capaB", sec, datos.cpuVertsB, datos.cpuQuadsB,
                    datos.cpuTipoB, quadsB, datos.tipoB, gbuf,
                    (long) indiceSlot * SALIDA_STRIDE_BYTES + (long) MAX_QUADS * 64L);
        }
        int r = ra == 0 ? 0 : ((rb == 0) ? 0 : ((ra == 2 || rb == 2) ? 2 : 1));
        if (job.datos.mixtos > 0) {
            VER_MIXTAS.incrementAndGet();
        }
        if (r != 0) {
            VER_IGUALES.incrementAndGet();
            if (r == 2) {
                VER_ROT.incrementAndGet();
            }
            if (eraFluida) {
                VER_FLUIDAS_OK.incrementAndGet();
            }
        } else {
            VER_DIFS.incrementAndGet();
            Initializer.LOGGER.info("[tamiz] build verificar DIF {} (secciones ver={} iguales={} difs={})",
                    donde, nsec, VER_IGUALES.get(), VER_DIFS.get());
        }
    }

    /**
     * Compara UNA capa: cuenta/tipo y multiset de quads (64 B) GPU vs CPU. Si el multiset exacto no
     * casa, prueba la tolerancia `soloLuzRotada` y devuelve 2 (solo truncado de luz rotado).
     * Devuelve 0 = DIF, 1 = igual exacto, 2 = igual salvo el truncado de luz de modelos rotados.
     * (o_-)
     */
    private static int verificarCapa(String donde, RenderSection sec, byte[] cpuVerts,
            int cpuQuads, int cpuTipo, int quadsGpu, int tipoGpu, java.nio.ByteBuffer gbuf,
            long gbase) {
        if (cpuVerts == null || cpuQuads <= 0) {
            if (quadsGpu == 0) {
                return 1;
            }
            Initializer.LOGGER.info("[tamiz] build verificar DIF {} quads gpu={} cpu=0 tipo gpu={}",
                    donde, quadsGpu, tipoGpu);
            return 0;
        }
        if (quadsGpu != cpuQuads || tipoGpu != cpuTipo) {
            Initializer.LOGGER.info("[tamiz] build verificar DIF {} quads gpu={} cpu={} tipo gpu={} cpu={}",
                    donde, quadsGpu, cpuQuads, tipoGpu, cpuTipo);
            return 0;
        }
        int nq = quadsGpu;
        int[][] cpu = new int[nq][16];
        java.nio.ByteBuffer cbuf = java.nio.ByteBuffer.wrap(cpuVerts)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int q = 0; q < nq; q++) {
            for (int k = 0; k < 16; k++) {
                cpu[q][k] = cbuf.getInt((q * 16 + k) * 4);
            }
        }
        int[][] gpu = new int[nq][16];
        for (int q = 0; q < nq; q++) {
            for (int k = 0; k < 16; k++) {
                gpu[q][k] = gbuf.getInt((int) (gbase + (q * 16 + k) * 4L));
            }
        }
        java.util.HashMap<QKey, Integer> cuenta = new java.util.HashMap<>();
        for (int q = 0; q < nq; q++) {
            QKey k = new QKey(rotarMin(cpu[q]));
            cuenta.merge(k, 1, Integer::sum);
        }
        for (int q = 0; q < nq; q++) {
            QKey k = new QKey(rotarMin(gpu[q]));
            Integer c = cuenta.get(k);
            if (c == null || c == 0) {
                cuenta.merge(k, -1, Integer::sum);
            } else {
                cuenta.put(k, c - 1);
            }
        }
        int sobranCpu = 0;
        int sobranGpu = 0;
        for (java.util.Map.Entry<QKey, Integer> e : cuenta.entrySet()) {
            int v = e.getValue();
            if (v > 0) {
                sobranCpu += v;
            } else if (v < 0) {
                sobranGpu += -v;
            }
        }
        if (sobranCpu == 0 && sobranGpu == 0) {
            return 1;
        }
        // [DELTA] TAMIZ T6-C (2026-12-26): tolerancia acotada: la CPU usa un blend float para los
        // modelos rotados (x/y de blockstate -> coordenadas 0.99999994 / 5.96e-8) y trunca la luz
        // 1/16 por debajo del entero; la GPU calcula el entero exacto. Si TODOS los quads sobrantes
        // casan con `soloLuzRotada`, la seccion es igual salvo ese truncado. (o_-)
        if (sobranCpu == sobranGpu && sobranCpu > 0 && sobranCpu <= 512) {
            int[][] lc = new int[sobranCpu][];
            int[][] lg = new int[sobranGpu][];
            int ic = 0;
            int ig = 0;
            for (java.util.Map.Entry<QKey, Integer> e : cuenta.entrySet()) {
                int v = e.getValue();
                for (int k = 0; k < v; k++) {
                    lc[ic++] = e.getKey().q;
                }
                for (int k = 0; k < -v; k++) {
                    lg[ig++] = e.getKey().q;
                }
            }
            boolean[] usado = new boolean[lg.length];
            boolean todos = true;
            for (int a = 0; a < lc.length && todos; a++) {
                boolean hallado = false;
                for (int b = 0; b < lg.length; b++) {
                    if (!usado[b] && soloLuzRotada(lc[a], lg[b])) {
                        usado[b] = true;
                        hallado = true;
                        break;
                    }
                }
                if (!hallado) {
                    todos = false;
                }
            }
            if (todos) {
                return 2;
            }
        }
        int mostrados = 0;
        for (java.util.Map.Entry<QKey, Integer> e : cuenta.entrySet()) {
            int v = e.getValue();
            if (v > 0) {
                if (mostrados < 2 && VER_DIFS.get() < 8) {
                    mostrados++;
                    Initializer.LOGGER.info("[tamiz] build verificar soloCPU {} x{} {} bloque={}",
                            donde, v, describeQuad(e.getKey().q), bloqueDe(sec, e.getKey().q));
                }
            } else if (v < 0) {
                if (mostrados < 4 && VER_DIFS.get() < 8) {
                    mostrados++;
                    Initializer.LOGGER.info("[tamiz] build verificar soloGPU {} x{} {} bloque={}",
                            donde, -v, describeQuad(e.getKey().q), bloqueDe(sec, e.getKey().q));
                }
            }
        }
        Initializer.LOGGER.info("[tamiz] build verificar DIF {} quads={} soloCPU={} soloGPU={}",
                donde, nq, sobranCpu, sobranGpu);
        return 0;
    }

    /**
     * [DELTA] TAMIZ T6-C (2026-12-26): dos quads (ya normalizados con `rotarMin`) son iguales
     * salvo 1/16 de luz (unidad de luz de bloque/cielo): cada vertice puede tener el nibble de luz
     * de bloque y el byte de cielo (cielo<<4 | altura) a +-1; pos/color/uv/material/ola deben ser
     * identicos. Causas medidas: (1) la CPU mezcla con floats los modelos rotados (x/y de
     * blockstate -> coordenadas 0.99999994) y trunca 1/16 por debajo; (2) borde exacto 240.0 en
     * el blend de altura del agua (1 ulp de diferencia en la altura). (o_-)
     */
    private static boolean soloLuzRotada(int[] cpu, int[] gpu) {
        for (int v = 0; v < 4; v++) {
            int o = v * 4;
            if (cpu[o] != gpu[o] || cpu[o + 2] != gpu[o + 2] || cpu[o + 3] != gpu[o + 3]) {
                return false;
            }
            int a = cpu[o + 1];
            int b = gpu[o + 1];
            if (a == b) {
                continue;
            }
            // fuera de los bits de luz (4..19) todo igual, y la ola (12..15) igual
            if (((a ^ b) & ~0x000FFFF0) != 0) {
                return false;
            }
            if (((a >>> 12) & 0xF) != ((b >>> 12) & 0xF)) {
                return false;
            }
            int blA = (a >>> 4) & 0xF;
            int blB = (b >>> 4) & 0xF;
            int slA = (((a >>> 8) & 0xF) << 4) | ((a >>> 16) & 0xF);
            int slB = (((b >>> 8) & 0xF) << 4) | ((b >>> 16) & 0xF);
            boolean blOk = Math.abs(blA - blB) <= 1;
            boolean slOk = Math.abs(slA - slB) <= 1;
            if (!blOk || !slOk) {
                return false;
            }
        }
        return true;
    }

    /** Bloque (estado + luz cruda) bajo el quad, para diagnostico. (o_-) */
    private static String bloqueDe(RenderSection sec, int[] q) {
        int minx = 1 << 20, miny = 1 << 20, minz = 1 << 20;
        int minX = 0, minY = 0, minZ = 0;
        for (int v = 0; v < 4; v++) {
            int o = v * 4;
            int w0 = q[o];
            int w1 = q[o + 1];
            int qx = w0 & 0xFFF;
            int qy = (w0 >>> 12) & 0xFFF;
            int qz = ((w0 >>> 24) & 0xFF) | ((w1 & 0xF) << 8);
            if (v == 0) {
                minX = qx;
                minY = qy;
                minZ = qz;
            }
            minx = Math.min(minx, qx);
            miny = Math.min(miny, qy);
            minz = Math.min(minz, qz);
        }
        int bx = minx >> 7;
        int by = miny >> 7;
        int bz = minz >> 7;
        try {
            net.minecraft.world.level.Level lvl = WorldRenderer.getLevel();
            if (lvl == null) {
                return "sin_mundo";
            }
            net.minecraft.core.BlockPos p = new net.minecraft.core.BlockPos(
                    sec.xOffset() + bx, sec.yOffset() + by, sec.zOffset() + bz);
            net.minecraft.world.level.block.state.BlockState st = lvl.getBlockState(p);
            int bl = lvl.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, p);
            int sl = lvl.getBrightness(net.minecraft.world.level.LightLayer.SKY, p);
            return bx + "," + by + "," + bz + " " + st + " luz=" + bl + "/" + sl;
        } catch (Throwable t) {
            return "err:" + t;
        }
    }

    private static final class QKey {
        final int[] q;
        final int hash;

        QKey(int[] q) {
            this.q = q;
            this.hash = java.util.Arrays.hashCode(q);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof QKey k && java.util.Arrays.equals(this.q, k.q);
        }

        @Override
        public int hashCode() {
            return this.hash;
        }
    }

    /**
     * Normaliza un quad a la rotacion ciclica minima de sus 4 vertices: el mismo quad con los
     * vertices desplazados (mismo sentido de giro) es el mismo quad. (o_-)
     */
    private static int[] rotarMin(int[] q) {
        int[] mejor = null;
        for (int r = 0; r < 4; r++) {
            int[] cand = new int[16];
            for (int v = 0; v < 4; v++) {
                int o = ((v + r) & 3) * 4;
                System.arraycopy(q, o, cand, v * 4, 4);
            }
            if (mejor == null) {
                mejor = cand;
                continue;
            }
            for (int k = 0; k < 16; k++) {
                if (cand[k] != mejor[k]) {
                    if (cand[k] < mejor[k]) {
                        mejor = cand;
                    }
                    break;
                }
            }
        }
        return mejor;
    }

    /** Resumen legible de un quad (16 uints: 4 vertices de 16 B). (o_-) */
    private static String describeQuad(int[] q) {
        StringBuilder sb = new StringBuilder();
        for (int v = 0; v < 4; v++) {
            int o = v * 4;
            int w0 = q[o];
            int w1 = q[o + 1];
            int w2 = q[o + 2];
            int w3 = q[o + 3];
            int qx = w0 & 0xFFF;
            int qy = (w0 >>> 12) & 0xFFF;
            int qz = ((w0 >>> 24) & 0xFF) | ((w1 & 0xF) << 8);
            int block = (w1 >>> 4) & 0xF;
            int sky = (w1 >>> 8) & 0xF;
            int wave = (w1 >>> 12) & 0xF;
            int height = (w1 >>> 16) & 0xF;
            int r5 = (w1 >>> 20) & 0x1F;
            int g6 = (w1 >>> 25) & 0x3F;
            int b5 = ((w1 >>> 31) & 1) | ((w2 & 0xF) << 1);
            int qu = (w2 >>> 4) & 0xFFF;
            int qv = (w2 >>> 16) & 0xFFF;
            int qmu = ((w2 >>> 28) & 0xF) | ((w3 & 0x3F) << 4);
            int qmv = (w3 >>> 6) & 0x3FF;
            int mat = (w3 >>> 16) & 3;
            sb.append("v").append(v).append("{pos=").append(qx / 128.0).append(',').append(qy / 128.0)
                    .append(',').append(qz / 128.0).append(" L=").append(block).append('/').append(sky)
                    .append(" w=").append(wave).append(" h=").append(height).append(" rgb=").append(r5)
                    .append('/').append(g6).append('/').append(b5).append(" uv=").append(qu).append(',')
                    .append(qv).append(" mid=").append(qmu).append(',').append(qmv).append(" m=").append(mat)
                    .append("} ");
        }
        return sb.toString();
    }

    private static void ponBarrier(VkBufferMemoryBarrier entry, long buffer, long offset,
                                   long size, int srcAccess, int dstAccess) {
        entry.sType$Default();
        entry.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        entry.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        entry.srcAccessMask(srcAccess);
        entry.dstAccessMask(dstAccess);
        entry.buffer(buffer);
        entry.offset(offset);
        entry.size(size);
    }
}
