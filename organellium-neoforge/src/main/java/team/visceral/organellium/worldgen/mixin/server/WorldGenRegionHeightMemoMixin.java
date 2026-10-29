// [DELTA] (2026-10-28) - Module: neoforge
//
// MISION #3: memo de altura por COLUMNA en WorldGenRegion.
//
// MEDIDO (promo_aisla_ring0, JFR por pila completa): las features hacen
// `OreFeature.doPlace -> WorldGenRegion.getHeight -> getChunk` y eso suma
// **10.893.711 llamadas a getChunk para 252 chunks** (43.000 por chunk). Cada llamada resuelve
// el chunk del vecindario y lee su heightmap; el heightmap de una columna no cambia salvo que
// se escriba en ESA columna.
//
// CONTRATO DE CORRECCION: se invalida la columna exacta al escribir (`setBlock`), asi que
// ninguna lectura puede ver una altura vieja. No hay heuristica ni ventana temporal. (mu_mu)
//
// OJO CON EL DESCRIPTOR: `WorldGenRegion` tiene DOS `getHeight` (con Heightmap.Types y sin
// argumentos). Un `method = "getHeight"` a secas es ambiguo y el mixin no aplica; por eso va
// el descriptor completo. (x_x)
//
// Kill switch: -Dorganellium.features.heightmemo=false (default OFF).
package team.visceral.organellium.worldgen.mixin.server;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.HeightMemoStats;

@Mixin(WorldGenRegion.class)
public abstract class WorldGenRegionHeightMemoMixin {

    /** Descriptor explicito: hay dos `getHeight` en el target. (o_-) */
    @Unique
    private static final String organellium$GET_HEIGHT =
            "getHeight(Lnet/minecraft/world/level/levelgen/Heightmap$Types;II)I";

    /** Se lee UNA vez; con la bandera apagada el JIT pliega todo y el coste es cero. (o_-) */
    @Unique
    private static final boolean organellium$MEMO =
            Boolean.getBoolean("organellium.features.heightmemo");

    /** Tope de seguridad: una region vive un paso de chunk; si se desborda, se tira y sigue. */
    @Unique
    private static final int organellium$TOPE = 8192;

    @Unique
    private final Long2IntOpenHashMap organellium$alturas = new Long2IntOpenHashMap(512);

    /**
     * Clave (x, z, tipo) sin colisiones: x ocupa los bits 36+, z los bits 4..35 (32 bits crudos,
     * negativos incluidos) y el tipo los 4 bajos. (^_^)
     */
    @Unique
    private static long organellium$clave(int x, int z, int tipo) {
        return ((long) x << 36) | ((z & 0xFFFFFFFFL) << 4) | (tipo & 0xF);
    }

    @Inject(method = "getHeight(Lnet/minecraft/world/level/levelgen/Heightmap$Types;II)I",
            at = @At("HEAD"), cancellable = true)
    private void organellium$leerAltura(Heightmap.Types tipo, int x, int z,
                                        CallbackInfoReturnable<Integer> cir) {
        if (!organellium$MEMO) {
            return;
        }
        long k = organellium$clave(x, z, tipo.ordinal());
        if (organellium$alturas.containsKey(k)) {
            HeightMemoStats.HITS.incrementAndGet();
            cir.setReturnValue(organellium$alturas.get(k));
            return;
        }
        // [DELTA] (2026-10-28) PRODUCTO DE ALTURA: si el memo de columna falla, se prueba el array de
        // 256 del CHUNK. El primero que toca una columna paga 256 lecturas de golpe y las otras 255
        // pasan a ser una lectura de array. Es lo que convierte los 446.792 fallos en ~1 por chunk.
        if (!team.visceral.organellium.worldgen.features.AlturaProducto.ON) {
            return;
        }
        try {
            int cx = net.minecraft.core.SectionPos.blockToSectionCoord(x);
            int cz = net.minecraft.core.SectionPos.blockToSectionCoord(z);
            var chunk = ((WorldGenRegion) (Object) this).getChunk(cx, cz);
            int v = team.visceral.organellium.worldgen.features.AlturaProducto.altura(chunk, x, z, tipo);
            if (v != Integer.MIN_VALUE) {
                HeightMemoStats.HITS.incrementAndGet();
                cir.setReturnValue(v);
            }
        } catch (Throwable ignorado) {
            // fuera de la region o sin heightmap: que decida vanilla
        }
    }

    @Inject(method = "getHeight(Lnet/minecraft/world/level/levelgen/Heightmap$Types;II)I",
            at = @At("RETURN"))
    private void organellium$guardarAltura(Heightmap.Types tipo, int x, int z,
                                           CallbackInfoReturnable<Integer> cir) {
        if (!organellium$MEMO) {
            return;
        }
        Integer valor = cir.getReturnValue();
        if (valor == null) {
            return;
        }
        HeightMemoStats.MISSES.incrementAndGet();
        if (organellium$alturas.size() > organellium$TOPE) {
            organellium$alturas.clear();
            HeightMemoStats.LIMPIEZAS.incrementAndGet();
        }
        organellium$alturas.put(organellium$clave(x, z, tipo.ordinal()), (int) valor);
    }

    /**
     * Al escribir, la columna afectada deja de estar cacheada (para TODOS los tipos) y el ARRAY del
     * chunk se tira entero.
     *
     * <p>OJO: el `return` temprano por `alturas.isEmpty()` solo puede aplicar al memo de columna. El
     * producto se invalida SIEMPRE, aunque el memo este vacio: si no, una escritura dejaria el array
     * del chunk con alturas viejas y el terreno saldria con un desfase silencioso. (x_x)</p>
     */
    @Inject(method = "setBlock", at = @At("HEAD"))
    private void organellium$invalidarColumna(BlockPos pos, BlockState estado, int banderas,
                                              int recursion, CallbackInfoReturnable<Boolean> cir) {
        // 1) El producto, SIEMPRE.
        if (team.visceral.organellium.worldgen.features.AlturaProducto.ON) {
            team.visceral.organellium.worldgen.features.AlturaProducto.invalidar(
                    new net.minecraft.world.level.ChunkPos(pos));
        }
        // 2) El memo de columna, si lo hay.
        if (!organellium$MEMO || organellium$alturas.isEmpty()) {
            return;
        }
        Heightmap.Types[] tipos = Heightmap.Types.values();
        int x = pos.getX();
        int z = pos.getZ();
        for (int i = 0; i < tipos.length; i++) {
            organellium$alturas.remove(organellium$clave(x, z, i));
        }
        HeightMemoStats.INVALIDACIONES.incrementAndGet();
    }
}