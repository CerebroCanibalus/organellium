// [DELTA] P3 (2026-10-20): EL FAR TIER - el grafo de celdas con propagacion (el "cluster" del paper).
// Ver docs/plans/luz-diseno-final-2026-10-20.md (P3).
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_STORAGE_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
import static org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED;
import static org.lwjgl.vulkan.VK10.VK_WHOLE_SIZE;
import static org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier;

/**
 * El FAR TIER: una segunda volumen de luz, COARSO (celdas de 8x8x8 bloques), que TRANSPORTA la luz
 * por el mundo.
 *
 * <p><b>Que compra</b> (las tres cosas que el near tier no puede hacer):
 * <ul>
 *   <li><b>DISTANCIA</b>: la luz llega mas lejos y <b>gira las esquinas</b> (el near tier es un march
 *       en linea recta: la luz no dobla un pasillo).</li>
 *   <li><b>COLOR</b>: la luz transportada lleva el color => el rebote de color (la pared roja que tine
 *       la sala) sale del MISMO mecanismo.</li>
 *   <li><b>ACTUALIZACIONES</b>: el grafo se resuelve con K iteraciones por frame sobre celdas (no con
 *       re-horneados de secciones enteras) => la luz se actualiza en frames, no en décimas.</li>
 * </ul>
 *
 * <p><b>La ecuacion</b> (por celda {@code c}, con la fuente {@code E[c]} = el promedio de las
 * muestras del near tier que caen en la celda):
 * <pre>L'[c] = E[c] + SUM_6( w(c,n) * att * L[n] )</pre>
 * donde {@code w} es la APERTURA de la cara entre las dos celdas (0 = muro, 1 = sala) y {@code att} es
 * la atenuacion por celda (el knob de DISTANCIA).
 *
 * <p><b>El total vs el transportado</b>: {@code L} guarda el TOTAL (directo + transportado). Lo que se
 * suma al near tier es {@code L - E} (SOLO lo transportado): el near tier ya tiene la luz directa de
 * esa celda, y sumarla otra vez seria doble cuenta.
 *
 * <p><b>Las imagenes</b> (4, todas de 64x32 = 2048 texeles = una por celda): {@code E} (la fuente),
 * {@code open} (la apertura), y las dos del ping-pong de la luz.
 *
 * <p><b>El anillo</b>: el slot de una celda es su posicion de MUNDO modulo la rejilla (como el del near
 * tier) => al mover la caja no se invalida lo calculado, solo hay que RESETEAR la luz (la celda del
 * mundo cambio de contenido en el slot).
 */
public final class OrganelliumFarField {

    /** Kill-switch del far tier (default ON). */
    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.far", "true"));

    /**
     * La atenuacion por celda (0..1): el knob de DISTANCIA. Con celdas de 8 bloques y 0,94, la luz
     * transportada viaja ~130 bloques antes de morir; con 0,80, ~35.
     *
     * <p>[DELTA] P4-fix (2026-10-20): EL VALOR BAJA A 0,50. Con la iteracion NORMALIZADA (el promedio
     * ponderado de los vecinos), el punto fijo es L = E/(1-att): con att=0,94 => 16 veces la fuente =>
     * saturaba a 1 en todo el volumen => el "transportado" valia ~0,45 en todas partes => el VELO GRIS
     * que seguia al jugador y las cuevas sin oscuridad. Con 0,50 el maximo de L es 2 veces la fuente
     * (la transportada es comparable a la directa, sin tapar nada) y la luz sigue viajando ~80
     * bloques. (El 0,94 original venia de una suma de 6 vecinos SIN normalizar: con 6*0,94 = 5,6 la
     * iteracion DIVERGIA de verdad.)
     */
    public static final float ATT =
            Float.parseFloat(System.getProperty("organellium.light.far.att", "0.50"));

    /**
     * El peso de la luz TRANSPORTADA en la composicion final (0..1). Con 0,45 el rebote se nota sin
     * competir con la luz directa.
     */
    public static final float K_FAR =
            Float.parseFloat(System.getProperty("organellium.light.far.weight", "0.45"));

    /** Cuantas iteraciones de Jacobi por frame (la propagacion es progresiva: la luz tarda en llegar). */
    public static final int ITERATIONS =
            Math.max(1, Math.min(32, Integer.getInteger("organellium.light.far.iterations", 8)));

    /** El atlas: 64 x 32 texeles = 2048 celdas (16 x 8 x 16). */
    public static final int ATLAS_W = 64;
    public static final int ATLAS_H = 32;

