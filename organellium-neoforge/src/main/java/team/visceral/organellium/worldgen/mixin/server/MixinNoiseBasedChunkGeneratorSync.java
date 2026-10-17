// [DELTA] FASE W v4 - paso 1 de "etapas puras SINCRONAS" (2026-10-17) - Module: neoforge
//
// Hace que `createBiomes` complete INLINE en vez de despacharse a `Util.backgroundExecutor()`.
//
// POR QUE (mecanismo medido, no supuesto): el ranking de ORACULO por TIEMPO de espera es
// `NOISE` (860ms) y `BIOMES` (722-892ms) -- y esas son EXACTAMENTE las dos etapas que
// `NoiseBasedChunkGenerator` implementa con `CompletableFuture.supplyAsync(...,
// Util.backgroundExecutor())`. Las síncronas (SS, SR, CARVERS, SURFACE) NO aparecen en el ranking.
//
// El park no lo causa el TRABAJO (BIOMES ~0.05ms): lo causa el VIAJE. `GenerationChunkHolder.applyStep`
// corre el paso INLINE, pero si el paso devuelve un future PENDIENTE el llamador se parkea, y volver
// cuesta: completar en el worker -> re-encolar -> cola del sorter -> turno. **Sincronizar el paso
// elimina el viaje.**
//
// TRADE DECLARADO: el trabajo pasa al hilo que llama (serializa lo que estaba paralelizado).
// Con BIOMES ~0.05ms el trade es enorme a favor; hay que MEDIRLO (CON-TRABAJO y tasa) y evaluarlo
// CON el motor puesto (regla de medicion de AGENTS.md).
//
// Default OFF: -Dorganellium.syncbiomes.enabled=true

package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

@Mixin(NoiseBasedChunkGenerator.class)
public abstract class MixinNoiseBasedChunkGeneratorSync {

    /** Se lee UNA vez: el JIT lo pliega -> costo cero cuando esta apagado. */
    private static final boolean ENABLED = Boolean.getBoolean("organellium.syncbiomes.enabled");

    /**
     * El trabajo real de BIOMES (resolver los biomas por celda). `createBiomes` solo lo envuelve en
     * un `supplyAsync` -> sombrearlo permite correrlo en el hilo que llama y devolver un future YA
     * completado.
     */
    @Shadow
    private void doCreateBiomes(Blender blender, RandomState randomState, StructureManager structureManager,
                                ChunkAccess chunk) {
        throw new AssertionError();
    }

    @Inject(method = "createBiomes", at = @At("HEAD"), cancellable = true)
    private void organellium$syncBiomes(RandomState randomState, Blender blender,
                                        StructureManager structureManager, ChunkAccess chunk,
                                        CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        if (!ENABLED) {
            return;
        }
        // Inline: se hace el trabajo aca y se devuelve un future COMPLETADO -> el llamador NO se parkea
        // y la capa completa dentro de su mismo turno (el SPIN de runUntilWait avanza sin soltar el hilo).
        this.doCreateBiomes(blender, randomState, structureManager, chunk);
        cir.setReturnValue(CompletableFuture.completedFuture(chunk));
    }
}
