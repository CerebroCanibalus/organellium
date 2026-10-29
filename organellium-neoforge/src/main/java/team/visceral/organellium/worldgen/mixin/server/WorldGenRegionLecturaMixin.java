// [DELTA] (2026-10-28) - Module: neoforge
//
// PRODUCTO DE RESOLUCION: el chunk, resuelto UNA vez por rafaga de lecturas.
//
// LO QUE FALLO ANTES (medido, G26): la primera version memoizaba ESTADOS de bloque. Acerto solo el
// **48,1 %** (5,2 M hits / 5,6 M fallos) y `FEATURES` subio 8,3 %. Conclusion: las ~800 posiciones que
// toca un arbol son casi todas DISTINTAS. Un memo de estados no sirve.
//
// LO QUE DICE EL DATO GLOBAL (censo G24, r16):
//     getBlockState = 10.848.250     getChunk = 17.010.549     (1,57 por lectura, 15.600 por chunk)
// Cada lectura vuelve a resolver el chunk entero: `getChessboardDistance` +
// `directDependencies().get(i)` + `getPersistedStatus().isOrAfter()`. Y un arbol lee en un vecindario
// de 5x5: **casi siempre es el mismo chunk que la lectura anterior**.
//
// ASI QUE EL MEMO ES DE PUNTEROS, no de datos:
//
//     clave = (chunkX, chunkZ) de la posicion
//     si clave == ultima  ->  usar el ChunkAccess ya resuelto
//     si no               ->  resolverlo (y si toca lanzar, lanza: semantica intacta)
//
// Un puntero de chunk NO caduca (el chunk vive lo que la region) y no hay nada que invalidar: es la
// diferencia con el memo de estados. Y el resultado es identico, byte a byte: la misma
// `ChunkAccess.getBlockState(pos)`, solo que sin volver a buscar el chunk.
//
// Kill switch: -Dorganellium.features.chunkmemo=true (default OFF). (^o^)
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.LecturaMemoStats;

@Mixin(WorldGenRegion.class)
public abstract class WorldGenRegionLecturaMixin {

    /** Se lee UNA vez; con la bandera apagada el JIT pliega todo y el coste es cero. (o_-) */
    @Unique
    private static final boolean organellium$ON = Boolean.getBoolean("organellium.features.chunkmemo");

    /** Ultimo chunk resuelto, por su clave. NO caduca: el chunk vive lo que la region. (mu_mu) */
    @Unique
    private long organellium$clave = Long.MIN_VALUE;

    @Unique
    private ChunkAccess organellium$chunk;

    @Inject(method = "getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("HEAD"), cancellable = true)
    private void organellium$leer(BlockPos pos, CallbackInfoReturnable<BlockState> cir) {
        if (!organellium$ON) {
            return;
        }
        int cx = SectionPos.blockToSectionCoord(pos.getX());
        int cz = SectionPos.blockToSectionCoord(pos.getZ());
        long clave = ChunkPos.asLong(cx, cz);
        ChunkAccess chunk;
        if (clave == this.organellium$clave && this.organellium$chunk != null) {
            chunk = this.organellium$chunk;
            LecturaMemoStats.acierto();
        } else {
            // Semantica INTACTA: si la region tiene que lanzar por este chunk, lanza aqui igual.
            chunk = ((WorldGenRegion) (Object) this).getChunk(cx, cz);
            this.organellium$chunk = chunk;
            this.organellium$clave = clave;
            LecturaMemoStats.fallo();
        }
        cir.setReturnValue(chunk.getBlockState(pos));
    }
}