    private static final int MODE_SOURCE = 0;
    private static final int MODE_ITERATE = 1;
    private static final int MODE_BLUR = 2;     // la gaussiana de 9 taps sobre la LUZ (la presentacion)
    private static final int MODE_BLUR_E = 3;   // la gaussiana de 9 taps sobre la FUENTE
    private static final int MODE_RESET = 4;     // la luz arranca en la fuente

    private static final int PUSH_SIZE = 8 * Integer.BYTES;
    private static final ByteBuffer PUSH = ByteBuffer.allocateDirect(PUSH_SIZE).order(ByteOrder.nativeOrder());

    private static VulkanImage source;
    private static VulkanImage sourceBlur;
    private static VulkanImage display;
    private static VulkanImage openness;
    private static VulkanImage lightA;
    private static VulkanImage lightB;
    private static ComputePipeline pipeline;
    private static boolean failed;

    /** 0 = la luz esta en `lightA`, 1 = en `lightB` (el ping-pong). */
    private static int parity;

    private static long iterationsRun;
    private static long sourceRuns;

    /**
     * [DELTA] P4-fix (2026-10-20): el throttle de la FUENTE (cuantos frames entre recalculos).
     * La fuente es 131.000 lecturas + 393.000 pruebas de oclusion: recalcularla en cada frame (durante
     * una tormenta de hornedos) era el mayor consumidor de la GPU.
     */
    private static final int SOURCE_MIN_FRAMES = 3;
    private static long frameNo;
    private static long lastSourceFrame = -1000;

    private OrganelliumFarField() {
    }

    /** La imagen con la luz ACTUAL (la que se suma al near tier). */
    public static VulkanImage light() {
        return parity == 0 ? lightA : lightB;
    }

    /**
     * LA PRESENTACION: la luz ya blurada (la gaussiana de 9 taps) => la que ve el jugador.
     *
     * <p>POR QUE UN ATLAS APARTE: el blur NO puede aplicarse al estado de la simulacion (se difuminaria
     * sin parar, frame a frame: la luz se "derretiria"). Se calcula una COPIA blurada para ver y la
     * simulacion sigue con el estado crudo.
     */
    public static VulkanImage displayImage() {
        return display;
    }

    /** La FUENTE (E) del far tier: lo que se resta al total para quedarse con lo transportado. */
    public static VulkanImage sourceImage() {
        // La fuente SUAVIZADA (la que usa la simulacion y la que se resta al total).
        return sourceBlur;
    }

    /** La otra (la que se escribe en la proxima iteracion). */
    private static VulkanImage other() {
        return parity == 0 ? lightB : lightA;
    }

    public static boolean ready() {
        return source != null && sourceBlur != null && display != null && openness != null
                && lightA != null && lightB != null;
    }

    private static boolean ensureImages() {
        if (source != null) {
            return true;
        }
        try {
            source = newImage();
            sourceBlur = newImage();
            display = newImage();
            openness = newImage();
            lightA = newImage();
            lightB = newImage();
            Initializer.LOGGER.info("[OrganelliumFarField] far tier listo: {} celdas ({}x{}x{}), atlas {}x{}, "
                            + "att={} k_far={} iteraciones={}",
                    ATLAS_W * ATLAS_H, 16, 8, 16, ATLAS_W, ATLAS_H, ATT, K_FAR, ITERATIONS);
            return true;
        } catch (Throwable t) {
            failed = true;
            Initializer.LOGGER.error("[OrganelliumFarField] no se pudieron crear los atlas del far tier", t);
            return false;
        }
    }

    private static VulkanImage newImage() {
        // UNORM (no UINT): el far tier trabaja en floats (la propagacion es iterativa y fraccionaria).
        // El filtro lineal esta DESACTIVADO: el atlas haria sangrar entre celdas (que son zonas del
        // mundo distintas). El muestreo trilineal se hace a mano en el compute.
        return VulkanImage.builder(ATLAS_W, ATLAS_H)
                .setFormat(VK_FORMAT_R8G8B8A8_UNORM)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
    }

