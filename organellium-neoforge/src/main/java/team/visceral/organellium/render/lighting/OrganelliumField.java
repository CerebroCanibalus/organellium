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

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.util.MappedBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageMemoryBarrier;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UINT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_STORAGE_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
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

    /**
     * Kill-switch del MUESTREO (no del horneado): {@code -Dorganellium.light.field.sample=false} deja el
     * horneado corriendo pero el fragment vuelve a leer el lightmap de vanilla.
     *
     * <p>Existe para poder A/B el efecto VISUAL sin apagar el compute. Y esta ACOPLADO con el peso de
     * bloque de {@code OrganelliumLightmap}: apagado el muestreo, el lightmap tiene que volver a aportar
     * el nivel de bloque, o el mundo queda a oscuras (ver C2 en el plan).
     */
    public static final boolean SAMPLE =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.field.sample", "true"));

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

    /** Slot del selector de texturas = binding del `@Sampler` en TerrainPipelineBase. */
    public static final int SLOT = 6;
    /** Nombre del uniform por el que se resuelve el origen (vec4f_uniformMap). */
    public static final String UNIFORM = "u_OrgField";

    /** xyz = origen de la caja en bloques RELATIVO A CAMARA; w = habilitado. */
    private static final MappedBuffer ORG = new MappedBuffer(4 * Float.BYTES);

    private static final int WORKGROUP = 64;
    /** Ya NO hay push constants: los emisores llegan por SSBO (SectionEmitters), indexados por slot. */
    private static final int PUSH_SIZE = 0;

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
                // El fragment lo lee como sampler: el binding tiene que estar puesto CADA frame (el
                // selector puede rebindearse). Mismo patron que VoxelOccupancyTexture.upload.
                VTextureSelector.bindTexture(SLOT, image);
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
        Initializer.LOGGER.info("[OrganelliumField] campo {}x{} ({}) listo: {} muestras, {} B, slot {}",
                ATLAS_W, ATLAS_H, "R8G8B8A8_UINT", TOTAL_SAMPLES, BYTES, SLOT);
        return true;
    }

    /** El MappedBuffer del origen. Lo resuelve `Uniforms` por NOMBRE al construir el pipeline. */
    public static MappedBuffer org() {
        return ORG;
    }

    /**
     * Publica el origen de la caja (en BLOQUES, relativo a la camara) + el flag de habilitado.
     *
     * <p>La conversion a relativo-a-camara se hace ACA y no en el shader porque {@code worldPos} del
     * fragment ya es relativo a la camara: restar el origen de mundo en la CPU es una resta por frame, y
     * hacerlo en el shader exigiria pasar tambien la posicion de la camara (mismo criterio que
     * {@link VoxelOccupancyTexture#setOrigin}).
     */
    public static void setOrigin(double originBlockX, double originBlockY, double originBlockZ,
                                 double camX, double camY, double camZ, boolean enabled) {
        ORG.putFloat(0, (float) (originBlockX - camX));
        ORG.putFloat(1, (float) (originBlockY - camY));
        ORG.putFloat(2, (float) (originBlockZ - camZ));
        ORG.putFloat(3, enabled ? 1.0f : 0.0f);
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
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER}, PUSH_SIZE);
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

            // [DELTA] C1c: LA BARRERA QUE L1 YA PAGO. Los DOS SSBO (emisores + grilla de ocupacion) se
            // suben por TRANSFERENCIA (vkCmdCopyBuffer) y este compute los LEE. Sin barrera, la GPU lee
            // CEROS: no es un detalle de rendimiento, es requisito de Vulkan, y su ausencia se ve como
            // "no hay luz" o "no hay sombras", nunca como error (medido en L1: gpu=(sum=0,...) con el
            // dato a un memcpy de distancia).
            StorageBuffer emitterBuffer = SectionEmitters.buffer();
            StorageBuffer occupancyBuffer = VoxelOccupancyBuffer.buffer();
            VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(2, stack);
            fillBarrier(inBarrier.get(0), emitterBuffer.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            fillBarrier(inBarrier.get(1), occupancyBuffer.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);

            bakePipeline.bind(cb);
            bakePipeline.bindResources(cb,
                    new ComputePipeline.StorageImageResource(image.getImageView()),
                    new ComputePipeline.BufferResource(emitterBuffer.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(occupancyBuffer.getId(), 0, VK_WHOLE_SIZE));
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

    /** Estructura de barrera de buffer: misma forma que usa el vendor en LodCulling.fillBufferBarrier. */
    private static void fillBarrier(VkBufferMemoryBarrier barrier, long buffer, long offset, long size,
                                    int srcAccess, int dstAccess) {
        barrier.sType$Default();
        barrier.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.buffer(buffer);
        barrier.offset(offset);
        barrier.size(size);
        barrier.srcAccessMask(srcAccess);
        barrier.dstAccessMask(dstAccess);
    }

    /**
     * EL MARCH DE OCLUSION, en enteros. ESPEJO EXACTO de {@code occluded} del {@code field_bake.csh}.
     *
     * <p>Con floats la sonda compararia con TOLERANCIA, y una tolerancia esconde el bug que hay que
     * encontrar (leccion #3 de L1). Con enteros es exacto.
     *
     * <p>Los extremos NO se muestrean: arranca a 1 bloque del origen y termina a 1 del destino, asi un
     * bloque solido no se sombrea a si mismo.
     */
    private static boolean occluded(int ax, int ay, int az, int bx, int by, int bz) {
        int dx = bx - ax;
        int dy = by - ay;
        int dz = bz - az;
        int adx = Math.abs(dx);
        int ady = Math.abs(dy);
        int adz = Math.abs(dz);
        int steps = Math.max(adx, Math.max(ady, adz));
        if (steps <= 1) {
            return false;
        }
        int px = ax;
        int py = ay;
        int pz = az;
        int sx = Integer.signum(dx);
        int sy = Integer.signum(dy);
        int sz = Integer.signum(dz);
        int accx = 0;
        int accy = 0;
        int accz = 0;
        for (int i = 1; i < steps; i++) {
            accx += adx;
            accy += ady;
            accz += adz;
            if (accx >= steps) {
                px += sx;
                accx -= steps;
            }
            if (accy >= steps) {
                py += sy;
                accy -= steps;
            }
            if (accz >= steps) {
                pz += sz;
                accz -= steps;
            }
            if (VoxelOccupancyBuffer.solidRel(px, py, pz)) {
                return true;
            }
        }
        return false;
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

                // ESPEJO EXACTO de field_bake.csh: las 27 vecinas, el mismo falloff manhattan, la
                // intensidad = MAXIMO y el color = promedio pesado por nivel. Cualquier diferencia aca
                // no es "un poco distinta": es un DESAJUSTE, y la sonda lo reporta como fallo.
                long sumLvl = 0L;
                long sumR = 0L;
                long sumG = 0L;
                long sumB = 0L;
                long maxLvl = 0L;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            int nsx = sx + dx;
                            int nsy = sy + dy;
                            int nsz = sz + dz;
                            if (nsx < 0 || nsx >= BOX_X || nsy < 0 || nsy >= BOX_Y
                                    || nsz < 0 || nsz >= BOX_Z) {
                                continue;
                            }
                            int nslot = ((nsy * BOX_Z) + nsz) * BOX_X + nsx;
                            int count = Math.min(SectionEmitters.count(nslot),
                                    SectionEmitters.MAX_PER_SECTION);
                            for (int e = 0; e < count; e++) {
                                int u0 = SectionEmitters.packed(nslot, 1 + e * 2);
                                int u1 = SectionEmitters.packed(nslot, 2 + e * 2);
                                int ex = nsx * 16 + (u0 & 15);
                                int ey = nsy * 16 + ((u0 >> 4) & 15);
                                int ez = nsz * 16 + ((u0 >> 8) & 15);
                                int level = (u0 >> 12) & 15;
                                int dist = Math.abs(bx - ex) + Math.abs(by - ey) + Math.abs(bz - ez);
                                int lvl = Math.max(0, level - dist);
                                if (lvl == 0) {
                                    continue;
                                }
                                // [DELTA] C1b: ESPEJO del `occluded` del shader. Mismo walk por ejes,
                                // mismos enteros, mismos extremos NO muestreados.
                                if (occluded(bx, by, bz, ex, ey, ez)) {
                                    continue;
                                }
                                sumLvl += lvl;
                                sumR += (long) lvl * (u1 & 255);
                                sumG += (long) lvl * ((u1 >> 8) & 255);
                                sumB += (long) lvl * ((u1 >> 16) & 255);
                                maxLvl = Math.max(maxLvl, lvl);
                            }
                        }
                    }
                }

                int r = 0;
                int g = 0;
                int b = 0;
                if (sumLvl > 0) {
                    int v17 = (int) (maxLvl * 17);
                    r = (int) ((v17 * (sumR / sumLvl)) / 255);
                    g = (int) ((v17 * (sumG / sumLvl)) / 255);
                    b = (int) ((v17 * (sumB / sumLvl)) / 255);
                }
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
                + " imagen=" + (image != null) + " layout=" + layoutReady
                // El conteo de emisores va ACA y no en otra traza: sin el, un mundo sin antorchas cerca
                // da texelesNoCero=0 y la sonda compara CERO CONTRA CERO => un gate trivialmente
                // verdadero, que es peor que no tener gate. (o_o)
                + " | " + SectionEmitters.stats();
    }
}
