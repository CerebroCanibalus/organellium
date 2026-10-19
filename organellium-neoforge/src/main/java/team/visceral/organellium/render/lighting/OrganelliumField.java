// [DELTA] C1 (2026-10-19): EL CAMPO DE IRRADIANCIA en la GPU -- horneado + referencia de CPU.
// Ver docs/plans/luz-vigente.md (C1, seccion 3).
//
// QUE ES: el reemplazo del lightmap. En vez de una tabla 2D (nivelBloque, nivelCielo) que NO PUEDE
// llevar color (la tabla es 2D: aplica el mismo color a todas las posiciones con ese nivel), un
// volumen espacial con RGB. El color sale del propio bloque, la oclusion sale de la grilla de L1 y los
// rebotes salen de iterar con el albedo.
//
// POR QUE MEDIA RESOLUCION (1 muestra cada 2 bloques) Y NO ES UN COMPROMISO: es la resolucion EFECTIVA
// del smooth lighting de vanilla, que promedia 4 voxeles por vertice. Y el atlas OBLIGA a `nearest`
// (con filtrado lineal un texel del borde interpola con el tile VECINO, que es otra zona del mundo =>
// costura), lo que coincide con la regla de minimalismo del plan: "la luz de MC es blocky y debe
// seguir siendolo".
//
// ARITMETICA ENTERA: la verificacion de C1 compara la textura contra esta referencia. Con enteros la
// comparacion es EXACTA. Con floats seria una tolerancia, y una tolerancia esconde justo el bug que
// hay que encontrar. La leccion #3 de L1 fue esa: el shader sumaba en `uint` (con vuelta) y la CPU en
// 64 bits, los dos numeros no podian coincidir, y el sintoma parecia un fallo de transporte cuando el
// transporte estaba perfecto. (o_O)
//
// QUE NO HACE TODAVIA (declarado): no ocluye (C1b), no rebota (C4), no escribe el canal de CIELO (C2)
// y todavia NO SE MUESTREA desde el terreno (C2). Hoy su unica verificacion es la sonda.
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageMemoryBarrier;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UINT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_STORAGE_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED;
import static org.lwjgl.vulkan.VK10.VK_WHOLE_SIZE;
import static org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier;

/**
 * El campo de irradiancia: la textura que va a reemplazar al lightmap.
 *
 * <p>Layout del atlas (1024 x 128, {@code R8G8B8A8_UINT}): 256 tiles de 64x8. Un tile = los 8 cortes
 * de 8x8 de una seccion, puestos en fila. La seccion de un slot sale de la MISMA formula que
 * {@link VoxelOccupancyBuffer} y que {@code orgSolid} del {@code terrain.fsh}: si divergen, la luz cae
 * en la seccion equivocada.
 */
public final class OrganelliumField {

    /** Kill-switch con el patron `?` del proyecto: default TRUE, `-D...=false` lo apaga. */
    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.field", "true"));

    public static final int BOX_X = VoxelOccupancyBuffer.BOX_X;
    public static final int BOX_Y = VoxelOccupancyBuffer.BOX_Y;
    public static final int BOX_Z = VoxelOccupancyBuffer.BOX_Z;
    public static final int SLOTS = VoxelOccupancyBuffer.SLOTS;

    /** 8 x 8 x 8 por seccion: media resolucion (1 muestra cada 2 bloques). */
    public static final int LATTICE = 8;
    public static final int SAMPLES_PER_SECTION = LATTICE * LATTICE * LATTICE;
    public static final int TOTAL_SAMPLES = SLOTS * SAMPLES_PER_SECTION;

    /** El atlas: 16 tiles por fila, cada tile de 64x8. */
    public static final int TILES_PER_ROW = 16;
    public static final int TILE_W = 64;
    public static final int TILE_H = 8;
    public static final int ATLAS_W = TILES_PER_ROW * TILE_W;
    public static final int ATLAS_H = TILES_PER_ROW * TILE_H;
    public static final int TEXELS = ATLAS_W * ATLAS_H;

    /** 131.072 muestras x 4 B = 512 KB. Es calderilla al lado de la geometria. */
    public static final int BYTES = TEXELS * Integer.BYTES;

