// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: worldgen/mixin/worldgen_threading
//
// E3 - MIXIN DE `generateStructureReferences`.
//
// GATE: la bandera se lee DENTRO del cuerpo (`organellium.estructuras.gpu.refs`). Con la
// bandera apagada el handler sale en la primera linea y devuelve el control a vanilla
// SIN cancelar: el camino OFF es el codigo original, linea por linea. Se gatea en el
// cuerpo y no en `MixinPlugin` a proposito: ese fichero es territorio del coordinador y
// ademas asi el OFF se puede comprobar en una sola corrida sin recompilar.
//
// El descriptor va COMPLETO (nombre + firma) y como LITERAL en la anotacion: un
// `method = "generateStructureReferences"` a secas es ambiguo con sobrecargas y el mixin
// no aplica (ya paso en este repo). Y nada de campos estaticos: un `private static final
// String` en un mixin sin `@Unique` es FATAL al boot (landmine 18). (x_x)
package team.visceral.organellium.worldgen.mixin.worldgen_threading;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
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
public abstract class MixinEstructurasReferences {

    /**
     * Intento desde el indice. Si el halo esta completo en el indice, las referencias se
     * escriben aqui y NO se construye `WorldGenRegion`: ese es todo el ahorro. (mu_mu)
     */
    @Inject(method = "generateStructureReferences(Lnet/minecraft/world/level/chunk/status/WorldGenContext;"
            + "Lnet/minecraft/world/level/chunk/status/ChunkStep;"
            + "Lnet/minecraft/util/StaticCache2D;"
            + "Lnet/minecraft/world/level/chunk/ChunkAccess;)"
            + "Ljava/util/concurrent/CompletableFuture;",
            at = @At("HEAD"), cancellable = true)
    private static void organellium$refsDesdeIndice(WorldGenContext contexto, ChunkStep paso,
                                                    StaticCache2D<GenerationChunkHolder> cache,
                                                    ChunkAccess chunk,
                                                    CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        EstructurasRefs.marcar();
        ServerLevel nivel = contexto.level();
        if (EstructurasRefs.intentar(nivel, chunk)) {
            EstructurasRefs.cerrar(true);
            cir.setReturnValue(CompletableFuture.completedFuture(chunk));
        }
    }

    /** Solo mide el camino vanilla (la espera que queda). No cambia nada. (o_-) */
    @Inject(method = "generateStructureReferences(Lnet/minecraft/world/level/chunk/status/WorldGenContext;"
            + "Lnet/minecraft/world/level/chunk/status/ChunkStep;"
            + "Lnet/minecraft/util/StaticCache2D;"
            + "Lnet/minecraft/world/level/chunk/ChunkAccess;)"
            + "Ljava/util/concurrent/CompletableFuture;",
            at = @At("RETURN"))
    private static void organellium$cerrarSonda(WorldGenContext contexto, ChunkStep paso,
                                                StaticCache2D<GenerationChunkHolder> cache,
                                                ChunkAccess chunk,
                                                CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        EstructurasRefs.cerrar(false);
    }
}