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
     * [DELTA] LUMINA PERF (2026-12-03): **NIVEL (0..15) SEGUN CUANTAS PIEZAS LLEVAN BRILLO.**
     *
     * <p>El General: "la luz es demasiado intensa y no escala; deberia empezar muy sutil y con set
     * completo + un objeto ya ser mas notable". Antes era un NIVEL fijo (9) diera igual una bota o
     * un set entero. Ahora la intensidad es una rampa por numero de piezas con brillo (manos + las
     * cuatro de armadura, 0..6): una pieza = 1 (casi nada), set completo + arma (5) = 9 (se nota),
     * y tope 10 para no competir con una antorcha de verdad. (^o^)</p>
     */
    public static float nivel(int piezas) {
        if (piezas <= 0) {
            return 0.0f;
        }
        return Math.min(10.0f, 1.0f + (piezas - 1) * 2.0f);
    }

    /** Equivalente a {@code nivel(piezasBrillo(liv))}, para no escribir las dos llamadas. (o_-) */
    public static float nivel(LivingEntity liv) {
        return nivel(piezasBrillo(liv));
    }

    /**
     * Cuantas piezas con BRILLO lleva puestas/empunadas (manos + las cuatro de armadura). Es lo que
     * escala la luz. (^-^)
     */
    public static int piezasBrillo(LivingEntity liv) {
        if (liv == null) {
            return 0;
        }
        int n = 0;
        if (liv.getMainHandItem().hasFoil()) {
            n++;
        }
        if (liv.getOffhandItem().hasFoil()) {
            n++;
        }
        if (liv.getItemBySlot(EquipmentSlot.HEAD).hasFoil()) {
            n++;
        }
        if (liv.getItemBySlot(EquipmentSlot.CHEST).hasFoil()) {
            n++;
        }
        if (liv.getItemBySlot(EquipmentSlot.LEGS).hasFoil()) {
            n++;
        }
        if (liv.getItemBySlot(EquipmentSlot.FEET).hasFoil()) {
            n++;
        }
        return n;
    }

    /** ¿Lleva puesto o empunado algo con el BRILLO del encantamiento? (equivale a nivel &gt; 0). (o_-) */
    public static boolean tieneBrillo(LivingEntity liv) {
        return piezasBrillo(liv) > 0;
    }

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
