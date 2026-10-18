// [DELTA] Organellium (2026-10-18) - Module: worldgen/surface
//
// CACHE DE CELDAS CUARTALES UNIFORMES PARA EL BIOME GETTER DEL SURFACE.
// ORIGEN: FastChunkGen (Misanthropy) `opts/worldgen/vanilla/common/UniformCellBiomes.java`, MIT.
//
// POR QUE EXISTE (y por que el chequeo es EXACTAMENTE el correcto):
// `BiomeManager.getBiome(pos)` en 1.21.1 NO es un lookup cuartal seco. Recorre las 8 celdas
// cuartales que rodean al bloque, calcula una distancia "fiddled" para cada una y devuelve el bioma
// de la GANADORA:
//
//     for (int l1 = 0; l1 < 8; l1++) { ... getFiddledDistance(biomeZoomSeed, i2, j2, k2, d4, d5, d6) ... }
//     return this.noiseBiomeSource.getNoiseBiome(l2, i3, j3);
//
// => El bioma VARIA dentro de una misma celda cuartal (bloques distintos eligen ganadoras distintas).
// Pero las 8 candidatas son SIEMPRE las mismas 8. Si esas 8 devuelven el MISMO bioma, gane quien gane
// el resultado es identico => se puede responder sin recorrer nada. Ese es el atajo, y es CONSERVADOR:
// si alguna difiere, se delega al getter original y el resultado es el de vanilla. Bit-exacto. (^o^)
//
// POR QUE USA LA FUENTE CRUDA Y NO EL GETTER (error que cometi al disenar esto):
// sondear el getter en 8 posiciones NO sirve: su respuesta depende de la posicion (la distancia
// fiddled), asi que no permite leer "la celda (qx,qy,qz)". Hay que llamar a la fuente directo, y por
// eso el AT expone `BiomeManager.noiseBiomeSource`.
//
// CACHE: 64 slots, indice derivado de los bits bajos de la celda, validado por la clave completa
// (`BlockPos.asLong(qx,qy,qz)`) => una colision solo cuesta un recalculo, nunca un resultado erroneo.
//
// Flag: `organellium.surface.uniformBiome` (default FALSE hasta medir).
package team.visceral.organellium.worldgen.surface;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;

import java.util.function.Function;

public final class UniformCellBiomes implements Function<BlockPos, Holder<Biome>> {

    /** Centinela: la celda (y sus 7 vecinas) NO son uniformes => hay que preguntarle a vanilla. */
    private static final Object MIXED = new Object();

    private final BiomeManager.NoiseBiomeSource source;
    private final Function<BlockPos, Holder<Biome>> fallback;
    private final long[] keys = new long[64];
    private final Object[] values = new Object[64];

    public UniformCellBiomes(BiomeManager.NoiseBiomeSource source,
                             Function<BlockPos, Holder<Biome>> fallback) {
        this.source = source;
        this.fallback = fallback;
    }

    @SuppressWarnings("unchecked")
    @Override
    public Holder<Biome> apply(BlockPos pos) {
        // MISMO transform que `BiomeManager.getBiome` (extract, lineas 31-37): `(coord - 2) >> 2`.
        final int qx = (pos.getX() - 2) >> 2;
        final int qy = (pos.getY() - 2) >> 2;
        final int qz = (pos.getZ() - 2) >> 2;
        final long key = BlockPos.asLong(qx, qy, qz);
        final int slot = (qx & 3) | (qz & 3) << 2 | (qy & 3) << 4;
        Object value = this.values[slot];
        if (value == null || this.keys[slot] != key) {
            value = this.uniformBiome(qx, qy, qz);
            this.keys[slot] = key;
            this.values[slot] = value;
        }
        return value != MIXED ? (Holder<Biome>) value : this.fallback.apply(pos);
    }

    /**
     * Las 8 celdas que `getBiome` considera: la propia y sus 7 vecinas en +1. Es la MISMA enumeracion
     * que vanilla (bits 4/2/1 del indice), no una aproximacion.
     */
    private Object uniformBiome(int qx, int qy, int qz) {
        final Holder<Biome> first = this.source.getNoiseBiome(qx, qy, qz);
        for (int corner = 1; corner < 8; corner++) {
            if (this.source.getNoiseBiome(qx + (corner >> 2 & 1), qy + (corner >> 1 & 1), qz + (corner & 1))
                    != first) {
                return MIXED;
            }
        }
        return first;
    }
}
