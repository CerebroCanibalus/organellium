// [DELTA] (2026-10-28) - Module: neoforge
package net.vulkanmod.render.chunk.build;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.PalettedContainerRO;

/**
 * [DELTA] (2026-10-28) H7: las paletas de bioma de las 3x3 secciones que rodean a la que se
 * meshea, para no volver a preguntar {@code level.getBiome()} celda a celda.
 *
 * <p><b>El problema que resuelve</b>: {@code TintCache.calculateLayer} recorre
 * {@code (16 + 2*blendRadius)^2} posiciones llamando a {@code level.getBiome(pos)}, y eso son
 * <b>6.400 lecturas por seccion</b> con el radio por defecto de Minecraft (2) y <b>14.400</b> con
 * el maximo (7) [aritmetica: 20^2 x 16 y 30^2 x 16]. Cada una cuesta resolver chunk -> seccion ->
 * paleta -> holder. Aqui se resuelve UNA vez por region (9 referencias) y luego cada celda es una
 * lectura de paleta.</p>
 *
 * <p><b>Por que son 9 y no 27</b>: el cache de tinte trabaja por CAPA de Y dentro de la seccion
 * (absY siempre cae en la seccion central), asi que solo hacen falta las 3x3 columnas. La Y no se
 * indexa.</p>
 *
 * <p><b>Por que se guardan REFERENCIAS y no copias</b>: hoy el mesher ya lee la paleta viva a
 * traves de {@code level.getBiome}, asi que copiar anadiria un coste en el hilo de render sin
 * quitar ningun riesgo. Es el mismo criterio que C1b aplico a la luz (por referencia, sin
 * staleness nueva).</p>
 *
 * <p><b>Coordenadas</b>: la paleta de biomas usa la estrategia {@code SECTION_BIOMES}, que es
 * 4x4x4 ({@code PalettedContainer.Strategy.SECTION_BIOMES} tiene {@code sizeBits = 2}), asi que la
 * lectura es {@code ((x & 15) >> 2, (y & 15) >> 2, (z & 15) >> 2)} — exactamente lo que hace
 * {@code LevelChunkSection.getNoiseBiome} con coordenadas de quart. Un off-by-one aqui no da
 * error: da un bioma vecino y un color plausible. (μ_μ)</p>
 */
public final class SectionBiomes {

    private static final int WIDTH = 3;

    @SuppressWarnings("unchecked")
    private final PalettedContainerRO<Holder<Biome>>[] containers =
            new PalettedContainerRO[WIDTH * WIDTH];

    private final int minSecX;
    private final int minSecZ;
    private final Holder<Biome> fallback;

    public SectionBiomes(int minSecX, int minSecZ, Holder<Biome> fallback) {
        this.minSecX = minSecX;
        this.minSecZ = minSecZ;
        this.fallback = fallback;
    }

    /** @param relX/relZ posicion relativa dentro de la 3x3 (0..2); {@code data} puede ser null. (o_o) */
    public void set(int relX, int relZ, PalettedContainerRO<Holder<Biome>> data) {
        if (relX < 0 || relX >= WIDTH || relZ < 0 || relZ >= WIDTH)
            return;

        this.containers[relX * WIDTH + relZ] = data;
    }

    /** Bioma de un bloque absoluto. Nunca devuelve null: fuera de la ventana, plains. (⌒‿⌒) */
    public Holder<Biome> get(int blockX, int blockY, int blockZ) {
        int relX = (blockX >> 4) - this.minSecX;
        int relZ = (blockZ >> 4) - this.minSecZ;

        if (relX < 0 || relX >= WIDTH || relZ < 0 || relZ >= WIDTH)
            return this.fallback;

        PalettedContainerRO<Holder<Biome>> container = this.containers[relX * WIDTH + relZ];

        if (container == null)
            return this.fallback;

        return container.get((blockX & 15) >> 2, (blockY & 15) >> 2, (blockZ & 15) >> 2);
    }
}