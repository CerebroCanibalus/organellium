// [DELTA] (2026-10-28) ADR-0021 v2, CAPA PARALELA: claim por capa + despacho de las posiciones.
//
// POR QUE (ley L16): el lote de la GPU no se compra con mas hilos (32 hilos => loteMedio 1,42,
// -8,1 %). La concurrencia efectiva es `hilos x fraccion de tiempo en la fase`; para tener 8-16
// unidades de CARVERS a la vez hay que paralelizar DENTRO de la capa: sus (2r+1)^2 posiciones son
// independientes cuando el step escribe solo su propio chunk (`blockStateWriteRadius <= 0`).
//
// SEGURIDAD:
//  - Solo se paraleliza si `blockStateWriteRadius <= 0`. FEATURES (r=1) escribe en los 8 vecinos y
//    se queda SECUENCIAL, ademas de con su claim (PalettedContainer aborta si dos hilos lo tocan).
//  - El claim por capa (PastorBomba.entrarCapa) sigue envolviendo todo.
//  - Los futuros se recogen por INDICE del miembro => orden determinista en `scheduledLayer`.
//  - `waitForScheduledLayer` sigue siendo la barrera: no cambia nada del ciclo de capas.
//  - OFF = vanilla EXACTO (mismo bucle, mismos checks, mismo orden).
//
// @Overwrite (no @Inject) a proposito: hay que reemplazar el bucle, no envolverlo. `conformVisibility`
// del json permite sobrescribir un metodo privado. (o_o)
package team.visceral.organellium.worldgen.mixin.server;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import team.visceral.organellium.worldgen.pastor.PastorBomba;

@Mixin(ChunkGenerationTask.class)
public abstract class ChunkGenerationTaskCamadaMixin {

    @Shadow
    @Final
    private GeneratingChunkMap chunkMap;

    @Shadow
    @Final
    private ChunkPos pos;

    @Shadow
    @Final
    private StaticCache2D<GenerationChunkHolder> cache;

    @Shadow
    @Final
    private List<CompletableFuture<ChunkResult<ChunkAccess>>> scheduledLayer;

    @Shadow
    private boolean markedForCancellation;

    @Shadow
    private int getRadiusForLayer(ChunkStatus status, boolean needsGeneration) {
        throw new AssertionError();
    }

    /**
     * @author Organellium
     * @reason ADR-0021 v2: claim por capa + despacho paralelo de las posiciones con radio de
     * escritura 0 (ley L16). Con la bandera apagada reproduce vanilla exacto, paso por paso.
     */
    @Overwrite
    private void scheduleLayer(ChunkStatus status, boolean needsGeneration) {
        PastorBomba.entrarCapa((ChunkGenerationTask) (Object) this, status);
        try {
            int radio = this.getRadiusForLayer(status, needsGeneration);
            if (!PastorBomba.capaParaleliza(status)) {
                this.organellium$secuencial(status, needsGeneration, radio);
                return;
            }
            // --- PARALELO: solo si el step no escribe en vecinos ---
            ChunkPyramid piramide = ChunkPyramid.GENERATION_PYRAMID;
            int escritura = piramide.getStepTo(status).blockStateWriteRadius();
            if (escritura > 0) {
                // FEATURES y cualquier step con radio de escritura > 0: secuencial (y con claim).
                this.organellium$secuencial(status, needsGeneration, radio);
                return;
            }
            List<GenerationChunkHolder> miembros = new ArrayList<>((2 * radio + 1) * (2 * radio + 1));
            for (int dx = -radio; dx <= radio; dx++) {
                for (int dz = -radio; dz <= radio; dz++) {
                    GenerationChunkHolder h = this.cache.get(this.pos.x + dx, this.pos.z + dz);
                    if (h != null) {
                        miembros.add(h);
                    }
                }
            }
            PastorBomba.ResultadoCapa resultado = PastorBomba.enCapa(miembros, h -> {
                        ChunkStatus persistido = h.getPersistedStatus();
                        boolean genera = persistido != null && status.isAfter(persistido);
                        ChunkPyramid pir = genera ? ChunkPyramid.GENERATION_PYRAMID
                                : ChunkPyramid.LOADING_PYRAMID;
                        if (genera && !needsGeneration) {
                            throw new IllegalStateException(
                                    "Can't load chunk, but didn't expect to need to generate");
                        }
                        return h.applyStep(pir.getStepTo(status), this.chunkMap, this.cache);
                    });
            if (resultado.fallo()) {
                ((ChunkGenerationTask) (Object) this).markForCancellation();
                return;
            }
            this.scheduledLayer.addAll(resultado.pendientes());
        } finally {
            PastorBomba.salirCapa();
        }
    }

    /** Bucle de vanilla, identico (OFF y steps con escritura a vecinos). (mu_mu) */
    @Unique
    private void organellium$secuencial(ChunkStatus status, boolean needsGeneration, int radio) {
        for (int dx = -radio; dx <= radio; dx++) {
            for (int dz = -radio; dz <= radio; dz++) {
                GenerationChunkHolder h = this.cache.get(this.pos.x + dx, this.pos.z + dz);
                if (this.markedForCancellation || !this.organellium$programar(status, needsGeneration, h)) {
                    return;
                }
            }
        }
    }

    /** ChunkGenerationTask.scheduleChunkInLayer, copiado literal del extract. (o_-) */
    @Unique
    private boolean organellium$programar(ChunkStatus status, boolean needsGeneration,
                                          GenerationChunkHolder holder) {
        ChunkStatus persistido = holder.getPersistedStatus();
        boolean genera = persistido != null && status.isAfter(persistido);
        ChunkPyramid pir = genera ? ChunkPyramid.GENERATION_PYRAMID : ChunkPyramid.LOADING_PYRAMID;
        if (genera && !needsGeneration) {
            throw new IllegalStateException("Can't load chunk, but didn't expect to need to generate");
        }
        CompletableFuture<ChunkResult<ChunkAccess>> f =
                holder.applyStep(pir.getStepTo(status), this.chunkMap, this.cache);
        ChunkResult<ChunkAccess> ahora = f.getNow(null);
        if (ahora == null) {
            this.scheduledLayer.add(f);
            return true;
        } else if (ahora.isSuccess()) {
            return true;
        } else {
            ((ChunkGenerationTask) (Object) this).markForCancellation();
            return false;
        }
    }
}