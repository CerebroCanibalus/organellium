// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 1.2c
//
// ADR 0006 paso 1.2c — locks por area de escritura alrededor de CADA step.
//
// Mecanismo de C2ME (VanillaWorldGenerationDelegate.runTaskWithLockRadius):
// antes de ejecutar `chunkMap.applyStep(...)` se adquieren locks de los chunks
// que el step puede TOCAR: area (2*blockStateWriteRadius+1)^2. Adquisicion
// atomica (all-or-nothing). Release al completar el future.
//
// ESTO es lo que hace seguro paralelizar entre chunks: SURFACE/CARVERS/NOISE
// (radius 0) -> lock de 1 chunk -> paralelismo total; FEATURES (radius 1) ->
// 3x3 -> vecinos solapados serializan, lejanos paralelizan.

package team.visceral.organellium.impl.mixin.features.server;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import team.visceral.organellium.impl.server.EngineConfig;
import team.visceral.organellium.impl.server.scheduler.OrganelliumSchedulingOwner;
import team.visceral.organellium.impl.server.scheduler.VanillaStepAction;

import java.util.concurrent.CompletableFuture;

@Mixin(GenerationChunkHolder.class)
public abstract class MixinGenerationChunkHolderAreaLock {

    @WrapOperation(method = "applyStep",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/GeneratingChunkMap;applyStep(Lnet/minecraft/server/level/GenerationChunkHolder;Lnet/minecraft/world/level/chunk/status/ChunkStep;Lnet/minecraft/util/StaticCache2D;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<ChunkAccess> organellium$areaLock(
            GeneratingChunkMap map, GenerationChunkHolder holder, ChunkStep step,
            StaticCache2D<GenerationChunkHolder> region,
            Operation<CompletableFuture<ChunkAccess>> original) {
        if (!EngineConfig.motorEnabled() || !EngineConfig.ownScheduling()) {
            return original.call(map, holder, step, region);
        }
        int radius = Math.max(0, step.blockStateWriteRadius());
        long[] area = VanillaStepAction.area(holder.getPos(), radius);
        return OrganelliumSchedulingOwner.getInstance().areaLock()
                .submitFuture(area, () -> original.call(map, holder, step, region));
    }
}
