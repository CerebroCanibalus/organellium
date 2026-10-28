// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: worldgen/mixin/worldgen_threading
//
// E3 - ALIMENTADOR DEL INDICE. Anota el resultado de `STRUCTURE_STARTS` en cuanto el paso
// termina, para que `STRUCTURE_REFERENCES` del vecindario pueda leerlo sin tocar el
// cache de vecinos.
//
// Se enganchan DOS pasos, y por un motivo concreto:
//   - `generateStructureStarts`: el chunk se genera (camino normal y pregen).
//   - `loadStructureStarts`:    el chunk viene de DISCO y sus starts ya estan en el NBT.
// Sin el segundo, un mundo ya generado daria halo incompleto para siempre y E3 nunca
// entraria (fallback silencioso a CPU: no rompe, pero no ahorra nada). (o_-)
//
// GATE en el cuerpo (`organellium.estructuras.gpu.refs`). Apagado = no se llama a nada:
// cero overhead y comportamiento vanilla identico. (^o^)
package team.visceral.organellium.worldgen.mixin.worldgen_threading;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.estructuras.EstructurasRefs;

import java.util.concurrent.CompletableFuture;

@Mixin(ChunkStatusTasks.class)
public abstract class MixinEstructurasStarts {

    @Inject(method = "generateStructureStarts(Lnet/minecraft/world/level/chunk/status/WorldGenContext;"
            + "Lnet/minecraft/world/level/chunk/status/ChunkStep;"
            + "Lnet/minecraft/util/StaticCache2D;"
            + "Lnet/minecraft/world/level/chunk/ChunkAccess;)"
            + "Ljava/util/concurrent/CompletableFuture;",
            at = @At("TAIL"))
    private static void organellium$anotarGenerados(WorldGenContext contexto, ChunkStep paso,
                                                    StaticCache2D<GenerationChunkHolder> cache,
                                                    ChunkAccess chunk,
                                                    CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        EstructurasRefs.anotar(contexto.level(), chunk);
    }

    @Inject(method = "loadStructureStarts(Lnet/minecraft/world/level/chunk/status/WorldGenContext;"
            + "Lnet/minecraft/world/level/chunk/status/ChunkStep;"
            + "Lnet/minecraft/util/StaticCache2D;"
            + "Lnet/minecraft/world/level/chunk/ChunkAccess;)"
            + "Ljava/util/concurrent/CompletableFuture;",
            at = @At("TAIL"))
    private static void organellium$anotarCargados(WorldGenContext contexto, ChunkStep paso,
                                                   StaticCache2D<GenerationChunkHolder> cache,
                                                   ChunkAccess chunk,
                                                   CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        EstructurasRefs.anotar(contexto.level(), chunk);
    }
}