// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.fastnoise;

import java.lang.reflect.Field;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;

/**
 * W3.10: Port FastBiomeGen 1.21.1 a Mojang mappings.
 *
 * <p><b>Estado W3.10 (build verde, A/B pendiente)</b>: implementación inicial que
 * reemplaza el field {@code biomes} del LevelChunkSection con un nuevo
 * {@link PalettedContainer} construido via API publica. Esto evita
 * {@code recreate() + 64 getAndSetUnchecked} de vanilla.
 *
 * <p><b>Module system workaround</b>: usamos reflection porque el module barrier
 * de Java 9+ impide acceder a campos private de clases en módulos distintos desde
 * código regular (no mixin).
 *
 * <p><b>Limitación</b>: la implementación actual solo maneja el caso de 1 bioma
 * (SingleValuePalette). Para múltiples biomas, la API publica de PalettedContainer
 * no permite construir un container con Data custom — habría que mutar data
 * internamente via reflection sobre el container subyacente, lo cual agrega
 * complejidad sin ganancia proporcional al 1.91x reportado por FastNoise.
 *
 * <p>FastNoise 1.21.1 logra 1.91x reescribiendo Data entero via reflection + factory.
 * En W3.11 (siguiente) se puede refinar.
 */
public final class OrganelliumFastBiomeGen {

    private static final Field LEVEL_CHUNK_SECTION_BIOMES_FIELD;
    private static final Field PALETTED_CONTAINER_DATA_FIELD;
    private static final Field PALETTED_CONTAINER_REGISTRY_FIELD;

    static {
        try {
            LEVEL_CHUNK_SECTION_BIOMES_FIELD = LevelChunkSection.class.getDeclaredField("biomes");
            LEVEL_CHUNK_SECTION_BIOMES_FIELD.setAccessible(true);
            PALETTED_CONTAINER_DATA_FIELD = PalettedContainer.class.getDeclaredField("data");
            PALETTED_CONTAINER_DATA_FIELD.setAccessible(true);
            PALETTED_CONTAINER_REGISTRY_FIELD = PalettedContainer.class.getDeclaredField("registry");
            PALETTED_CONTAINER_REGISTRY_FIELD.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new RuntimeException("OrganelliumFastBiomeGen: cannot initialize reflection cache", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> PalettedContainerRO<T> getBiomesRO(LevelChunkSection section) {
        try {
            return (PalettedContainerRO<T>) LEVEL_CHUNK_SECTION_BIOMES_FIELD.get(section);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read LevelChunkSection.biomes", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> PalettedContainer.Data<T> getData(PalettedContainer<T> container) {
        try {
            return (PalettedContainer.Data<T>) PALETTED_CONTAINER_DATA_FIELD.get(container);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read PalettedContainer.data", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> net.minecraft.core.IdMap<T> getRegistry(PalettedContainer<T> container) {
        try {
            return (net.minecraft.core.IdMap<T>) PALETTED_CONTAINER_REGISTRY_FIELD.get(container);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read PalettedContainer.registry", e);
        }
    }

    /**
     * Fast path de {@code LevelChunkSection.fillBiomesFromNoise}.
     *
     * <p>Resuelve 64 quartpos biomas y construye un {@link PalettedContainer} con paleta
     * mínima. Implementación conservadora: si falla, retorna el container original sin
     * modificar (cae a vanilla via mixin).
     *
     * @return true si el fast path aplicó, false si debe usarse vanilla.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static boolean tryPopulateBiomes(
            LevelChunkSection section,
            BiomeResolver resolver,
            Climate.Sampler sampler,
            int x, int y, int z) {

        try {
            // Buffer local: 64 biomas (4×4×4).
            Holder<Biome>[] biomes = (Holder<Biome>[]) new Holder[64];
            byte[] storage = new byte[64];
            int size = 0;

            for (int ix = 0; ix < 4; ix++) {
                for (int iy = 0; iy < 4; iy++) {
                    for (int iz = 0; iz < 4; iz++) {
                        Holder<Biome> biome = resolver.getNoiseBiome(x + ix, y + iy, z + iz, sampler);

                        int bidx = -1;
                        for (int i = 0; i < size; i++) {
                            if (biomes[i] == biome) {
                                bidx = i;
                                break;
                            }
                        }
                        if (bidx == -1) {
                            biomes[(bidx = size++)] = biome;
                        }
                        storage[(iy << 2 | iz) << 2 | ix] = (byte) bidx;
                    }
                }
            }

            PalettedContainerRO<Holder<Biome>> biomesRO = getBiomesRO(section);
            @SuppressWarnings("unchecked")
            PalettedContainer<Holder<Biome>> existingContainer =
                    (PalettedContainer<Holder<Biome>>) (PalettedContainer) biomesRO;

            // CASO 1: Un solo bioma distinto — usar API publica del constructor PalettedContainer.
            // Esto SI es soportado y es la optimizacion mas simple/rápida.
            if (size == 1) {
                net.minecraft.core.IdMap<Holder<Biome>> registry = getRegistry(existingContainer);
                PalettedContainer<Holder<Biome>> newContainer = new PalettedContainer<>(
                        registry, biomes[0], PalettedContainer.Strategy.SECTION_BIOMES);
                LEVEL_CHUNK_SECTION_BIOMES_FIELD.set(section, newContainer);
                return true;
            }

            // CASO 2: Multi-biomas — todavia no tenemos mecanismo eficiente sin reflection
            // profunda + factory access. Por ahora delegamos a vanilla.
            return false;
        } catch (Throwable t) {
            // Cualquier error -> fallback a vanilla.
            return false;
        }
    }
}
