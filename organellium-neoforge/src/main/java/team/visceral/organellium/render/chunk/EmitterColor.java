// [DELTA] Organellium (2026-10-19) - Module: neoforge
package team.visceral.organellium.render.chunk;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import com.mojang.blaze3d.platform.NativeImage;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * [DELTA] L2 color (idea del General, 2026-10-19): <b>el color de un emisor sale de PROMEDIAR los
 * pixeles de su textura</b>.
 *
 * <p><b>Por que asi y no una tabla</b>: un bloque de CUALQUIER mod ya trae su textura ⇒ promediarla
 * da su color <b>sin registrar nada y sin mantener listas</b>. Una antorcha da naranja, una linterna
 * de mar da cian, y el bloque de un mod da lo que su autor dibujo. Es la unica forma de que la luz
 * coloreada sea compatible con mods por construccion.</p>
 *
 * <p><b>Tres trampas que resuelve este archivo</b>:</p>
 * <ol>
 *   <li><b>Espacio de color</b>: se promedia en <b>LINEAL</b> y no en sRGB. Promediar los bytes
 *       directos oscurece (sRGB es una curva, no una escala) y ademas el resultado se usa como
 *       factor de luz, que es lineal por definicion.</li>
 *   <li><b>Transparencia</b>: los pixeles con alpha bajo se descartan (si no, el aire del recorte
 *       de una antorcha arrastra el promedio hacia el negro).</li>
 *   <li><b>Normalizacion</b>: el promedio se normaliza a 1 en su canal mas fuerte ⇒ el <b>color</b>
 *       modula y el <b>brillo</b> lo fija la intensidad del emisor. Sin esto un emisor oscuro
 *       atenuaria la luz, que es un error de semantica.</li>
 * </ol>
 *
 * <p>Cache por {@link Block} (la textura de un bloque no cambia en runtime) y a prueba de fallos: si
 * la textura no se puede leer se devuelve blanco y la luz sigue siendo la de antes. (o^_^o)</p>
 */
public final class EmitterColor {

    /** Blanco = "sin tinte": la luz dinamica queda como estaba antes de L2. */
    public static final float[] WHITE = { 1.0f, 1.0f, 1.0f };

    private static final Map<Block, float[]> CACHE = new ConcurrentHashMap<>();

    /** [DELTA] P7 (2026-10-20): la telemetria del color (kill-switch). */
    private static final boolean LOG_COLORS =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.emitterColorLog", "true"));
    private static int logged;

    /** [DELTA] P7 (2026-10-20): la telemetria del TINTE (acotada). */
    private static int tintedLogged;

    /** [DELTA] P7 (2026-10-20): el indice de tinte por bloque (no depende de la posicion). */
    private static final Map<Block, Integer> TINT_INDEX = new ConcurrentHashMap<>();

    private EmitterColor() {
    }

    /** Color (lineal, normalizado) de la textura del bloque. Nunca null. */
    public static float[] of(BlockState state) {
        if (state == null) {
            return WHITE;
        }
        Block block = state.getBlock();
        float[] cached = CACHE.get(block);
        if (cached != null) {
            return cached;
        }
        float[] c = average(state);
        CACHE.put(block, c);
        return c;
    }

