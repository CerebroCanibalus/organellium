// [DELTA] (2026-10-28) - Module: neoforge
//
// EL SEGUNDO CONSUMIDOR DEL ANILLO: el `Blender` de CARVERS.
//
// QUE HACE VANILLA (`ChunkStatusTasks.generateCarvers`, linea 129; verificado en el extracto):
//
//     if (chunk instanceof ProtoChunk proto) {
//         Blender.addAroundOldChunksCarvingMaskFilter(worldgenregion, proto);
//     }
//
// y dentro (`Blender`):
//
//     for (Direction8 d : Direction8.values()) {
//         BlendingData bd = level.getChunk(i, j).getBlendingData();   // <-- 8 vecinos, SIEMPRE
//         if (bd != null) { builder.put(d, bd); }
//     }
//
// O sea: pide los OCHO vecinos ANTES de mirar si siquiera hay datos de blending. Y el blending
// existe para una sola cosa: suavizar la frontera cuando un mundo generado por una version vieja
// se amplia. En un mundo NUEVO no hay `BlendingData` en ningun chunk, `immutablemap` sale vacio y
// `isOldNoiseGeneration()` es false => la mascara no se aplica => **la llamada entera es un no-op
// que cuesta 8 chunks**.
//
// CON EL CANDADO PUESTO esos 8 vecinos existen (la piramide los pidio) y el no-op se paga en
// silencio. Con `piramide.ss8=false` NO existen y `WorldGenRegion.getChunk` lanza:
// `IllegalStateException: Requested chunk unavailable` (medido: 5 de 7 fallos de la corrida G4).
//
// QUE HACE ESTE MIXIN: envuelve la llamada y, si lanza porque el vecino no esta, sigue sin mascara.
// Es **degradacion honesta**: en un mundo nuevo el resultado es identico (no habia nada que
// aplicar); en un mundo viejo los vecinos SI estan y el camino de vanilla corre entero.
//
// Kill switch: -Dorganellium.piramide.blender.opcional=true (default OFF: vanilla exacto). (^o^)
package team.visceral.organellium.worldgen.mixin.server;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(net.minecraft.world.level.chunk.status.ChunkStatusTasks.class)
public abstract class ChunkStatusTasksBlenderMixin {

    /** Cuenta cuantas veces se degrado (prueba de TRABAJO, no de aplicacion: landmine 30). (o_-) */
    @Unique
    private static final AtomicInteger organellium$DEGRADADO = new AtomicInteger();

    @Unique
    private static final AtomicInteger organellium$AVISOS = new AtomicInteger();

    @WrapOperation(
            method = "generateCarvers",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/blending/Blender;"
                            + "addAroundOldChunksCarvingMaskFilter(Lnet/minecraft/world/level/WorldGenLevel;"
                            + "Lnet/minecraft/world/level/chunk/ProtoChunk;)V"))
    private static void organellium$blenderOpcional(WorldGenLevel nivel, ProtoChunk proto,
                                                    Operation<Void> original) {
        if (!Boolean.getBoolean("organellium.piramide.blender.opcional")) {
            original.call(nivel, proto);
            return;
        }
        try {
            original.call(nivel, proto);
        } catch (Throwable ex) {
            // NO se filtra por tipo: la excepcion llega ENVUELTA (`ReportedException`) unas veces y
            // cruda (`IllegalStateException`) otras, y filtrar por la clase equivocada deja pasar el
            // crash creyendo que se degrado. Se comprueba la CADENA DE CAUSAS por el mensaje, que es
            // lo unico estable aqui. (x_x)
            if (!organellium$vecinoAusente(ex)) {
                throw ex;
            }
            int n = organellium$DEGRADADO.incrementAndGet();
            if (organellium$AVISOS.incrementAndGet() <= 5) {
                org.slf4j.LoggerFactory.getLogger("Organellium/Piramide").info(
                        "[piramide] blender sin vecinos en {} => sin mascara de blending (vanilla "
                                + "habria pedido 8 chunks para un no-op). degradados={} tipo={}",
                        proto.getPos(), n, ex.getClass().getSimpleName());
            }
        }
    }

    /** El anillo no estaba: es el unico caso en que degradar es correcto. Cualquier otra excepcion
     *  se propaga (no se tapan bugs con un catch generico). (o_-) */
    @Unique
    private static boolean organellium$vecinoAusente(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            String m = t.getMessage();
            if (m != null && m.contains("unavailable during world generation")) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}