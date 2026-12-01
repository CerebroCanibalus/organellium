// [DELTA] L2 (2026-10-19): la grilla de ocupacion como TEXTURA -- el camino para el DDA del fragment.
// Ver docs/plans/luz-fases.md (L2) y L1 (VoxelOccupancyBuffer, que la produce).
//
// POR QUE TEXTURA Y NO STORAGE BUFFER: el camino GRAFICO del vendor NO declara storage buffers
// (Pipeline.java solo crea pools de UNIFORM_BUFFER_DYNAMIC y COMBINED_IMAGE_SAMPLER). El SSBO de L1
// sirve para el compute (y esta VERIFICADO que el shader lo lee), pero para el fragment de terreno hay
// que pasar por un sampler. Es el mismo camino que ya usan el lightmap y el atlas.
//
// POR QUE R8G8B8A8_UINT Y NO R32_UINT: `VulkanImage.Builder.formatSize` solo conoce un punado de
// formatos y devuelve 0 para el resto -- con 0, la subida queda mal dimensionada y se ve como basura.
// R8G8B8A8_UINT figura (vale 4) y R32_UINT no. Y sale GRATIS: 4 bytes = EXACTAMENTE un uint32 de la
// grilla => el staging que ya sube L1 ES el contenido de la textura, sin conversion de ningun tipo.
//
// LAYOUT: 512 x 128 texeles = 65536 palabras = 256 secciones x 256 palabras. Un texel por palabra.
//   index = slot * 256 + word  ;  uv = (index % 512, index / 512)
//
// [DELTA] (2026-11-14): 128 -> 256 palabras por slot. Con 2 bits por voxel cada seccion ocupa 256
// uint32 (16 voxeles por palabra), asi que la textura dobla en Y: 512x128. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.shader.Uniforms;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.util.MappedBuffer;

import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UINT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;

/**
 * La {@link VoxelOccupancy} empaquetada como textura entera, para que el fragment del terreno la lea
 * con {@code texelFetch} (el DDA de L2).
 */
public final class VoxelOccupancyTexture {

    public static final int WIDTH = 512;
    public static final int HEIGHT = 128;
    /** 65536 = {@code SLOTS (256) x INTS_PER_SLOT (256)}. Tiene que coincidir con L1. */
    public static final int TEXELS = WIDTH * HEIGHT;

    /** Slot del selector de texturas = binding del `@Sampler` en TerrainPipelineBase. */
    public static final int SLOT = 5;
    /** Nombre del uniform por el que se resuelve el origen (vec4f_uniformMap). */
    public static final String UNIFORM = "u_OrgGrid";

    private static VulkanImage image;
    private static boolean failed;
    private static boolean registered;
    /**
     * [DELTA] LUMINA PERF (2026-12-01): la version de la grilla que la GPU tiene. Sin esto la textura
     * se subia ENTERA en cada frame (256 KB: 512x128 palabras) aunque no hubiera cambiado un bit, y
     * cada subida abre command buffer, transiciona layout, copia al staging y registra
     * sincronizacion. MEDIDO en el A/B corto: `validez` 0,7-0,9 ms de media y 5-9,5 ms en el pico.
     * (x_x)
     */
    private static long ultimaVersion = -1;

    /** xyz = origen en bloques relativo a camara; w = habilitado. */
    private static final MappedBuffer ORG = new MappedBuffer(4 * Float.BYTES);

    private VoxelOccupancyTexture() {
    }