    /**
     * [DELTA] P7 (2026-10-20): EL COLOR CON TINTE (el de verdad, con la posicion).
     *
     * <p>POR QUE: hay bloques cuyo color NO esta en la textura: el tinte lo pone el codigo del
     * mod (o el bioma). El caso que reporto el General: el <b>Hanging Prismarite</b> de Regions
     * Unexplored, que cambia de color segun la posicion (y en el inventario oscila entre colores):
     * su sprite es BLANCO (como las hojas) y el color lo mete un codigo. Con el promedio del sprite,
     * nuestra luz de ese bloque salia BLANCA ("se muestra un color blanco").
     *
     * <p>LA SOLUCION: <b>{@code BlockColors.getColor}</b> es la MISMA via que usa el render de
     * vanilla: resuelve el indice de tinte del modelo y le aplica el color del bioma/posicion => el
     * color que sale es EXACTAMENTE el que se ve en el mundo (y cambia con la posicion, igual que el
     * bloque).
     *
     * <p>Si el mod no tiene el bloque en el {@code BlockColors} (o el color falla), se cae al
     * promedio de la textura (el camino de antes) => nunca se pierde la luz.
     *
     * @param level el nivel (para el color del bioma); {@code null} = sin tinte
     */
    public static float[] of(BlockState state, net.minecraft.world.level.LevelReader level,
            int x, int y, int z) {
        if (state == null) {
            return WHITE;
        }
        float[] tinted = tinted(state, level, x, y, z);
        return tinted != null ? tinted : of(state);
    }

    /**
     * [DELTA] P7 (2026-10-20): EL INDICE DE TINTE DEL MODELO (0 = ninguno, 1 = hierba, 2 = follaje,
     * 3 = agua; los mods pueden usar otros).
     *
     * <p>POR QUE HAY QUE BUSCARLO: {@code BlockColors.getColor} de 3 args devuelve el COLOR DE MAPA
     * (constante por tipo de bloque => el "rojo" de la lava, y el color que el General vio "fijado
     * en un solo color"). La version de 4 args (la que usa el render de vanilla, ver
     * {@code ModelBlockRenderer}) es la que usa el nivel y la posicion => el color DEPENDE de donde
     * esta el bloque (el tinte del bioma) => es la que queremos.
     *
     * <p>El indice es POR BLOQUE (no depende de la posicion) => se cachea.
     */
    private static int tintIndexOf(BlockState state) {
        Block block = state.getBlock();
        Integer cached = TINT_INDEX.get(block);
        if (cached != null) {
            return cached;
        }
        int idx = -1;
        try {
            var model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
            for (var dir : net.minecraft.core.Direction.values()) {
                for (var quad : model.getQuads(state, dir,
                        net.minecraft.util.RandomSource.create(0L))) {
                    if (quad.isTinted()) {
                        idx = quad.getTintIndex();
                        break;
                    }
                }
                if (idx >= 0) {
                    break;
                }
            }
        } catch (Throwable t) {
            idx = -1;                           // un mod raro no puede romper la luz (mu_mu)
        }
        TINT_INDEX.put(block, idx);
        return idx;
    }