    private static final int WORKGROUP = 64;
    /** 2 x ivec4 (emisor + color) = 32 B. Holgado contra el minimo garantizado de 128 B. */
    private static final int PUSH_SIZE = 32;

    /**
     * El emisor de la ESCENA SINTETICA de C1: una antorcha en el centro de la caja.
     *
     * <p>Es sintetico a proposito: la sonda de C1 verifica el TRANSPORTE y la ARITMETICA contra la
     * referencia de CPU. El emisor real (los bloques que emiten) entra en C2/C3, cuando el horneado
     * lea la grilla para ocluir. Un dato real aca agregaria causas posibles a un experimento que tiene
     * que tener UNA.
     */
    public static final int EMITTER_X = BOX_X * 16 / 2;
    public static final int EMITTER_Y = BOX_Y * 16 / 2;
    public static final int EMITTER_Z = BOX_Z * 16 / 2;
    public static final int EMITTER_LEVEL = 15;
    public static final int COLOR_R = 255;
    public static final int COLOR_G = 160;
    public static final int COLOR_B = 80;

    private static VulkanImage image;
    private static ComputePipeline bakePipeline;
    private static boolean pipelineFailed;
    private static boolean layoutReady;
    private static long bakes;

    private OrganelliumField() {
    }

    public static VulkanImage image() {
        return image;
    }

    public static boolean ready() {
        return image != null && layoutReady;
    }

    /**
     * El trabajo por frame: asegura la textura y hornea.
     *
     * <p>Hoy hornea TODOS los frames porque todavia no hay regiones sucias (C3) y el dispatch son 2048
     * grupos de 64 hilos: despreciable. La forma final es "por cambio", que es el argumento economico
     * de todo el plan.
     */
    public static void tick(VkCommandBuffer cb) {
        if (!ENABLED || cb == null) {
            return;
        }
        try {
            if (ensureImage() && ensurePipeline()) {
                bake(cb);
            }
        } catch (Throwable t) {
            pipelineFailed = true;
            Initializer.LOGGER.error("[OrganelliumField] el horneado fallo", t);
        }
    }