    private static boolean ensurePipeline() {
        if (pipeline != null) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            pipeline = new ComputePipeline("basic/field_far/field_far",
                    new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                            VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                            VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                            // [DELTA] P3-fix (2026-10-20): LA MASCARA DE TILES VALIDOS (un bit por
                            // slot del anillo). Sin ella el far tier transportaba la basura de los
                            // tiles sin hornear => el velo gris y las cuevas iluminadas.
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                    PUSH_SIZE);
            return true;
        } catch (Throwable t) {
            failed = true;
            Initializer.LOGGER.error("[OrganelliumFarField] no se pudo crear el pipeline del far tier", t);
            return false;
        }
    }

    /**
     * LA FUENTE Y LA APERTURA: se recalculan cuando el near tier cambia (una antorcha nueva, un
     * bloque roto) o cuando la caja se mueve (las celdas del mundo cambiaron de slot).
     *
     * @param changed si el near tier cambio (un hornedo, una subida del cache).
     * @param reset si hay que resetear la luz (la caja se movio): sin esto, la luz transportada de
     *              las celdas viejas se mezclaria con la de las nuevas (un fogonazo en el sitio
     *              equivocado).
     */
    public static void updateSource(VkCommandBuffer cb, boolean changed, boolean reset) {
        if (!ENABLED || cb == null || !ensureImages() || !ensurePipeline()) {
            return;
        }
        // [DELTA] P4-fix (2026-10-20): LA FUENTE NO SE RECALCULA EN CADA FRAME.
        //
        // POR QUE: el calculo son 2048 celdas x 64 muestras (131.000 lecturas) + la apertura (192
        // pruebas de oclusion por celda = 393.000) => cuando hay hornedos (la tormenta al mover la
        // caja) eso pasaba en CADA frame => el far tier era el mayor consumidor de la GPU => el "lag
        // tremendo" que reporto el General.
        //
        // POR QUE NO SE PIERDE NADA: el far tier es un grafo que CONVERGE (el General acepto que la
        // luz tarde en llegar) => recalcular la fuente cada 3 frames no cambia lo que se ve, solo
        // cuanto tarda. El RESET (la caja se movio) si es inmediato (si no, la luz vieja se
        // mezclaria con la nueva en el sitio equivocado).
        frameNo++;
        if (!reset) {
            if (!changed || (frameNo - lastSourceFrame) < SOURCE_MIN_FRAMES) {
                return;
            }
        }
        lastSourceFrame = frameNo;
        try (MemoryStack stack = stackPush()) {
            // Las cinco imagenes del far tier a GENERAL (el compute las escribe).
            for (VulkanImage img : new VulkanImage[]{source, sourceBlur, display, openness, lightA, lightB}) {
                VulkanImage.transitionLayout(stack, cb, img, 0,
                        img.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                        VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            }
            // El near tier (A) lo lee el compute: tiene que estar en GENERAL (lo esta).
            push(MODE_SOURCE, 0.0f, 0);
            dispatch(cb);
            // [DELTA] P5 (2026-10-20): LA GAUSSIANA DE 9 TAPS sobre la FUENTE (separable: X y luego Z).
            // Se aplica UNA VEZ, cuando la fuente se recalcula: si se aplicara en cada iteracion, el
            // estado se iria difuminando sin parar (la luz se "derretiria" con el tiempo).
            push(MODE_BLUR_E, 0.0f, 0);
            dispatch(cb);
            push(MODE_BLUR_E, 0.0f, 2);
            dispatch(cb);
            if (reset) {
                // El reset escribe la luz inicial (= la fuente suavizada) en la otra imagen => esa pasa
                // a ser la actual.
                push(MODE_RESET, 0.0f, 0);
                dispatch(cb);
                parity = 1 - parity;
            }
            sourceRuns++;
        } catch (Throwable t) {
            failed = true;
            Initializer.LOGGER.error("[OrganelliumFarField] fallo el calculo de la fuente del far tier", t);
        }
    }

    /**
     * LAS ITERACIONES: K pasos de Jacobi por frame. El campo converge de forma progresiva (la luz
     * tarda en llegar: es el retardo que el General acepto).
     */
    public static void iterate(VkCommandBuffer cb) {
        if (!ENABLED || cb == null || !ready() || !ensurePipeline()) {
            return;
        }
        try (MemoryStack stack = stackPush()) {
            for (int i = 0; i < ITERATIONS; i++) {
                // La barrera entre iteraciones: sin ella, la iteracion N lee la N-1 a medias => la luz
                // se ve "a trozos" (la familia de fallo silencioso que ya costo los 6 reportes).
                VulkanImage.transitionLayout(stack, cb, light(), 0,
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                push(MODE_ITERATE, ATT, 0);
                dispatch(cb);
                parity = 1 - parity;
                iterationsRun++;
            }
            // [DELTA] P5 (2026-10-20): LA PRESENTACION (la gaussiana de 9 taps sobre la luz). Se
            // calcula DESPUES de las iteraciones y NO toca el estado (si lo tocara, la luz se
            // difuminaria sin parar). El composito lee esta.
            push(MODE_BLUR, 0.0f, 0);
            dispatch(cb);
            push(MODE_BLUR, 0.0f, 2);
            dispatch(cb);
        } catch (Throwable t) {
            failed = true;
            Initializer.LOGGER.error("[OrganelliumFarField] fallo la propagacion del far tier", t);
        }
    }

    private static void push(int mode, float att, int extra) {
        PUSH.clear();
        PUSH.putInt(VoxelOccupancyBuffer.originSx());
        PUSH.putInt(VoxelOccupancyBuffer.originSy());
        PUSH.putInt(VoxelOccupancyBuffer.originSz());
        PUSH.putInt(mode);
        PUSH.putFloat(att);
        PUSH.putInt(extra);
        PUSH.putInt(0);
        PUSH.putInt(0);
        PUSH.flip();
    }

    private static void dispatch(VkCommandBuffer cb) {
        try (MemoryStack stack = stackPush()) {
            // [DELTA] P3-fix (2026-10-20): sin la mascara no se puede calcular la fuente (el compute
            // la consulta) => el far tier se queda quieto (mejor un far tier apagado que uno que
            // transporte basura).
            StorageBuffer mask = OrganelliumField.bakedMaskBuffer();
            if (mask == null) {
                return;
            }
            // La barrera de la GRILLA DE OCUPACION: la sube el tick de la grilla por TRANSFERENCIA y este
            // compute la lee => sin la barrera, la GPU lee ceros (=> la apertura seria 1 en todas partes
            // y la luz se colaria por las paredes). Es la misma barrera que pone el horneado.
            VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(2, stack);
            inBarrier.get(0).sType$Default();
            inBarrier.get(0).srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            inBarrier.get(0).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            inBarrier.get(0).buffer(VoxelOccupancyBuffer.buffer().getId());
            inBarrier.get(0).offset(0L);
            inBarrier.get(0).size(VK_WHOLE_SIZE);
            inBarrier.get(0).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            inBarrier.get(0).dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
            // La barrera de la MASCARA (la sube el campo por TRANSFERENCIA).
            inBarrier.get(1).sType$Default();
            inBarrier.get(1).srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            inBarrier.get(1).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            inBarrier.get(1).buffer(mask.getId());
            inBarrier.get(1).offset(0L);
            inBarrier.get(1).size(VK_WHOLE_SIZE);
            inBarrier.get(1).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            inBarrier.get(1).dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);

            // [DELTA] P2-fix (2026-10-20): EL PIPELINE TIENE QUE BINDearSE. Sin esto, el dispatch
            // corria con el pipeline que quedara bindeado antes (el del horneado) y con el DESCRIPTOR
            // SET de otro pipeline => el driver leia descriptores ajenos => CRASH (medido: access
            // violation en el driver al entrar al mundo).
            pipeline.bind(cb);
            pipeline.pushConstants(cb, PUSH);
            pipeline.bindResources(cb,
                    new ComputePipeline.StorageImageResource(source.getImageView()),
                    new ComputePipeline.StorageImageResource(openness.getImageView()),
                    new ComputePipeline.StorageImageResource(light().getImageView()),
                    new ComputePipeline.StorageImageResource(other().getImageView()),
                    new ComputePipeline.StorageImageResource(OrganelliumField.image().getImageView()),
                    new ComputePipeline.BufferResource(VoxelOccupancyBuffer.buffer().getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.StorageImageResource(sourceBlur.getImageView()),
                    new ComputePipeline.StorageImageResource(display.getImageView()),
                    // [DELTA] P3-fix: la mascara de tiles validos (binding 8 del shader).
                    new ComputePipeline.BufferResource(mask.getId(), 0, VK_WHOLE_SIZE));
            // 2048 celdas = 32 workgroups de 64 hilos.
            pipeline.dispatch(cb, 32, 1, 1);
        }
    }

    /** La telemetria (el "info" del comando del General). */
    public static String stats() {
        return "farTier: celdas=" + (ATLAS_W * ATLAS_H) + " att=" + ATT + " k_far=" + K_FAR
                + " iteraciones=" + ITERATIONS + " fuentes=" + sourceRuns + " iteracionesCorridas="
                + iterationsRun + " parity=" + parity + " listo=" + ready();
    }
}