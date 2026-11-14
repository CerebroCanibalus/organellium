// [DELTA] (2026-11-13) - Module: neoforge
//
// EL VACIADO POR CHUNK: el cierre del lote de menas al final de `applyBiomeDecoration`.
//
// POR QUE EXISTE: el desglose medido del 13-11 dice que el pase por FEATURE paga 15,1 esperas al
// device por chunk (0,38 ms cada una = 5,7 ms) contra ~3,7 ms de geometria ahorrada, y que el mismo
// trabajo en lotes mas gordos cuesta MENOS: la curva dice que 80 venas en UNA sumision son 0,12 ms.
// O sea que el coste esta en el NUMERO de esperas, no en el trabajo. Con esta bandera el lote crece
// dentro de la decoracion: 6,2 vaciados por chunk en vez de 15,1 y 12,5 venas por sumision en vez
// de 5,2. MEDIDO: la espera cae 1.605 -> 712 ms y el A/B pasa de -18,0 % a -1,7 %. (^o^)
//
// POR QUE AQUI Y NO EN `generateFeatures`: alli el RETURN corre en el hilo del SERVIDOR y la espera
// al device bloquea los ticks (medido: TPS 6,10 -> 5,53, tasa -29,1 %). En `applyBiomeDecoration`
// corre en el hilo del worldgen, que es donde la espera ya estaba. (x_x)
//
// LO QUE CUESTA Y NO SE ESCONDE: aplica DETRAS de features que no son menas, asi que el mundo
// cambia donde una mena y otra feature se pisan. Es el limite que ADR-0023 acepta y que resuelve
// la clave de orden por celda (`atomic_max`), el modelo de Polisoma. Este mixin es el EXPERIMENTO
// DE COSTE: dice cuanto se gana antes de invertir en el install ordenado. (o_o)
//
// Kill switch: `-Dorganellium.menas.porChunk=true`; con la bandera apagada NI SE APLICA.
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.features.MenasLote;

@Mixin(ChunkGenerator.class)
public abstract class MenasPorChunkMixin {

    /** [DELTA] RETURN de `applyBiomeDecoration`: la decoracion del chunk ha terminado. (o_-) */
    @Inject(method = "applyBiomeDecoration(Lnet/minecraft/world/level/WorldGenLevel;"
            + "Lnet/minecraft/world/level/chunk/ChunkAccess;"
            + "Lnet/minecraft/world/level/StructureManager;)V",
            at = @At("RETURN"))
    private void organellium$volcarMenas(WorldGenLevel nivel, ChunkAccess chunk,
                                         StructureManager estructuras, CallbackInfo ci) {
        if (MenasLote.POR_CHUNK) {
            MenasLote.volcar(nivel);
        }
    }
}
