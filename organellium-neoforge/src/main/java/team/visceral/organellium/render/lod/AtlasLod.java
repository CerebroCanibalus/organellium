// [DELTA] (2026-10-29) - Module: neoforge
//
// L1.1: EL ATLAS DEL LOD. Material -> rect de sprite en el atlas de bloques.
//
// POR QUE ESTA CLASE VIVE EN `render/lod` Y NO EN `worldgen/gpu`: el atlas es del CLIENTE
// (`Minecraft`), y `LodMalla` la usan los tests del worldgen sin cliente ni recursos. `LodMalla`
// pide un `ResolutorSprite` (una interfaz), los tests pasan uno fijo y aqui esta el de verdad. Asi
// el constructor de malla sigue siendo puro y probable. (o_-)
//
// POR QUE POR NOMBRE DE TEXTURA Y NO POR MODELO: `BakedModel.getQuads(state, UP, ...)` no devuelve
// nada para los liquidos (el agua se dibuja por su propio camino), y para `grass_block` devuelve el
// modelo entero (que ademas trae el lado). Pedir el sprite por su `ResourceLocation` es exacto, no
// depende del modelo y cubre el agua con el mismo codigo. El precio es que la lista de texturas esta
// escrita a mano: si un material nuevo no aparece aqui, se ve el sprite de "missing" y se nota.
//
// RECARGA DE RECURSOS: el `TextureAtlas` es un objeto NUEVO tras un resource pack o un F3+T, asi que
// la cache se tira sola comparando la IDENTIDAD del atlas. No hace falta evento ni `invalidar()`
// desde fuera (existe igual, para los tests). (o_-)
package team.visceral.organellium.render.lod;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.InventoryMenu;

import team.visceral.organellium.worldgen.gpu.LodMalla;
import team.visceral.organellium.worldgen.gpu.LodMateriales;

/**
 * Resolvedor de sprites del atlas de bloques para el LOD. Ver la cabecera del fichero.
 */
final class AtlasLod implements LodMalla.ResolutorSprite {

    /** Texturas de la cara de arriba por material, en el orden de `LodMateriales`. (o_-) */
    private static final ResourceLocation[] ARRIBA = new ResourceLocation[LodMateriales.N];
    /** Texturas de la pared por material. (o_-) */
    private static final ResourceLocation[] LADO = new ResourceLocation[LodMateriales.N];

    static {
        ARRIBA[LodMateriales.AGUA] = textura("water_still");
        LADO[LodMateriales.AGUA] = textura("water_flow");

        ARRIBA[LodMateriales.HIERBA] = textura("grass_block_top");
        LADO[LodMateriales.HIERBA] = textura("grass_block_side");

        ARRIBA[LodMateriales.ARENA] = textura("sand");
        LADO[LodMateriales.ARENA] = textura("sand");

        ARRIBA[LodMateriales.ARENA_ROJA] = textura("red_sand");
        LADO[LodMateriales.ARENA_ROJA] = textura("red_sand");

        ARRIBA[LodMateriales.PIEDRA] = textura("stone");
        LADO[LodMateriales.PIEDRA] = textura("stone");

        ARRIBA[LodMateriales.NIEVE] = textura("snow");
        LADO[LodMateriales.NIEVE] = textura("snow");

        ARRIBA[LodMateriales.GRAVA] = textura("gravel");
        LADO[LodMateriales.GRAVA] = textura("gravel");

        ARRIBA[LodMateriales.TIERRA] = textura("dirt");
        LADO[LodMateriales.TIERRA] = textura("dirt");

        ARRIBA[LodMateriales.TERRACOTA] = textura("terracotta");
        LADO[LodMateriales.TERRACOTA] = textura("terracotta");
    }

    /** El atlas con el que se resolvio la cache: si cambia (reload), se vuelve a resolver. (x_x) */
    private static Object atlasVisto;
    private static float[][] rectArriba;
    private static float[][] rectLado;

    private static ResourceLocation textura(String nombre) {
        return ResourceLocation.withDefaultNamespace("block/" + nombre);
    }

    /** Tira la cache. Solo lo necesitan los tests y una recarga forzada. (o_o) */
    static void invalidar() {
        atlasVisto = null;
        rectArriba = null;
        rectLado = null;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Se llama dos veces por celda (arriba y pared), o sea ~70.000 veces por reconstruccion: por
     * eso resuelve contra arrays ya calculados y no busca el sprite cada vez. (o_O)</p>
     */
    @Override
    public float[] rect(byte material, boolean superior) {
        if (material < 0 || material >= LodMateriales.N) {
            return null;
        }

        TextureAtlas atlas = atlas();

        if (atlas == null) {
            return null;
        }

        float[][] tabla = superior ? rectArriba : rectLado;
        float[] ya = tabla[material];

        if (ya != null) {
            return ya;
        }

        ResourceLocation nombre = (superior ? ARRIBA : LADO)[material];

        if (nombre == null) {
            return null;
        }

        TextureAtlasSprite sprite = atlas.getSprite(nombre);
        float[] rect = {sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1()};
        tabla[material] = rect;

        return rect;
    }

    /**
     * El atlas de bloques, o {@code null} si no hay cliente. Si el atlas cambio de instancia se tira
     * la cache: los rects viejos apuntan a un atlas que ya no se dibuja. (o_-)
     *
     * <p>Se pide a `ModelManager` y NO a `Minecraft.getTextureAtlas`, porque ese devuelve una
     * `Function` NUEVA en cada llamada (un method reference recien creado): comparar su identidad
     * tiraria la cache en cada frame. `ModelManager.getAtlas` devuelve el `TextureAtlas` de verdad,
     * que es el mismo objeto hasta que se recargan los recursos. (x_x)</p>
     */
    private static TextureAtlas atlas() {
        Minecraft mc = Minecraft.getInstance();

        if (mc == null) {
            return null;
        }

        TextureAtlas atlas = mc.getModelManager().getAtlas(InventoryMenu.BLOCK_ATLAS);

        if (atlas == null) {
            return null;
        }

        if (atlas != atlasVisto) {
            atlasVisto = atlas;
            rectArriba = new float[LodMateriales.N][];
            rectLado = new float[LodMateriales.N][];
        }

        return atlas;
    }
}
