// [DELTA] (2026-10-29) - Module: neoforge
//
// L1.1: EL MATERIAL DEL LOD. De (bioma, altura, agua) a un MATERIAL y un TINTE.
//
// POR QUE ESTE FICHERO EXISTE: `LodMalla.colorDe` pintaba una rampa global por altura (agua, arena,
// hierba, piedra, nieve). Eso hacia que TODA la hierba del mundo fuera el mismo verde y que la arena
// de un desierto fuera la misma que la de una playa: el LOD se leia como una maqueta. Aqui el color
// sale de dos datos que el mundo ya tiene y que son deterministas:
//   MATERIAL  que textura se pinta (hierba, arena, arena roja, piedra, nieve, grava, tierra,
//             terracota, agua). Se decide por BIOMA (tags de vanilla) y por ALTURA.
//   TINTE     el color con el que se multiplica esa textura. La hierba y el agua lo llevan del
//             bioma (`Biome.getGrassColor` / `getWaterColor`), que es lo que hace que una llanura y
//             una sabana no sean el mismo verde.
//
// POR QUE POR BIOMA Y NO POR REGLA DE SUPERFICIE: la regla exacta (el arbol `__RAIZ__` que usa el
// coral) da el bloque verdadero, pero cuesta una tabla de 1 columna por celda: mascara de bioma,
// ruidos del arbol y la maquina de estados. Eso es L1.2, y no hace falta para que esto se vea bien:
// a 1024+ bloques lo que se distingue es el TONO y el relieve, no si el bloque es `coarse_dirt` o
// `dirt`. La eleccion de aqui es una funcion PURA de (bioma, altura), asi que es determinista y se
// puede probar sin mundo. (o_-)
//
// DETERMINISMO: `Biome.getGrassColor(x, z)` depende de x,z (el modificador de pantano y de bosque
// oscuro), asi que el tinte se calcula con las coordenadas de la CELDA, no con las del jugador ni
// con un reloj. Misma semilla + mismo bioma = mismo color. (mu_mu)
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.core.Holder;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.biome.Biome;

/**
 * Material y tinte de una celda de LOD. Ver la cabecera del fichero.
 */
public final class LodMateriales {

    /** Sin material: la celda se pinta con la rampa provisional de `LodMalla.colorDe`. */
    public static final byte SIN_MATERIAL = -1;

    public static final byte AGUA = 0;
    public static final byte HIERBA = 1;
    public static final byte ARENA = 2;
    public static final byte ARENA_ROJA = 3;
    public static final byte PIEDRA = 4;
    public static final byte NIEVE = 5;
    public static final byte GRAVA = 6;
    public static final byte TIERRA = 7;
    public static final byte TERRACOTA = 8;
    // [DELTA] (2026-10-30) HOJAS Y TRONCO: el material sale del BLOQUE, no del bioma.
    //
    // POR QUE ES EL CAMBIO QUE ACERCA A DISTANT HORIZONS: con el material por bioma, el techo de una
    // copa (que el heightmap da bien, porque `OCEAN_FLOOR` ignora hojas... salvo en el borde) se
    // pintaba `hierba` y un bosque se leia como una alfombra verde. Con `HOJAS` la masa forestal
    // conserva su textura y su tono a 500 bloques, que es justo lo que hace DH. (o_-)
    public static final byte HOJAS = 9;
    public static final byte TRONCO = 10;

    /** Cuantos materiales hay (el resolvedor de sprites se indexa por esto). */
    public static final int N = 11;

    /** Tinte neutro: la textura se pinta tal cual. */
    public static final int BLANCO = 0xFFFFFF;

    /**
     * Por encima de esta altura, una montana se pinta como roca aunque su bioma sea de hierba. Es el
     * corte de vanilla para la linea de arboles (~140 en el overworld ampliado).
     */
    private static final int ALTURA_ROCA = 140;

