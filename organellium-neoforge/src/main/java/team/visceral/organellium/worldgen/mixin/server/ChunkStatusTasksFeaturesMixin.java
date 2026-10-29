// [DELTA] (2026-10-28) - Module: neoforge
//
// C: CIERRE DEL LOTE. El paso `FEATURES` de un chunk es la ventana natural para juntar sus arboles y
// hacer UN despacho en vez de N.
//
// Se engancha `generateFeatures` (el paso entero, no `applyBiomeDecoration`) porque es el que abre y
// cierra la ventana del chunk: a su RETURN la region sigue viva, asi que aplicar los bloques aqui es
// seguro. El lote se ABRE de forma perezosa en el primer arbol (ahi si tenemos la region a mano).
//
// Kill switch: -Dorganellium.arboles.gpu=true (default OFF: el mixin igual se aplica, pero sale en la
// primera linea sin tocar nada). (o_-)
package team.visceral.organellium.worldgen.mixin.server;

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
import team.visceral.organellium.worldgen.features.ArbolesConector;

@Mixin(ChunkStatusTasks.class)
public abstract class ChunkStatusTasksFeaturesMixin {

    @Inject(method = "generateFeatures(Lnet/minecraft/world/level/chunk/status/WorldGenContext;"
            + "Lnet/minecraft/world/level/chunk/status/ChunkStep;"
            + "Lnet/minecraft/util/StaticCache2D;"
            + "Lnet/minecraft/world/level/chunk/ChunkAccess;)"
            + "Ljava/util/concurrent/CompletableFuture;",
            at = @At("RETURN"))
    private static void organellium$cerrarLote(WorldGenContext contexto, ChunkStep paso,
                                               StaticCache2D<GenerationChunkHolder> cache,
                                               ChunkAccess chunk,
                                               CallbackInfoReturnable<java.util.concurrent.CompletableFuture<ChunkAccess>> cir) {
        // UN despacho con todos los arboles de este chunk, y se aplican. Si no habia lote, no hace nada.
        ArbolesConector.cerrar();
    }
}