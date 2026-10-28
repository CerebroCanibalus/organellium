// [DELTA] (2026-10-28) ADR-0021 v2: la bomba toma el relevo de `runGenerationTasks`.
//
// Vanilla: `runGenerationTasks()` (hilo del servidor) manda cada tarea al `worldgenMailbox`, que
// ejecuta `runUntilWait` en UN hilo. Con la bomba encendida el lote se entrega a N hilos propios y
// vanilla no ejecuta nada (cancel), asi que no hay dos conductores.
//
// @Inject + cancel y NO @Overwrite: con la bandera apagada el metodo de vanilla corre intacto,
// byte a byte. (mu_mu)
package team.visceral.organellium.worldgen.mixin.server;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.pastor.PastorBomba;

@Mixin(ChunkMap.class)
public abstract class ChunkMapBombaMixin {

    /**
     * Campo de ESTA clase (no de una superclase): el `@Shadow` es legal y es el mismo patron que
     * uso el scheduler parkeado de ADR 0012. (o_-)
     */
    @Shadow
    @Final
    private List<ChunkGenerationTask> pendingGenerationTasks;

    @Inject(method = "runGenerationTasks", at = @At("HEAD"), cancellable = true)
    private void organellium$bomba(CallbackInfo ci) {
        if (!PastorBomba.activa() || this.pendingGenerationTasks.isEmpty()) {
            return; // apagada o sin lote: vanilla exacto
        }
        // Copiar-y-limpiar ANTES de entregar: el servidor es el unico escritor de esta lista y no
        // debe verla mutar por detras. (o_O)
        List<ChunkGenerationTask> lote = new ArrayList<>(this.pendingGenerationTasks);
        this.pendingGenerationTasks.clear();
        PastorBomba.admitir((Object) this, lote);
        ci.cancel();
    }
}