    /**
     * Altura por debajo de la cual la montana ya es roca desnuda. Se separa del corte de nieve
     * porque entre los dos esta la pared de piedra, que es la que da el relieve.
     */
    private static final int ALTURA_PIEDRA = 110;

    private LodMateriales() {
    }

    /**
     * Material de una celda. PURA.
     *
     * @param bioma    bioma de la columna, o {@code null} si no hay resolvedor (servidor sin mundo)
     * @param techo    Y de la superficie de la celda
     * @param agua     nivel del agua, {@code -1} si esta seca
     * @param nivelMar nivel del mar del generador
     * @return el material, o {@link #SIN_MATERIAL} si no se puede decidir
     */
    public static byte materialDe(Holder<Biome> bioma, int techo, int agua, int nivelMar) {
        if (techo == Integer.MIN_VALUE) {
            return SIN_MATERIAL;
        }

        // Bajo el mar manda el agua, no el bioma: un fondo oceanico es agua aunque el bioma sea de
        // arena. (o_-)
        if (agua >= 0 && techo < agua) {
            return AGUA;
        }

        if (bioma == null) {
            return SIN_MATERIAL;
        }

        // El orden importa y es el mismo que usa vanilla para elegir la superficie: primero la
        // playa (altura), luego la roca (altura), luego el bioma.
        if (techo <= nivelMar + 1) {
            return ARENA;
        }

        if (bioma.is(BiomeTags.IS_BADLANDS)) {
            return ARENA_ROJA;
        }

        if (bioma.is(BiomeTags.IS_BEACH)) {
            return ARENA;
        }

        if (techo >= ALTURA_ROCA) {
            return NIEVE;
        }

        if (bioma.is(BiomeTags.IS_MOUNTAIN) && techo >= ALTURA_PIEDRA) {
            return PIEDRA;
        }

        if (esFrio(bioma)) {
            return NIEVE;
        }

        if (bioma.is(BiomeTags.IS_OCEAN) || bioma.is(BiomeTags.IS_DEEP_OCEAN)) {
            return GRAVA;
        }

        if (esCalidoYSeco(bioma)) {
            return ARENA;
        }

        return HIERBA;
    }

    /**
     * Tinte del material. PURA.
     *
     * <p>La hierba y el agua llevan el color del bioma; todo lo demas va a blanco, porque su textura
     * ya viene coloreada y multiplicarla por el color del bioma la ensuciaria (una playa de un
     * desierto no se tine de verde). (o_-)</p>
     */
    public static int tinteDe(byte material, Holder<Biome> bioma, int wx, int wz) {
        if (bioma == null) {
            return BLANCO;
        }

        Biome b = bioma.value();

        return switch (material) {
            case AGUA -> b.getWaterColor() & BLANCO;
            case HIERBA -> b.getGrassColor(wx, wz) & BLANCO;
            // [DELTA] (2026-10-30) HOJAS: tinte de follaje oscurecido. La copa del LOD se dibuja
            // PLANA (sin sprite: `AtlasLod` no tiene tile para HOJAS, asi que el shader cae a
            // `vertexColor`), y un verde de hojas oscurecido es exactamente lo que se ve en Distant
            // Horizons a esa distancia. Se deriva del color de hierba porque `getGrassColor` existe
            // seguro en todas las versiones; un `getFoliageColor` que cambie de firma romperia la
            // compilacion por un detalle cosmetico. (o_-)
            case HOJAS -> {
                int c = b.getGrassColor(wx, wz) & BLANCO;
                int r = (((c >> 16) & 0xFF) * 3) / 4;
                int g = (((c >> 8) & 0xFF) * 3) / 4;
                int bl = ((c & 0xFF) * 3) / 4;

                yield (r << 16) | (g << 8) | bl;
            }
            case TRONCO -> 0x6B4F2A;
            default -> BLANCO;
        };
    }

    /** Frio de verdad: el corte de vanilla para "cae nieve" es 0.15 de temperatura base. (mu_mu) */
    public static boolean esFrio(Holder<Biome> bioma) {
        return bioma != null && bioma.value().getBaseTemperature() < 0.15f;
    }