    /**
     * Crea (una vez) y sube la textura. El {@code staging} tiene que tener {@code TEXELS * 4} bytes.
     * Es el MISMO ByteBuffer que sube L1: la grilla no se convierte, se reinterpreta.
     */
    public static void upload(ByteBuffer staging) {
        if (failed || staging == null) {
            return;
        }
        // [DELTA] LUMINA PERF (2026-12-01): si la grilla no cambio desde la ultima subida, no se
        // toca la GPU. En regimen quieto esto es NO HACER NADA, que es lo que deberia haber sido
        // siempre: subir lo mismo cada frame es el peaje mas tonto del campo. (o_-)
        long version = VoxelOccupancyBuffer.versionGrilla();
        if (image != null && version == ultimaVersion) {
            return;
        }
        try {
            if (image == null) {
                image = VulkanImage.builder(WIDTH, HEIGHT)
                        .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                        .setUsage(VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                        // Sin filtrado lineal: en una textura ENTERA el lineal es invalido (y ademas
                        // el DDA necesita texeles exactos, no interpolados).
                        .setLinearFiltering(false)
                        .setClamp(false)
                        .createVulkanImage();
            }
            image.uploadSubTextureAsync(0, WIDTH, HEIGHT, 0, 0, 0, 0, WIDTH, staging);
            VTextureSelector.bindOwnedTexture(SLOT, image);
            register();
            ultimaVersion = version;        // [DELTA] LUMINA PERF: la GPU ya tiene esta version (o_-)
        } catch (Throwable t) {
            failed = true;
            Initializer.LOGGER.error("[OccupancyTexture] fallo la creacion/subida de la textura", t);
        }
    }

    /**
     * Publica el origen de la caja (en BLOQUES, relativo a la camara) + el flag de habilitado.
     *
     * <p>La conversion a relativo-a-camara se hace ACA y no en el shader porque {@code worldPos} del
     * fragment ya es relativo a la camara: restar el origen de mundo en la CPU es una resta por frame,
     * y hacerlo en el shader exigiria pasar tambien la posicion de la camara.
     */
    public static void setOrigin(double originBlockX, double originBlockY, double originBlockZ,
                                 double camX, double camY, double camZ, boolean enabled) {
        // OJO: `MappedBuffer.putFloat(idx, f)` toma `idx` como OFFSET EN BYTES (hace
        // `UNSAFE.putFloat(ptr + idx, f)`), NO como indice de float. Con 0/1/2/3 las escrituras 2..4
        // quedan DESALINEADAS y se pisan => el vec4 queda con basura.
        //
        // MEDIDO (2026-10-19): con el bug, `u_OrgGrid` llegaba con denormales => `orgSolid` caia
        // fuera de la caja SIEMPRE y devolvia false ("sin dato = no ocluye") => las SOMBRAS DEL DDA
        // nunca existieron, sin ningun error en el log. El mismo bug estaba en el origen del CAMPO
        // (OrganelliumField), que es por lo que la luz horneada tampoco se veia.
        // => Todo `putFloat` de un vec4 en este arbol va 0, 4, 8, 12. (o_O)
        ORG.putFloat(0, (float) (originBlockX - camX));
        ORG.putFloat(4, (float) (originBlockY - camY));
        ORG.putFloat(8, (float) (originBlockZ - camZ));
        ORG.putFloat(12, enabled ? 1.0f : 0.0f);
    }

    private static void register() {
        if (registered) {
            return;
        }
        registered = true;
        // OJO: el `vec4f_uniformMap.put` NO va aca. Se registra en `Uniforms.init()`, porque
        // `AlignedStruct` resuelve el supplier al CONSTRUIR el pipeline (arranque) y esta subida ocurre
        // en el primer frame => llegaria tarde y el uniform quedaria en null (crash medido:
        // "this.values is null" en layout.Uniform.update). Aca solo queda la traza.
        Initializer.LOGGER.info("[OccupancyTexture] textura {}x{} lista (R8G8B8A8_UINT, slot {}, "
                        + "uniform {})", WIDTH, HEIGHT, SLOT, UNIFORM);
    }

    public static MappedBuffer org() {
        return ORG;
    }

    public static String stats() {
        return "textura grilla: " + WIDTH + "x" + HEIGHT + " texeles=" + TEXELS
                + " slot=" + SLOT
                + " creada=" + (image != null)
                + " registrada=" + registered
                + " fallo=" + failed;
    }
}
