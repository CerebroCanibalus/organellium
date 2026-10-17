// [DELTA] ORACULO (2026-10-17) - Module: neoforge
//
// Registra la IDENTIDAD de cada future de capa: QUE holder y QUE status lo produjo.
// Es lo que permite NOMBRAR a que espera una tarea parkada -- el "LIMITE 2" de
// docs/plans/oraculo-libro-mayor.md, que con este mixin queda RESUELTO.
//
// Por que en ESTE paquete: el gating de mixins es POR PAQUETE/DOMINIO. `worldgen.mixin.server`
// ya hospeda los otros hooks de ORACULO (ChunkGenerationTaskMixin) -> mismo gating, y NO hay
// que tocar ninguna config de mixins (el paquete ya matchea regla; ver scripts/mixin_gating_check.py).
//
// Por que en applyStep y no en getOrCreateFuture: los futures que una tarea puede llegar a
// esperar pueden salir de DOS caminos -- el paso corrio (applyStep -> step.apply) o el bump lo
// tenia otro (applyStep -> getOrCreateFuture). `applyStep` es el punto comun de los dos.
//
// SOLO observa: el flag organellium.oracle.enabled gatea el uso (ChunkOracle.registerFuture).

package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.ChunkOracle;

import java.util.concurrent.CompletableFuture;

@Mixin(GenerationChunkHolder.class)
public abstract class MixinGenerationChunkHolderOracle {

    /**
     * RETURN de {@code applyStep}: el future devuelto es el que el llamador ({@code scheduleLayer})
     * va a esperar si la capa no completa. Corre en el hilo que sirve la tarea (worldgen mailbox).
     */
    @Inject(method = "applyStep", at = @At("RETURN"))
    private void organellium$oracleRegisterFuture(
            ChunkStep step,
            GeneratingChunkMap chunkMap,
            StaticCache2D<GenerationChunkHolder> cache,
            CallbackInfoReturnable<CompletableFuture<ChunkResult<ChunkAccess>>> cir) {
        GenerationChunkHolder self = (GenerationChunkHolder) (Object) this;
        ChunkOracle.registerFuture(cir.getReturnValue(), self.getPos().toLong(),
                step.targetStatus().getIndex());
    }
}