    /**
     * Calido y seco = desierto. No hay tag de desierto en `BiomeTags` (si de badlands y de playa),
     * asi que se usa la temperatura base: el desierto es 2.0 y el badlands tambien, pero el badlands
     * ya salio antes por su tag. La sabana (1.2) y la jungla (0.95) no caen aqui. (o_-)
     */
    public static boolean esCalidoYSeco(Holder<Biome> bioma) {
        return bioma != null && bioma.value().getBaseTemperature() >= 1.9f;
    }

    /** Nombre del material, para las sondas. Nunca para decidir nada. (o_o) */
    public static String nombre(byte material) {
        return switch (material) {
            case AGUA -> "agua";
            case HIERBA -> "hierba";
            case ARENA -> "arena";
            case ARENA_ROJA -> "arena_roja";
            case PIEDRA -> "piedra";
            case NIEVE -> "nieve";
            case GRAVA -> "grava";
            case TIERRA -> "tierra";
            case TERRACOTA -> "terracota";
            case HOJAS -> "hojas";
            case TRONCO -> "tronco";
            default -> "sin_material";
        };
    }

    /**
     * [DELTA] (2026-10-30) Material a partir del BLOQUE superficial real.
     *
     * <p>Es la pieza que hace que un bosque se lea como bosque: el bloque que hay encima de la
     * columna manda sobre el bioma. Devuelve {@link #SIN_MATERIAL} cuando el bloque no decide
     * (arena de playa, badlands...) y entonces resuelve el bioma, que es el camino de siempre. Se
     * compara por IDENTIDAD de bloque a proposito: las etiquetas cambian entre versiones y aqui un
     * falso positivo pinta medio mundo de gris. (o_-)</p>
     */
    public static byte materialDeBloque(net.minecraft.world.level.block.state.BlockState estado) {
        if (estado == null || estado.isAir()) {
            return SIN_MATERIAL;
        }

        var bloque = estado.getBlock();

        if (bloque instanceof net.minecraft.world.level.block.LeavesBlock) {
            return HOJAS;
        }

        if (estado.is(net.minecraft.tags.BlockTags.LOGS)) {
            return TRONCO;
        }

        if (bloque == net.minecraft.world.level.block.Blocks.SNOW_BLOCK
                || estado.is(net.minecraft.tags.BlockTags.SNOW)) {
            return NIEVE;
        }

        if (bloque == net.minecraft.world.level.block.Blocks.SAND) {
            return ARENA;
        }

        if (bloque == net.minecraft.world.level.block.Blocks.RED_SAND) {
            return ARENA_ROJA;
        }

        if (bloque == net.minecraft.world.level.block.Blocks.GRAVEL
                || bloque == net.minecraft.world.level.block.Blocks.CLAY) {
            return GRAVA;
        }

        if (bloque == net.minecraft.world.level.block.Blocks.DIRT
                || bloque == net.minecraft.world.level.block.Blocks.COARSE_DIRT
                || bloque == net.minecraft.world.level.block.Blocks.PODZOL
                || bloque == net.minecraft.world.level.block.Blocks.MYCELIUM) {
            return TIERRA;
        }

        if (bloque == net.minecraft.world.level.block.Blocks.GRASS_BLOCK
                || bloque == net.minecraft.world.level.block.Blocks.MOSS_BLOCK) {
            return HIERBA;
        }

        if (bloque == net.minecraft.world.level.block.Blocks.STONE
                || bloque == net.minecraft.world.level.block.Blocks.DEEPSLATE
                || bloque == net.minecraft.world.level.block.Blocks.ANDESITE
                || bloque == net.minecraft.world.level.block.Blocks.DIORITE
                || bloque == net.minecraft.world.level.block.Blocks.GRANITE) {
            return PIEDRA;
        }

        return SIN_MATERIAL;
    }
}