    /** El color CON tinte, o {@code null} si no se pudo (=> el del sprite). */
    private static float[] tinted(BlockState state, net.minecraft.world.level.LevelReader level,
            int x, int y, int z) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getBlockColors() == null) {
                return null;
            }
            // [DELTA] P7 (2026-10-20): EL NIVEL DE VERDAD. `BlockColors.getColor` (1.21.1) pide un
            // `Level` (el del cliente), no un `LevelReader` => si lo que llega no es un `Level`, se usa
            // el del cliente (que es el mismo en el cliente) => el tinte del bioma se resuelve bien.
            net.minecraft.world.level.Level lvl = nivel();
            // [DELTA] LUMINA PERF (2026-12-03) **SIN TINTE DE MODELO NO SE MIRA EL BIOMA.**
            //
            // MEDIDO en la partida del General: `emisores=39-41 ms` en un frame con la rejilla en
            // 1 ms. La seccion era LAVA: cada bloque es emisor (4.096) y cada uno pagaba
            // `BlockColors.getColor` + un `new BlockPos`, que consulta el BIOMA... para devolver 0
            // (la lava no tiene tinte). Si el modelo NO tiene quad tenido (`tintIndexOf < 0`) el
            // color es el del sprite, que ya esta cacheado por `Block` en `of(state)`. Se ahorra la
            // consulta entera. (^o^)
            int idxTinte = tintIndexOf(state);
            if (idxTinte < 0) {
                return null;
            }
            int argb = mc.getBlockColors().getColor(state, lvl, new net.minecraft.core.BlockPos(x, y, z),
                    idxTinte);
            if (argb == 0 || argb == -1) {
                // Sin BlockColor para ese indice de tinte (p.ej. la lava, que no tiene tinte) =>
                // se usa el promedio de la textura (naranja para la lava).
                return null;
            }
            double r = srgbToLinear(((argb >> 16) & 0xFF) / 255.0);
            double g = srgbToLinear(((argb >> 8) & 0xFF) / 255.0);
            double b = srgbToLinear((argb & 0xFF) / 255.0);
            float max = (float) Math.max(r, Math.max(g, b));
            if (max <= 0.001f) {
                return null;                    // negro: no sirve como color de luz
            }
            // [DELTA] P7 (2026-10-20): TELEMETRIA DEL TINTE. Dice que color resolvedo el motor de
            // vanilla para ESE bloque en ESA posicion. Es el instrumento del reporte del General ("el
            // tinte se mantiene en un solo color"): si esto dice 0xFFFFFFFF, el bloque NO tiene indice
            // de tinte de modelo => su color lo pone su propio codigo y el motor de vanilla no lo
            // puede saber (=> hay que leerlo de otro lado).
            if (LOG_COLORS && tintedLogged < 40) {
                tintedLogged++;
                net.vulkanmod.Initializer.LOGGER.info(
                        "[EmitterColor] tinte {} en ({},{},{}) -> argb=0x{}", state.getBlock(), x, y, z,
                        Integer.toHexString(argb));
            }
            return new float[] { (float) (r / max), (float) (g / max), (float) (b / max) };
        } catch (Throwable t) {
            return null;                        // un mod raro no puede romper la luz (mu_mu)
        }
    }

    private static float[] average(BlockState state) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null) {
                return WHITE;
            }
            TextureAtlasSprite sprite =
                    mc.getModelManager().getBlockModelShaper().getParticleIcon(state);
            if (sprite == null) {
                return WHITE;
            }
            // [DELTA] P7 (2026-10-20): LA TEXTURA AUSENTE. La textura "missing" es un damero MAGENTA
            // => su promedio es magenta => la luz de ese bloque seria MAGENTA (una de las "fugas de
            // luz raras sin origen aparente" del General). Se cae a blanco (luz sin tinte, no falsa).
            if (sprite.contents().name().equals(
                    net.minecraft.client.renderer.texture.MissingTextureAtlasSprite.getLocation())) {
                if (LOG_COLORS && logged < 40) {
                    logged++;
                    net.vulkanmod.Initializer.LOGGER.info(
                            "[EmitterColor] {} -> TEXTURA AUSENTE (missing) => blanco", state.getBlock());
                }
                return WHITE;
            }
            NativeImage img = sprite.contents().getOriginalImage();
            if (img == null) {
                return WHITE;
            }
            int w = img.getWidth();
            int h = img.getHeight();
            if (w <= 0 || h <= 0) {
                return WHITE;
            }
            double sr = 0.0;
            double sg = 0.0;
            double sb = 0.0;
            double sw = 0.0;
            int n = 0;
            // [DELTA] P7 (2026-10-20): EL PROMEDIO, CON EL ALFA COMO PESO (NO DESCARTANDO).
            //
            // EL BUG (medido el 2026-10-20 con la telemetria de abajo): antes se DESCARTABAN los
            // pixeles con alfa < 128 y se muestreaba 1 de cada 4 => en las texturas que son casi
            // transparentes (antorcha, lava, glow_lichen) quedaban 1-2 pixeles => el "color" era el
            // de un pixel suelto (ruido) => la luz salia GRIS o del color equivocado. El reporte del
            // General: "a ese cumulo de lava solo le veo luz, 0 color".
            //
            // AHORA: todos los pixeles cuentan, ponderados por su ALFA (un pixel al 50% pesa la
            // mitad) y por su SATURACION (el de antes: las motas de color mandan sobre el fondo
            // apagado). Una textura opaca da su color exacto; una casi transparente da el color de
            // lo que se ve, no el de un pixel suelto.
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int px = img.getPixelRGBA(x, y);
                    // 1.21.1: `getPixelRGBA` devuelve ABGR empaquetado en un int.
                    int a = (px >>> 24) & 0xFF;
                    if (a == 0) {
                        continue;                       // totalmente transparente: no cuenta
                    }
                    int r = px & 0xFF;
                    int g = (px >>> 8) & 0xFF;
                    int b = (px >>> 16) & 0xFF;
                    double lr = srgbToLinear(r / 255.0);
                    double lg = srgbToLinear(g / 255.0);
                    double lb = srgbToLinear(b / 255.0);
                    // [DELTA] C2-fix (2026-10-19): PESO POR SATURACION.
                    //
                    // MEDIDO con captura del General: la obsidiana llorosa salia muy DESATURADA cuando su
                    // luz tiene que ser azul fuerte tendiendo a morado. Causa: el promedio PLANO de su
                    // textura (azul + morado + motas oscuras) da un gris violaceo y las motas de color se
                    // diluyen. El plan ya lo habia advertido ("un bloque multicolor da un promedio barro =>
                    // sesgar hacia los pixeles con mas saturacion") y no estaba implementado.
                    // Pesar por (max - min) hace que las motas manden; el piso 0.05 evita que un bloque
                    // gris quede sin color.
                    double sat = Math.max(lr, Math.max(lg, lb)) - Math.min(lr, Math.min(lg, lb));
                    if (sat < 0.05) {
                        sat = 0.05;
                    }
                    double wpx = sat * (a / 255.0);
                    sr += wpx * lr;
                    sg += wpx * lg;
                    sb += wpx * lb;
                    sw += wpx;
                    n++;
                }
            }
            if (n == 0 || sw <= 0.0) {
                return WHITE;
            }
            float[] out = { (float) (sr / sw), (float) (sg / sw), (float) (sb / sw) };
            float max = Math.max(out[0], Math.max(out[1], out[2]));
            if (max > 0.001f) {
                out[0] /= max;
                out[1] /= max;
                out[2] /= max;
            }
            // [DELTA] P7 (2026-10-20): TELEMETRIA DEL COLOR DEL EMISOR.
            //
            // POR QUE: el General reporto "a ese cumulo de lava solo le veo luz, 0 color" (el
            // 2026-10-20). El color de la luz sale de PROMEDIAR la textura del bloque => si el
            // promedio sale blanco, la luz sale blanca (y no hay color que ver). Esta linea dice,
            // POR BLOQUE EMISOR, el color que se usa, de donde sale (el sprite) y cuantos pixeles
            // entraron => se ve de inmediato si un bloque sale sin color.
            //
            // ACOTADO: los primeros 40 bloques emisores distintos (el cache ya deduplica) => no
            // llena el log. El flag `-Dorganellium.light.emitterColorLog=false` lo apaga.
            if (LOG_COLORS && logged < 40) {
                logged++;
                net.vulkanmod.Initializer.LOGGER.info(
                        "[EmitterColor] {} -> rgb=({}, {}, {}) sprite={} pixeles={} tam={}x{}",
                        state.getBlock(), out[0], out[1], out[2], sprite.contents().name(),
                        n, w, h);
            }
            return out;
        } catch (Throwable t) {
            // Una textura rara (o un modelo sin particula) NO puede tirar el render (mu_mu)
            return WHITE;
        }
    }

    /** El nivel del cliente (el que tiene el color del bioma). Null si no hay cliente. */
    private static net.minecraft.world.level.Level nivel() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null) {
                return null;
            }
            net.minecraft.world.level.Level lvl = mc.level;
            if (lvl == null) {
                return null;
            }
            return lvl;
        } catch (Throwable t) {
            return null;
        }
    }

    /** sRGB -> lineal, la formula estandar. Promediar en sRGB oscurece. */
    private static double srgbToLinear(double c) {
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }
}
