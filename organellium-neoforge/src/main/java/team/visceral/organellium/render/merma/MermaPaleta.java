// [DELTA] MERMA (2026-12-22) - Module: neoforge
//
// PALETA DE SPRITES Y TIPOS DE SUPERFICIE. Los rects UV se sacan del atlas de bloques de
// vanilla (MISMAS texturas, no un atlas LOD aparte) en el hilo de render; el trabajador de MERMA
// recibe esta tabla ya resuelta y no toca Minecraft.
// [DELTA] MERMA (2026-12-22 noche) SUPERSET REAL: tipos de bloque de las reglas de superficie del
// overworld (terracota, podzol, musgo, madera de builds cercanos...) y sprites de tronco/hoja por
// especie para los arboles discretos de la banda cercana. Todo sale del MISMO atlas. (o_-)
package team.visceral.organellium.render.merma;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.InventoryMenu;

public final class MermaPaleta {

    public static final int GRASS = 0;
    public static final int SAND = 1;
    public static final int RED_SAND = 2;
    public static final int SNOW = 3;
    public static final int STONE = 4;
    public static final int MYCELIUM = 5;
    public static final int GRAVEL = 6;
    public static final int DIRT = 7;
    public static final int ICE = 8;
    /** Copa de arbol del muestreo de superficie (moss/hierba tintada con follaje). (o_-) */
    public static final int COPA = 9;
    public static final int COARSE_DIRT = 10;
    public static final int PODZOL = 11;
    public static final int CALCITE = 12;
    public static final int PACKED_ICE = 13;
    public static final int MUD = 14;
    public static final int TERRACOTTA = 15;
    public static final int ORANGE_TERRACOTTA = 16;
    public static final int WHITE_TERRACOTTA = 17;
    public static final int SANDSTONE = 18;
    public static final int YELLOW_TERRACOTTA = 19;
    public static final int BROWN_TERRACOTTA = 20;
    public static final int RED_TERRACOTTA = 21;
    public static final int MADERA = 22;
    /** Lava superficial (chunks guardados / orilla): sprite real y emisora de luz. (o_-) */
    public static final int LAVA = 23;
    public static final int TIPOS = 24;

    /** Especies de arbol para el sprite de hoja/tronco. (o_-) */
    public static final int ARBOL_ROBLE = 0;
    public static final int ARBOL_ABETO = 1;
    public static final int ARBOL_BIRCH = 2;
    public static final int ARBOL_JUNGLA = 3;
    public static final int ARBOL_ACACIA = 4;
    public static final int ARBOL_OSCURO = 5;
    public static final int ARBOL_MANGLE = 6;
    public static final int ARBOLES = 7;

    private static final String[] TOP = {
            "block/grass_block_top",
            "block/sand",
            "block/red_sand",
            "block/snow",
            "block/stone",
            "block/mycelium_top",
            "block/gravel",
            "block/dirt",
            "block/ice",
            "block/grass_block_top",
            "block/coarse_dirt",
            "block/podzol_top",
            "block/calcite",
            "block/packed_ice",
            "block/mud",
            "block/terracotta",
            "block/orange_terracotta",
            "block/white_terracotta",
            "block/sandstone_top",
            "block/yellow_terracotta",
            "block/brown_terracotta",
            "block/red_terracotta",
            "block/oak_planks",
            "block/lava_still",
    };
    private static final String[] SIDE = {
            "block/grass_block_side",
            "block/sand",
            "block/red_sand",
            "block/snow",
            "block/stone",
            "block/mycelium_side",
            "block/gravel",
            "block/dirt",
            "block/ice",
            "block/moss_block",
            "block/coarse_dirt",
            "block/podzol_side",
            "block/calcite",
            "block/packed_ice",
            "block/mud",
            "block/terracotta",
            "block/orange_terracotta",
            "block/white_terracotta",
            "block/sandstone",
            "block/yellow_terracotta",
            "block/brown_terracotta",
            "block/red_terracotta",
            "block/oak_planks",
            "block/lava_still",
    };
    private static final String[] HOJA = {
            "block/oak_leaves",
            "block/spruce_leaves",
            "block/birch_leaves",
            "block/jungle_leaves",
            "block/acacia_leaves",
            "block/dark_oak_leaves",
            "block/mangrove_leaves",
    };
    private static final String[] TRONCO = {
            "block/oak_log",
            "block/spruce_log",
            "block/birch_log",
            "block/jungle_log",
            "block/acacia_log",
            "block/dark_oak_log",
            "block/mangrove_log",
    };
    private static final String AGUA = "block/water_still";
    private static final String HIELO = "block/ice";

    private final float[][] arriba = new float[TIPOS][4];
    private final float[][] lado = new float[TIPOS][4];
    private final float[][] hoja = new float[ARBOLES][4];
    private final float[][] tronco = new float[ARBOLES][4];
    private final float[] agua = new float[4];
    private final float[] hielo = new float[4];

    MermaPaleta() {
    }

    /** Construye la paleta desde el atlas actual; null si el atlas no esta listo. (o_-) */
    public static MermaPaleta construir(Minecraft mc) {
        if (mc == null || mc.getModelManager() == null) {
            return null;
        }
        TextureAtlas atlas = mc.getModelManager().getAtlas(InventoryMenu.BLOCK_ATLAS);
        if (atlas == null) {
            return null;
        }
        try {
            MermaPaleta p = new MermaPaleta();
            for (int i = 0; i < TIPOS; i++) {
                copiar(atlas, TOP[i], p.arriba[i], "block/stone");
                copiar(atlas, SIDE[i], p.lado[i], "block/stone");
            }
            for (int i = 0; i < ARBOLES; i++) {
                copiar(atlas, HOJA[i], p.hoja[i], "block/oak_leaves");
                copiar(atlas, TRONCO[i], p.tronco[i], "block/oak_log");
            }
            copiar(atlas, AGUA, p.agua, "block/stone");
            copiar(atlas, HIELO, p.hielo, "block/ice");
            return p;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void copiar(TextureAtlas atlas, String nombre, float[] dst, String respaldo) {
        TextureAtlasSprite s = resolver(atlas, nombre);
        if (s == null) {
            s = resolver(atlas, respaldo);
        }
        if (s == null) {
            dst[0] = 0.0f;
            dst[1] = 0.0f;
            dst[2] = 0.0f;
            dst[3] = 0.0f;
            return;
        }
        dst[0] = s.getU0();
        dst[1] = s.getV0();
        dst[2] = s.getU1();
        dst[3] = s.getV1();
    }

    private static TextureAtlasSprite resolver(TextureAtlas atlas, String nombre) {
        try {
            return atlas.getSprite(ResourceLocation.withDefaultNamespace(nombre));
        } catch (Throwable t) {
            return null;
        }
    }

    public float[] arriba(int tipo) {
        return arriba[tipo < 0 || tipo >= TIPOS ? STONE : tipo];
    }

    public float[] lado(int tipo) {
        return lado[tipo < 0 || tipo >= TIPOS ? STONE : tipo];
    }

    public float[] hoja(int especie) {
        return hoja[especie < 0 || especie >= ARBOLES ? ARBOL_ROBLE : especie];
    }

    public float[] tronco(int especie) {
        return tronco[especie < 0 || especie >= ARBOLES ? ARBOL_ROBLE : especie];
    }

    public float[] agua() {
        return agua;
    }

    public float[] hielo() {
        return hielo;
    }
}
