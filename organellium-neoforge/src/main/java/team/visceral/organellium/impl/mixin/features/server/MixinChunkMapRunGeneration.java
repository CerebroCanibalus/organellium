// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.9
//
// FASE 2.9 — hook de inversion de control.
//
// Vanilla llama `ChunkMap.runGenerationTasks()` cada tick para drenar
// `pendingGenerationTasks`. Este mixin, cuando el motor esta ON, TAMBIEN
// dispara el `OrganelliumChunkTaskDriver` que drena el `ChunkScheduler`
// Cytoplasm hacia el `WorldgenWorkerPool` en paralelo.
//
// Vanilla sigue ejecutando sus tasks (source of truth). El driver solo
// agrega el work que el scheduler tiene listo — hoy los chunks que
// `ChunkMapSchedulingMixin` registro. La adopcion completa (que vanilla
// deje de ejecutar y solo espere el future final) es FASE 2.9.B.
//
// Gate: motor.enabled. Cuando OFF, no-op total (zero overhead).

package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.EngineConfig;
import team.visceral.organellium.impl.server.OrganelliumChunkTaskDriver;

@Mixin(ChunkMap.class)
public abstract class MixinChunkMapRunGeneration {

    /**
     * Tras el drain vanilla, dispara el driver Cytoplasm. El orden importa:
     * vanilla primero (mantiene el state machine del holder), Cytoplasm
     * despues (agrega el work del scheduler en paralelo).
     *
     * <p><b>Gate doble</b>: motor.enabled AND schedulerDriven. El flag
     * {@code organellium.cyt.schedulerDriven} es SEPARADO del offload FASE 2.8
     * para evitar doble ejecucion (ambos paths ejecutarian las mismas fases).</p>
     */
    @Inject(method = "runGenerationTasks", at = @At("TAIL"))
    private void organellium$pumpSchedulerDrivenTasks(CallbackInfo ci) {
        if (!EngineConfig.motorEnabled() || !EngineConfig.schedulerDriven()) {
            return;
        }
        OrganelliumChunkTaskDriver.getInstance().pump();
        // Telemetria en el reporte del driver; sin log hot-path.
    }
}
