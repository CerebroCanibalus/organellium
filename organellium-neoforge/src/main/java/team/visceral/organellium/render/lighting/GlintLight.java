// [DELTA] LUMINA PERF (2026-12-03) - Module: neoforge
package team.visceral.organellium.render.lighting;

import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.util.Optional;

import javax.imageio.ImageIO;

import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;

/**
 * [DELTA] LUMINA PERF (2026-12-03) **LA LUZ DEL ENCANTAMIENTO, CON EL COLOR DEL GLINT DEL PACK.**
 *
 * <p><b>QUE HACE</b>: una entidad (o el jugador) que lleva una armadura, un arma o cualquier cosa con
 * el BRILLO del encantamiento suelta luz tenue de ESE color. El color NO es una constante: se lee de
 * la textura {@code minecraft:textures/misc/enchanted_glint_*.png} que el resourcepack tenga puesta
 * (se promedian los pixeles con su alfa como peso), asi que un pack que pinta el glint verde, dorado
 * o rojo hace que la luz cambie con el. Se recalcula al recargar recursos, asi que aplicar otro pack
 * (F3+T o la pantalla de packs) lo actualiza sin reiniciar. (^o^)</p>
 *
 * <p><b>POR QUE EL BRILLO Y NO {@code isEnchanted()}</b>: lo que se ve y lo que pide el usuario es el
 * GLINT. {@link ItemStack#hasFoil()} es exactamente "tiene el brillo" (incluye el libro encantado y
 * cualquier cosa que lo fuerce), mientras que {@code isEnchanted()} se queda corto con esas cosas y
 * ademas cambia con el sistema de componentes de 1.21. (OJO: {@code hasFoil()} es la API estable en
 * 1.21.1; si un dia desaparece, el compilador lo dira, no un fallo mudo en partida). (o_-)</p>
 *
 * <p><b>QUE NO HACE</b>: no duplica la luz de un bloque emisor. Un arma encantada NO es un bloque y
 * no la lleva el campo horneado, asi que va por el SPLAT dinamico, la MISMA autoridad que la antorcha
 * en la mano y las entidades (ver {@code DynLightSource}). (x_x)</p>
 */
public final class GlintLight {

    /**
     * Interruptor de la feature (por defecto ON). Se lee como propiedad del sistema: apagarla es
     * {@code -Dorganellium.render.dynamicLight.glint=false}. Requiere que la luz dinamica este
     * encendida: si {@code DynLightSource.ENABLED} es false, esto no aporta nada. (o_-)
     */
    public static final boolean ACTIVO = !"false".equalsIgnoreCase(
            System.getProperty("organellium.render.dynamicLight.glint", "true"));

    /**
     * Nivel (0..15) de emision de una armadura/arma encantada. NO es una linterna: es un brillo, asi
     * que va por debajo de una antorcha (15) y a la altura del Warden (6..9). 9 se ve sin comerse el
     * sitio de una fuente de verdad en el top-K. (o_-)
     */
    public static final float NIVEL = 9.0f;

    // [DELTA] LUMINA PERF: las TRES texturas del glint de 1.21.1 (item, entidad y armadura). Las que
    // el pack no traiga se saltan; con que exista una ya hay color. (o_-)
    private static final ResourceLocation GLINT_ITEM =
            ResourceLocation.withDefaultNamespace("textures/misc/enchanted_glint_item.png");
    private static final ResourceLocation GLINT_ENTITY =
            ResourceLocation.withDefaultNamespace("textures/misc/enchanted_glint_entity.png");
    private static final ResourceLocation GLINT_ARMOR =
            ResourceLocation.withDefaultNamespace("textures/misc/enchanted_glint_armor.png");

    /** Morado de reserva (el del glint de vanilla) si ninguna textura se puede leer. (x_x) */
    private static final float[] RESERVA = {0.62f, 0.36f, 0.92f};

    /** Cache del color. Se tira al recargar recursos (`invalidar`). (o_-) */
    private static volatile float[] color;

    private GlintLight() {
    }

    /** Un pack nuevo (o F3+T): el proximo {@link #color()} vuelve a leer la textura. (^_^) */
    public static void invalidar() {
        color = null;
    }

    /** El color RGB (0..1) del glint ACTIVO. Nunca {@code null}. (o_-) */
    public static float[] color() {
        float[] c = color;
        if (c == null) {
            c = muestrear();
            color = c;
        }
        return c;
    }

    /**
     * ¿Esta entidad lleva puesto o empunado algo con el BRILLO del encantamiento? Se miran las DOS
     * manos y las CUATRO piezas de armadura: es lo que el General pidio ("armaduras o armas").
     * (^-^)
     */
    public static boolean tieneBrillo(LivingEntity liv) {
        if (liv == null) {
            return false;
        }
        if (liv.getMainHandItem().hasFoil() || liv.getOffhandItem().hasFoil()) {
            return true;
        }
        return liv.getItemBySlot(EquipmentSlot.HEAD).hasFoil()
                || liv.getItemBySlot(EquipmentSlot.CHEST).hasFoil()
                || liv.getItemBySlot(EquipmentSlot.LEGS).hasFoil()
                || liv.getItemBySlot(EquipmentSlot.FEET).hasFoil();
    }

    /**
     * Promedia el color de las texturas del glint PESANDO POR ALFA. Sin el peso, el 90 % de pixeles
     * casi transparentes del glint arrastrarian el color a negro; con el, manda la franja visible
     * (que es de donde sale el "color del encantamiento" que se ve en el juego). (o_-)
     */
    private static float[] muestrear() {
        ResourceManager rm = Minecraft.getInstance().getResourceManager();
        double r = 0.0D;
        double g = 0.0D;
        double b = 0.0D;
        double w = 0.0D;
        for (ResourceLocation loc : new ResourceLocation[]{GLINT_ITEM, GLINT_ENTITY, GLINT_ARMOR}) {
            Optional<Resource> res = rm.getResource(loc);
            if (res.isEmpty()) {
                continue;
            }
            try (InputStream in = res.get().open()) {
                BufferedImage img = ImageIO.read(in);
                if (img == null) {
                    continue;
                }
                for (int y = 0; y < img.getHeight(); y++) {
                    for (int x = 0; x < img.getWidth(); x++) {
                        int argb = img.getRGB(x, y);
                        int a = (argb >>> 24) & 0xFF;
                        if (a == 0) {
                            continue;             // totalmente transparente: no aporta color
                        }
                        r += ((argb >> 16) & 0xFF) * (double) a;
                        g += ((argb >> 8) & 0xFF) * (double) a;
                        b += (argb & 0xFF) * (double) a;
                        w += a;
                    }
                }
            } catch (Exception ignored) {
                // textura ilegible (formato raro, pack roto): se cuenta lo que haya y, si nada, reserva
            }
        }
        if (w <= 0.0D) {
            return RESERVA.clone();
        }
        return new float[]{
                (float) (r / w / 255.0D),
                (float) (g / w / 255.0D),
                (float) (b / w / 255.0D)};
    }
}
