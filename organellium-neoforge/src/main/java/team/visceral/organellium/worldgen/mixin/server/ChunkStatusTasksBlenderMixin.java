// [DELTA] (2026-10-28) - Module: neoforge
//
// EL SEGUNDO CONSUMIDOR DEL ANILLO (el `Blender` de CARVERS), ahora SIN lanzar excepciones.
//
// POR QUE CAMBIO (medido con volcado de hilos, 28/10): la version anterior hacia
// `try { llamar } catch (Throwable) { degradar }`. Funcionaba... y costaba **2-3 SEGUNDOS por chunk**.
// La pila del worker lo dijo todo:
//
//     WorldGenRegion.getChunk(:129)  <- lanza
//       -> CrashReport.forThrowable -> new CrashReport -> SystemReport.<init>
//         -> putHardware -> putProcessor -> oshi WMI query   (COM/WMI de Windows)
//
// **Vanilla construye un `CrashReport` COMPLETO — con consulta WMI al hardware — solo para lanzar
// la excepcion.** Capturarla no evita haberla construido. Y aqui se lanzaba por cada chunk.
//
// LA REGLA QUE SALE DE AHI (landmine 32): en el camino de `WorldGenRegion` **no se usa
// excepcion como sonda**. Se pregunta ANTES con el cache de holders, que es gratis:
//
//     WorldGenRegionAccess.getHolderCache().get(x,z)  ->  holder == null  => el vecino no esta
//     holder.getChunkIfPresentUnchecked(ChunkStatus.EMPTY) == null       => no esta creado
//
// Kill switch: -Dorganellium.piramide.blender.opcional=true (default OFF: vanilla exacto). (^o^)
package team.visceral.organellium.worldgen.mixin.server;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.Direction8;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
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
        // SE PREGUNTA ANTES. Si falta un vecino, no se llama: llamar construiria un CrashReport
        // (con WMI) solo para lanzar, y eso cuesta segundos por chunk. (x_x)
        if (!organellium$vecinosPresentes(nivel, proto)) {
            int n = organellium$DEGRADADO.incrementAndGet();
            if (organellium$AVISOS.incrementAndGet() <= 5) {
                org.slf4j.LoggerFactory.getLogger("Organellium/Piramide").info(
                        "[piramide] blender sin vecinos en {} => sin mascara de blending (vanilla "
                                + "habria pedido 8 chunks para un no-op). degradados={}", proto.getPos(), n);
            }
            return;
        }
        original.call(nivel, proto);
    }

    /** Los 8 vecinos del `Blender`, consultados por el cache de holders (gratis, sin excepciones). */
    @Unique
    private static boolean organellium$vecinosPresentes(WorldGenLevel nivel, ProtoChunk proto) {
        if (!(nivel instanceof WorldGenRegion region)) {
            return true; // no es una region de generacion: que decida vanilla
        }
        StaticCache2D<GenerationChunkHolder> cache = ((WorldGenRegionAccess) region).getHolderCache();
        var pos = proto.getPos();
        for (Direction8 d : Direction8.values()) {
            GenerationChunkHolder holder;
            try {
                holder = cache.get(pos.x + d.getStepX(), pos.z + d.getStepZ());
            } catch (Throwable fueraDeRango) {
                return false; // StaticCache2D.get LANZA fuera de rango (no devuelve null)
            }
            if (holder == null || holder.getChunkIfPresentUnchecked(ChunkStatus.EMPTY) == null) {
                return false;
            }
        }
        return true;
    }
}