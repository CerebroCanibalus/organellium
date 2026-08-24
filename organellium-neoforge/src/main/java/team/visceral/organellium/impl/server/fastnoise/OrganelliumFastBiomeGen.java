package team.visceral.organellium.impl.server.fastnoise;

import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainer.Data;
import net.minecraft.world.level.chunk.PalettedContainer.Strategy;
import net.minecraft.world.level.chunk.SingleValuePalette;
import team.visceral.organellium.impl.server.accessors.LevelChunkSectionAccessor;
import team.visceral.organellium.impl.server.accessors.PalettedContainerDataAccessor;

/**
 * W3.10: Port FastBiomeGen 1.21.1 a Mojang mappings.
 *
 * <p>Reemplaza {@code LevelChunkSection.fillBiomesFromNoise(BiomeResolver, Climate.Sampler, int, int, int)}
 * con una implementación optimizada:
 * <ul>
 *   <li>Calcula 64 biomas (4×4×4 cell) en un {@code byte[64]} storage intermedio.</li>
 *   <li>Linear scan para indexar biomas distintos (max ~64 types pero típicamente 2-5).</li>
 *   <li>Crea un nuevo {@link Data} con paleta mínima ({@code MathHelper.ceilLog2(size)}) —
 *       evita {@code recreate()} + 64 {@code getAndSetUnchecked} de vanilla.</li>
 * </ul>
 *
 * <p><b>Ganancia esperada</b>: ~1.91x en fill biomas (FastNoise 1.21.1).
 *
 * <p><b>Adaptación Mojang</b>: {@code SingularPalette} (yarn) = {@link SingleValuePalette}.
 * NO necesitamos {@code DataProvider} (no existe en Mojang); las factories son
 * static fields en {@link Strategy}.
 */
public final class OrganelliumFastBiomeGen {

    /**
     * Fast path de {@code LevelChunkSection.fillBiomesFromNoise}.
     *
     * <p>El método es package-private (mismo package que {@code LevelChunkSection}),
     * pero nuestro mixin en {@code team.visceral.organellium.mixin.features.server.fastnoise}
     * NO puede llamar métodos package-private directamente — usamos este dispatcher estático.
     *
     * @param section la sección a poblar
     * @param resolver biome source
     * @param sampler climate sampler
     * @param x chunk min X (en quartpos)
     * @param y chunk min Y (en quartpos)
     * @param z chunk min Z (en quartpos)
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void populateBiomes(
            LevelChunkSection section,
            BiomeResolver resolver,
            Climate.Sampler sampler,
            int x, int y, int z) {

        // Buffer local: 64 biomas (4×4×4). Tamaño suficiente para todas las
        // secciones reales (overworld típicamente tiene 2-8 biomas distintos por chunk).
        Holder<Biome>[] biomes = (Holder<Biome>[]) new Holder[64];
        byte[] storage = new byte[64];
        int size = 0;

        // Triple-nested loop: 4×4×4 = 64 quartpos samples.
        for (int ix = 0; ix < 4; ix++) {
            for (int iy = 0; iy < 4; iy++) {
                for (int iz = 0; iz < 4; iz++) {
                    Holder<Biome> biome = resolver.getNoiseBiome(x + ix, y + iy, z + iz, sampler);

                    // Linear scan para indexar biomas distintos.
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

        // Construir nuevo PalettedContainer.Data con paleta mínima.
        // AT: PalettedContainer.data (private, mutable), biomes (private) accesibles via LevelChunkSectionAccessor.
        @SuppressWarnings("unchecked")
        PalettedContainer<Holder<Biome>> container =
                (PalettedContainer<Holder<Biome>>) (PalettedContainer) ((LevelChunkSectionAccessor) (Object) section).organellium$getBiomes();

        if (size == 1) {
            // Solo 1 bioma — usa SingleValuePalette (capacity 1, 0 bits).
            // Usamos la factory SINGLE_VALUE_PALETTE_FACTORY directamente.
            Data<Holder<Biome>> singleData = new Data<>(
                    new PalettedContainer.Configuration<>(Strategy.SINGLE_VALUE_PALETTE_FACTORY, 0),
                    new net.minecraft.util.ZeroBitStorage(64),
                    Strategy.SINGLE_VALUE_PALETTE_FACTORY.create(0, container.registry, container, List.of(biomes[0])));
            ((PalettedContainerDataAccessor<Holder<Biome>>) (Object) container).organellium$setData(singleData);
        } else {
            int bits = Mth.ceillog2(size);
            // Pre-creamos un array de tamaño 2^bits (paleta completa).
            Holder<Biome>[] downSizedBiomes = (Holder<Biome>[]) new Holder[1 << bits];
            System.arraycopy(biomes, 0, downSizedBiomes, 0, size);

            // Usamos la factory LINEAR_PALETTE_FACTORY directamente.
            Data<Holder<Biome>> arrayData = new Data<>(
                    new PalettedContainer.Configuration<>(Strategy.LINEAR_PALETTE_FACTORY, bits),
                    toStorage(storage, bits),
                    Strategy.LINEAR_PALETTE_FACTORY.create(bits, container.registry, container, List.of(downSizedBiomes).subList(0, size)));
            ((PalettedContainerDataAccessor<Holder<Biome>>) (Object) container).organellium$setData(arrayData);
        }
    }

    /**
     * Construye el BitStorage optimizado desde el byte[64] de indices.
     *
     * <p>Para 64 quartpos a `bits` bits cada uno, necesitamos {@code ceil(64*bits/64)} longs.
     * FastNoise usa una tabla sizes[1..6] = {1, 2, 4, 4, 6, 7} (ajustada para ceil division).
     */
    private static net.minecraft.util.BitStorage toStorage(byte[] data, int bits) {
        // Tabla: ceil(64*bits/64) = ceil(bits) — para bits=1: 1, bits=2: 2, bits=3: 4 (FastNoise).
        // Mojang usa SimpleBitStorage(int bits, int size) sin array — pero necesitamos pasar nuestro array.
        // Constructor (int bits, int size, @Nullable long[] data) sí acepta array.
        int longs = switch (bits) {
            case 1 -> 1;
            case 2 -> 2;
            case 3 -> 4;
            case 4 -> 4;
            case 5 -> 6;
            case 6 -> 7;
            default -> (64 * bits + 63) / 64;
        };
        long[] storageArr = new long[longs];

        // Pack bit-by-bit
        int idx = 0;
        for (int i = 0; i < bits; i++) {
            for (int j = 0; (j + bits) < 65; j += bits) {
                storageArr[i] |= ((long) data[idx++]) << j;
            }
        }
        int j = 0;
        while (idx < 64) {
            storageArr[bits] |= ((long) data[idx++]) << j;
            j += bits;
        }

        return new net.minecraft.util.SimpleBitStorage(bits, 64, storageArr);
    }
}
