// [DELTA]
package team.visceral.organellium.render.lighting;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * [DELTA] LUMINA (2026-10-21): LOS EMISORES "DE LORE" (los que el General pidio que iluminen
 * porque tienen sentido en el mundo, aunque vanilla no les de luz).
 *
 * <p><b>POR QUE EXISTE</b>: el motor descubre los emisores de bloque por
 * {@code BlockState.getLightEmission()} (generico: cualquier bloque de cualquier mod ilumina sin
 * registrar nada). Pero hay bloques que <b>deberian</b> iluminar y vanilla no les da luz porque su
 * estado no cambia (o no tiene "estado encendido"):</p>
 *
 * <ul>
 *   <li><b>el polvo de redstone ENCENDIDO</b> (brilla rojo: es energia);</li>
 *   <li><b>el cubo de magma ENCENDIDO</b> (el magma lleva su propia luz dentro);</li>
 *   <li><b>el torchflower</b> (brilla verde, es una flor de la cueva de los arcos).</li>
 * </ul>
 *
 * <p><b>LO QUE YA FUNCIONA Y NO SE TOCA</b> (esta clase no los duplica): el <b>bloque de redstone</b>
 * (la lampara y la antorcha de redstone) y el <b>cubo de magma</b> sin encender, porque su
 * blockstate YA cambia con el "encendido" ({@code RedstoneLampBlock.LIT} = 15,
 * {@code RedstoneTorchBlock.LIT} = 14) =&gt; el motor los hornea solo. Y la <b>cubeta de lava</b> ilumina
 * cuando se USA (coloca lava, que emite 15); en la mano es una fuente DINAMICA
 * ({@code DynLightSource}).</p>
 *
 * <p><b>EL CRISTAL DEL END NO ESTA AQUI</b> (el General lo corrigio el 2026-10-21, y el registro de
 * vanilla le da la razon): en 1.21.1 <b>NO existe</b> {@code Blocks.END_CRYSTAL} ni
 * {@code EndCrystalBlock}: el cristal del End es <b>solo la entidad</b>
 * ({@code EndCrystalEntity}) =&gt; es una fuente DINAMICA (va por el splat), y esta en
 * {@code DynLightSource}.</p>
 *
 * <p><b>UNA SOLA VERDAD</b>: las reglas viven aqui y las usa {@link SectionEmitters} (el barrido que
 * hornea el campo). El espejo de CPU (la sonda de paridad) lee el <i>packing</i> de los emisores, no
 * las reglas =&gt; las hereda sin duplicar nada =&gt; la sonda no puede dar desajustes por esto.</p>
 *
 * <p><b>COLORES</b>: normalizados (el canal mas fuerte a 1), como los que devuelve
 * {@code EmitterColor} (que normaliza igual).</p>
 */
public final class LoreEmitters {

    // --- los colores (normalizados: el canal mas fuerte a 1) ---
    /** El polvo de redstone encendido: rojo de energia. */
    private static final float[] REDSTONE_RGB = { 1.00f, 0.08f, 0.05f };
    /** El magma encendido: naranja caliente. */
    private static final float[] MAGMA_RGB = { 1.00f, 0.38f, 0.06f };
    /** La cubeta de lava: magma liquido, naranja. */
    private static final float[] LAVA_RGB = { 1.00f, 0.45f, 0.10f };
    /** El aliento de dragon (la nube y el frasco): gris-violeta. */
    private static final float[] BREATH_RGB = { 0.62f, 0.50f, 0.78f };
    /** El torchflower: verde (la flor de la cueva de los arcos). */
    private static final float[] TORCHFLOWER_RGB = { 0.45f, 0.95f, 0.35f };

    private LoreEmitters() {
    }

    /**
     * El bloque es UNO de los que tienen regla de lore (chequeo barato: 4 comparaciones).
     * <p>Se usa como early-out en el barrido de la seccion (que mira 4096 bloques): el caso comun
     * es que el bloque NO sea ninguno de estos, y hay que pagar lo minimo.</p>
     */
    public static boolean isCandidate(BlockState state) {
        return state != null && (state.is(Blocks.REDSTONE_WIRE)
                || state.is(Blocks.REDSTONE_BLOCK)
                || state.is(Blocks.TORCHFLOWER) || state.is(Blocks.MAGMA_BLOCK));
    }

    /**
     * El nivel de luz (0 = no ilumina) de un bloque, por las reglas de lore.
     *
     * @param state   el estado del bloque
     * @param below   el bloque de DEBAJO (el del magma) o null si no se sabe
     */
    public static int level(BlockState state, LevelReader level, BlockState below) {
        if (state == null) {
            return 0;
        }
        // El polvo de redstone ENCENDIDO (tiene SEÑAL: `POWER` > 0). En 1.21.1 el polvo usa
        // `RedStoneWireBlock.POWER` (un IntegerProperty con la potencia), no un booleano.
        if (state.is(Blocks.REDSTONE_WIRE) && state.getValue(RedStoneWireBlock.POWER) > 0) {
            return 7;
        }
        // El BLOQUE de redstone (el que guarda la redstone): el General lo pidio el 2026-10-21
        // ("faltó el bloque de redstone que siempre debe emitir poquito") => SIEMPRE emite, y poco
        // (nivel 3 de 15): es un bloque lleno de energia, no una lampara.
        if (state.is(Blocks.REDSTONE_BLOCK)) {
            return 3;
        }
        // El torchflower (si vanilla ya le da luz, esta regla no lo empeora: el nivel es el maximo).
        if (state.is(Blocks.TORCHFLOWER)) {
            return 2;
        }
        // El cubo de magma ENCENDIDO: lo que lo enciende es tener OTRO magma debajo (o un piston).
        if (state.is(Blocks.MAGMA_BLOCK) && below != null && below.is(Blocks.MAGMA_BLOCK)) {
            return 8;
        }
        return 0;
    }

