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
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.EngineConfig;
import team.visceral.organellium.impl.server.OrganelliumChunkTaskDriver;

import java.util.List;

@Mixin(ChunkMap.class)
public abstract class MixinChunkMapRunGeneration {

    /**
     * FASE 2.9.C — el {@code ChunkMap} conoce su dimension; de ahi sacamos los
     * jugadores para priorizar el dispatch. La dimension es lo que importa:
     * distancia de chunks entre dimensiones distintas no tiene sentido.
     */
    @Shadow
    @Final
    private ServerLevel level;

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
        // FASE 2.9.C — captura de jugadores en el server thread (seguro aca).
        // Solo se paga el costo cuando el path scheduler-driven esta activo.
        OrganelliumChunkTaskDriver.getInstance().pump(collectPlayerChunks());
        // Telemetria en el reporte del driver; sin log hot-path.
    }

    /**
     * Pares aplanados {@code [x0,z0,x1,z1,...]} con las coordenadas de chunk de
     * los jugadores en esta dimension. Vacio si no hay jugadores (headless).
     */
    private int[] collectPlayerChunks() {
        List<ServerPlayer> players = this.level.players();
        int[] coords = new int[players.size() * 2];
        for (int i = 0; i < players.size(); i++) {
            ServerPlayer player = players.get(i);
            coords[i * 2] = player.getBlockX() >> 4;
            coords[i * 2 + 1] = player.getBlockZ() >> 4;
        }
        return coords;
    }
}