    private static boolean ensureImage() {
        if (image != null) {
            return true;
        }
        // SAMPLED (lo lee el fragment en C2) | STORAGE (lo escribe el compute). La `usage` va en la
        // IMAGEN, no en el view: por eso alcanza con `getImageView()` para el storage image, sin
        // `setLevelViews` (eso es para imagenes con mips, y esta no tiene).
        image = VulkanImage.builder(ATLAS_W, ATLAS_H)
                .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)
                // Textura ENTERA: el filtrado lineal es invalido, y ademas el atlas lo haria sangrar
                // entre tiles vecinos (que son otra zona del mundo).
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
        Initializer.LOGGER.info("[OrganelliumField] campo {}x{} ({}) listo: {} muestras, {} B",
                ATLAS_W, ATLAS_H, "R8G8B8A8_UINT", TOTAL_SAMPLES, BYTES);
        return true;
    }

    private static boolean ensurePipeline() {
        if (bakePipeline != null) {
            return true;
        }
        if (pipelineFailed) {
            return false;
        }
        if (SLOTS != 256) {
            // El shader hardcodea SLOTS = 256. Si la caja cambia hay que cambiarlo en los DOS lados;
            // fallar fuerte y temprano es mejor que escribir fuera de rango en silencio.
            throw new IllegalStateException("SLOTS=" + SLOTS + " pero field_bake.csh hardcodea 256");
        }
        bakePipeline = new ComputePipeline("basic/field_bake/field_bake",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE}, PUSH_SIZE);
        return true;
    }

    private static void bake(VkCommandBuffer cb) {
        try (MemoryStack stack = stackPush()) {
            // La primera vez la imagen esta UNDEFINED: hay que declararla. Sin esta transicion el
            // `imageStore` escribe en un layout no definido (y no se ve como error, se ve como que no
            // hay nada -- la misma familia que la barrera faltante de L1).
            if (!layoutReady) {
                VulkanImage.transitionLayout(stack, cb, image, 0,
                        VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT);
                layoutReady = true;
            }

            ByteBuffer push = stack.malloc(PUSH_SIZE);
            push.putInt(0, EMITTER_X);
            push.putInt(4, EMITTER_Y);
            push.putInt(8, EMITTER_Z);
            push.putInt(12, EMITTER_LEVEL);
            push.putInt(16, COLOR_R);
            push.putInt(20, COLOR_G);
            push.putInt(24, COLOR_B);
            push.putInt(28, 0);

            bakePipeline.bind(cb);
            bakePipeline.bindResources(cb,
                    new ComputePipeline.StorageImageResource(image.getImageView()));
            bakePipeline.pushConstants(cb, push);
            bakePipeline.dispatch(cb, TOTAL_SAMPLES / WORKGROUP, 1, 1);

            // Y la simetrica: lo que el horneado ESCRIBIO tiene que ser visible al shader que LEE
            // (la sonda, en otro frame). Sin esto la sonda lee lo viejo y el DESAJUSTE seria falso.
            imageBarrier(stack, cb);
            bakes++;
        }
    }

    /** GENERAL -> GENERAL con SHADER_WRITE -> SHADER_READ: misma forma que `mipBarrier` de HiZPyramid. */
    private static void imageBarrier(MemoryStack stack, VkCommandBuffer cb) {
        VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack);
        barrier.sType$Default();
        barrier.oldLayout(VK_IMAGE_LAYOUT_GENERAL);
        barrier.newLayout(VK_IMAGE_LAYOUT_GENERAL);
        barrier.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.image(image.getId());
        barrier.srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT);
        barrier.dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
        barrier.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
        barrier.subresourceRange().baseMipLevel(0);
        barrier.subresourceRange().levelCount(1);
        barrier.subresourceRange().baseArrayLayer(0);
        barrier.subresourceRange().layerCount(1);
        vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, barrier);
    }

    /**
     * LA REFERENCIA DE CPU del horneado: la MISMA formula que {@code field_bake.csh}, en enteros.
     *
     * <p>El checksum no agrupa igual que el shader (el shader suma de a 64 texeles por grupo y despues
     * se suman los grupos), y esta bien: la suma en {@code uint} es conmutativa y asociativa modulo
     * 2^32, asi que el resultado es el mismo numero. Lo que NO se puede cambiar es la aritmetica.
     */
    public static long[] referenceChecksum() {
        int sum32 = 0;
        long bits = 0L;
        long nonZero = 0L;
        for (int slot = 0; slot < SLOTS; slot++) {
            int sx = slot % BOX_X;
            int rest = slot / BOX_X;
            int sz = rest % BOX_Z;
            int sy = rest / BOX_Z;
            for (int s = 0; s < SAMPLES_PER_SECTION; s++) {
                int lx = s & 7;
                int lz = (s >> 3) & 7;
                int ly = (s >> 6) & 7;
                int bx = sx * 16 + lx * 2;
                int by = sy * 16 + ly * 2;
                int bz = sz * 16 + lz * 2;
                int dist = Math.abs(bx - EMITTER_X) + Math.abs(by - EMITTER_Y) + Math.abs(bz - EMITTER_Z);
                int lvl = Math.max(0, EMITTER_LEVEL - dist);
                int lvl17 = lvl * 17;
                int r = (lvl17 * COLOR_R) / 255;
                int g = (lvl17 * COLOR_G) / 255;
                int b = (lvl17 * COLOR_B) / 255;
                int packed = r | (g << 8) | (b << 16);
                sum32 += packed;
                bits += Integer.bitCount(packed);
                if (packed != 0) {
                    nonZero++;
                }
            }
        }
        return new long[]{Integer.toUnsignedLong(sum32), bits, nonZero};
    }

    /** Grupos del dispatch de la sonda: un `uint` por cada uno de los 3 valores. */
    public static int probeGroups() {
        return (TEXELS + WORKGROUP - 1) / WORKGROUP;
    }

    public static String stats() {
        return "campo: atlas=" + ATLAS_W + "x" + ATLAS_H + " muestras=" + TOTAL_SAMPLES
                + " bytes=" + BYTES + " horneados=" + bakes
                + " imagen=" + (image != null) + " layout=" + layoutReady;
    }
}
