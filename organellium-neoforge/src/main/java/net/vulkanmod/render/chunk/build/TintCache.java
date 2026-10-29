// [DELTA] (2026-10-28): H7 (biomas por paleta, no por level.getBiome) y ARREGLO de un bug de
// instancia compartida entre las 16 capas de Y. (-_-)
package net.vulkanmod.render.chunk.build;

import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.build.biome.BoxBlur;

import java.util.function.BiFunction;

public class TintCache {
    private static final int SECTION_WIDTH = 16;

    // [DELTA] (2026-10-28) H7: los tres resolvers de bioma, como indices, para no comparar
    // referencias en cada lectura y para poder marcar por capa CUALES se calcularon. (o_o)
    private static final int GRASS = 0;
    private static final int FOLIAGE = 1;
    private static final int WATER = 2;
    private static final int RESOLVERS = 3;

    private final Layer[] layers = new Layer[SECTION_WIDTH];

    // [DELTA] (2026-10-28) H7: paletas de las 3x3 columnas. Puede ser null (camino viejo).
    private SectionBiomes biomes;

    private int blendRadius, totalWidth;
    private int secY;
    private int minX, minZ;
    private int maxX, maxZ;

    private int dataSize;
    private int[] temp;

    public TintCache() {
        // [DELTA] (2026-10-28) BUG ARREGLADO: esto era `Arrays.fill(layers, new Layer())`, o sea
        // DIECISEIS referencias a UNA sola instancia. Consecuencia: al calcular la capa y=0 la capa
        // quedaba marcada como buena y las otras quince servian el color de la capa 0. Invisible en
        // el overworld (el bioma no cambia en vertical dentro de una seccion); visible con biomas
        // 3D, donde el tinte de arriba y de abajo de la misma seccion sale igual. (x_x)
        for (int i = 0; i < this.layers.length; i++) {
            this.layers[i] = new Layer();
        }
    }

    public void init(int blendRadius, int secX, int secY, int secZ, SectionBiomes biomes) {
        // [DELTA] (2026-10-28) El radio entra por PARAMETRO (lo lee RenderRegion de la opcion del
        // jugador). Antes se volvia a preguntar aqui y el ancho salia de uno mientras los bordes
        // salian del otro: dos lecturas de la misma opcion en el mismo camino. (u_u)
        this.blendRadius = blendRadius;
        this.totalWidth = (blendRadius * 2) + 16;
        this.biomes = biomes;

        this.secY = secY;

        minX = (secX << 4) - blendRadius;
        minZ = (secZ << 4) - blendRadius;
        maxX = (secX << 4) + 16 + blendRadius;
        maxZ = (secZ << 4) + 16 + blendRadius;

        int size = totalWidth * totalWidth;

        if(size != dataSize) {
            this.dataSize = size;
            for (Layer layer : layers) {
                layer.allocate(size);
            }
            temp = new int[size];
        } else {
            for (Layer layer : layers) {
                layer.invalidate();
            }
        }
    }

    public int getColor(BlockPos blockPos, ColorResolver colorResolver) {
        int kind = kindOf(colorResolver);

        if (kind < 0) {
            return getColorUncached(blockPos, colorResolver);
        }

        int relY = blockPos.getY() & 15;
        Layer layer = layers[relY];

        // [DELTA] (2026-10-28) H7: se calcula SOLO el resolver que se pide. Antes un solo pase
        // llenaba grass+foliage+water aunque el mesher usara uno; en un bosque (grass+foliage) se
        // pasa de tres arrays a dos, y en una llanura de uno solo. (^-^)
        if (!layer.isComputed(kind))
            calculateLayer(relY, kind);

        int relX = blockPos.getX() & 15;
        int relZ = blockPos.getZ() & 15;
        int idx = totalWidth * (relZ + blendRadius) + (relX + blendRadius);
        return layer.values(kind)[idx];
    }

    private int getColorUncached(BlockPos blockPos, ColorResolver colorResolver) {
        Level level = WorldRenderer.getLevel();
        int radius = this.blendRadius;

        if (radius <= 0) {
            return colorResolver.getColor(level.getBiome(blockPos).value(), blockPos.getX(), blockPos.getZ());
        }

        int total = (radius * 2 + 1) * (radius * 2 + 1);
        int r = 0, g = 0, b = 0;
        int y = blockPos.getY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                pos.set(blockPos.getX() + dx, y, blockPos.getZ() + dz);
                int color = colorResolver.getColor(level.getBiome(pos).value(), pos.getX(), pos.getZ());
                r += (color >> 16) & 0xFF;
                g += (color >> 8) & 0xFF;
                b += color & 0xFF;
            }
        }

        return ((r / total) << 16) | ((g / total) << 8) | (b / total);
    }

    /** Calcula UNA capa de Y para UN resolver. (o_O) */
    private void calculateLayer(int y, int kind) {
        Layer layer = layers[y];

        int absY = (secY << 4) + y;

        Biome reference = biomeAt(minX, absY, minZ);
        boolean mixed = false;

        int[] values = layer.values(kind);

        for (int absZ = minZ; absZ < maxZ ; absZ++) {
            for (int absX = minX; absX < maxX ; absX++) {
                Biome biome = biomeAt(absX, absY, absZ);

                if (biome != reference)
                    mixed = true;

                final int idx = (absX - minX) + (absZ - minZ) * totalWidth;
                values[idx] = colorOf(biome, kind, absX, absZ);
            }
        }

        if(mixed && blendRadius > 0) {
            BoxBlur.blur(values, temp, SECTION_WIDTH, blendRadius);
        }

        layer.markComputed(kind);
    }

    // [DELTA] (2026-10-28) H7: la lectura cara (level.getBiome) queda SOLO para el caso en que no
    // haya paletas (TintCache sin init o usado desde otro sitio), no en el camino del mesher. (o_o)
    private Biome biomeAt(int x, int y, int z) {
        if (this.biomes != null)
            return this.biomes.get(x, y, z).value();

        return WorldRenderer.getLevel().getBiome(new BlockPos(x, y, z)).value();
    }

    private static int colorOf(Biome biome, int kind, int x, int z) {
        return switch (kind) {
            case GRASS -> biome.getGrassColor(x, z);
            case FOLIAGE -> biome.getFoliageColor();
            default -> biome.getWaterColor();
        };
    }

    private static int kindOf(ColorResolver resolver) {
        if (resolver == BiomeColors.GRASS_COLOR_RESOLVER)
            return GRASS;

        if (resolver == BiomeColors.FOLIAGE_COLOR_RESOLVER)
            return FOLIAGE;

        if (resolver == BiomeColors.WATER_COLOR_RESOLVER)
            return WATER;

        return -1;
    }

    static class Layer {
        private int computedMask;
        private final int[][] values = new int[RESOLVERS][];

        void allocate(int size) {
            for (int i = 0; i < RESOLVERS; i++) {
                this.values[i] = new int[size];
            }

            invalidate();
        }

        void invalidate() {
            this.computedMask = 0;
        }

        boolean isComputed(int kind) {
            return (this.computedMask & (1 << kind)) != 0;
        }

        void markComputed(int kind) {
            this.computedMask |= 1 << kind;
        }

        public int[] values(int kind) {
            return this.values[kind];
        }
    }
}