    /**
     * El color de las reglas de lore, o null si el bloque no es uno de ellos (entonces manda el
     * color de la textura, que es lo de siempre).
     */
    public static float[] color(BlockState state) {
        if (state == null) {
            return null;
        }
        if (state.is(Blocks.REDSTONE_WIRE) || state.is(Blocks.REDSTONE_BLOCK)) {
            return REDSTONE_RGB;
        }
        if (state.is(Blocks.TORCHFLOWER)) {
            return TORCHFLOWER_RGB;
        }
        if (state.is(Blocks.MAGMA_BLOCK)) {
            return MAGMA_RGB;
        }
        return null;
    }

    /** El bloque de DEBAJO (para la regla del magma). Null si no se puede saber. */
    public static BlockState below(LevelReader level, int x, int y, int z) {
        if (level == null) {
            return null;
        }
        try {
            return level.getBlockState(new BlockPos(x, y - 1, z));
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * [DELTA] LUMINA (2026-10-21): LOS <b>ITEMS</b> QUE SON FUENTES DE LUZ SIN SER BLOQUES.
     *
     * <p>El motor descubre los emisores por {@code BlockState.getLightEmission()}, y un item que no
     * es un bloque (una {@code BucketItem}) no llega por ahi. La <b>cubeta de lava</b> es el caso: el
     * General la pidio (2026-10-21) y la complains que "cuando la tiro no ilumina" (el item tirado
     * es una entidad, y su ruta era solo para {@code BlockItem}).</p>
     *
     * @return el nivel (0 = no ilumina)
     */
    public static int itemLevel(net.minecraft.world.item.ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return 0;
        }
        // La cubeta de lava: lleva magma dentro => ilumina como la lava (nivel 15).
        if (stack.is(net.minecraft.world.item.Items.LAVA_BUCKET)) {
            return 15;
        }
        // [DELTA] LUMINA (2026-10-21, tarde): el ITEM `dragon_breath` (el General lopidio
        // explicitamente: "me refiero al objeto dragon_breath"). Es un frasco con el aliento del
        // dragon => ilumina como la nube (nivel 7, gris-violeta).
        if (stack.is(net.minecraft.world.item.Items.DRAGON_BREATH)) {
            return 7;
        }
        return 0;
    }

    /** El color de un item fuente (null si no es uno). */
    public static float[] itemColor(net.minecraft.world.item.ItemStack stack) {
        if (stack == null) {
            return null;
        }
        if (stack.is(net.minecraft.world.item.Items.LAVA_BUCKET)) {
            return LAVA_RGB;
        }
        if (stack.is(net.minecraft.world.item.Items.DRAGON_BREATH)) {
            return BREATH_RGB;
        }
        return null;
    }

    /**
     * El bloque de DEBAJO, usando la seccion que ya tenemos a mano (el caso comun: y > 0) y
     * cayendo al nivel (y == 0, donde el bloque de abajo esta en la seccion de abajo).
     *
     * <p><b>LA TRAMPA (medida el 2026-10-21: CRASH AL ENCENDER EL REDSTONE)</b>:
     * {@code LevelChunkSection.getBlockState} espera las coordenadas <b>RELATIVAS A LA SECCION</b>
     * (0..15). Pasarle las absolutas (seccion*16 + x) lee fuera del paletado y revienta con
     * {@code IllegalArgumentException: The value -233 is not in the specified inclusive range of
     * 0 to 4095} (el indice del {@code SimpleBitStorage}). Por eso aqui van SEPARADAS las dos
     * coordenadas: las relativas para la seccion y las absolutas para el nivel.</p>
     *
     * @param x, y, z       RELATIVAS a la seccion (0..15)
     * @param absX, absY, absZ ABSOLUTAS en el mundo (para el nivel)
     */
    public static BlockState belowOf(LevelChunkSection section, LevelReader level,
            int x, int y, int z, int absX, int absY, int absZ) {
        // La validacion convierte un crash OPACO (el del SimpleBitStorage: "The value -233 is not
        // in the specified inclusive range of 0 to 4095") en un error que se lee en un segundo.
        if (x < 0 || x > 15 || z < 0 || z > 15 || y < 0 || y > 15) {
            throw new IllegalArgumentException("LoreEmitters.belowOf: las coordenadas deben ser RELATIVAS "
                    + "a la seccion (0..15), y llegaron " + x + "," + y + "," + z
                    + " (absolutas " + absX + "," + absY + "," + absZ + ")");
        }
        if (section != null && y > 0) {
            return section.getBlockState(x, y - 1, z);
        }
        return below(level, absX, absY, absZ);
    }
}
