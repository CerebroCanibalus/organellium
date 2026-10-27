// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.corazon.OrganelliumCoralEnganche;

import java.util.concurrent.CompletableFuture;

/**
 * [DELTA] EL PRE-AVISO (el coral un estadio antes).
 *
 * <p>Inyecta al INICIO de `ChunkStatusTasks.generateBiomes` (el estadio BIOMES, el anterior
 * a NOISE en el pipeline del chunk): avisa al latido de que la celda de este chunk va a
 * hacer falta, para que el cuadro este hecho cuando `fillFromNoise` pregunte. Solo PIDE
 * (idempotente); no produce, no espera, no toca el chunk ni el return. Con el coral
 * apagado o sin motor declarado es un no-op (ver `avisar`).
 */
@Mixin(ChunkStatusTasks.class)
public abstract class CoralPreavisoMixin {

    @Inject(method = "generateBiomes", at = @At("HEAD"))
    private static void organellium$preavisoBiomas(WorldGenContext contexto, ChunkStep paso,
                                                  StaticCache2D<GenerationChunkHolder> cache,
                                                  ChunkAccess chunk,
                                                  CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        try {
            ServerLevel nivel = contexto.level();
            if (nivel != null && chunk != null) {
                OrganelliumCoralEnganche.avisar(nivel, chunk.getPos().x, chunk.getPos().z);
            }
        } catch (Throwable t) {
            OrganelliumCoralEnganche.fallo(t);
        }
    }
}
