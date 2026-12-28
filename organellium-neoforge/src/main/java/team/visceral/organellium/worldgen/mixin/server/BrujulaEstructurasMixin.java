// [DELTA] BRUJULA (2026-12-19) - Module: neoforge
//
// EL ENGANCHE DE /locate structure: sustituye `ChunkGenerator.findNearestMapStructure` por la
// Brujula (busqueda paralela sin generar chunks) cuando hay respuesta concluyente; si la Brujula
// dice "no soportado" (placement de un mod, skipKnownStructures, error) EL METODO DE VANILLA CORRE
// TAL CUAL. No hay estado a medias: o devuelve una posicion verificada, o no toca nada. (o_-)
package team.visceral.organellium.worldgen.mixin.server;

import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.busqueda.Brujula;

@Mixin(ChunkGenerator.class)
public abstract class BrujulaEstructurasMixin {

    @Inject(method = "findNearestMapStructure(Lnet/minecraft/server/level/ServerLevel;"
            + "Lnet/minecraft/core/HolderSet;Lnet/minecraft/core/BlockPos;IZ)"
            + "Lcom/mojang/datafixers/util/Pair;",
            at = @At("HEAD"), cancellable = true)
    private void organellium$brujulaEstructura(ServerLevel nivel, HolderSet<Structure> conjunto,
                                               BlockPos origen, int radio, boolean saltarConocidas,
                                               CallbackInfoReturnable<Pair<BlockPos, Holder<Structure>>> cir) {
        if (!Brujula.activa()) {
            return;
        }
        Brujula.Busqueda b = Brujula.buscarEstructura(nivel, conjunto, origen, radio, saltarConocidas);
        if (b.concluyente()) {
            cir.setReturnValue(b.par());
        }
    }
}
