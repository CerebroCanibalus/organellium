// [DELTA] BRUJULA (2026-12-19) - Module: neoforge
//
// EL ENGANCHE DE /locate biome: `ServerLevel.findClosestBiome3d` pasa por la Brujula (espiral por
// anillos en paralelo, mismo orden de encuentro). "No soportado" => corre vanilla tal cual. (o_-)
package team.visceral.organellium.worldgen.mixin.server;

import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.busqueda.Brujula;

import java.util.function.Predicate;

@Mixin(ServerLevel.class)
public abstract class BrujulaBiomaMixin {

    @Inject(method = "findClosestBiome3d(Ljava/util/function/Predicate;"
            + "Lnet/minecraft/core/BlockPos;III)"
            + "Lcom/mojang/datafixers/util/Pair;",
            at = @At("HEAD"), cancellable = true)
    private void organellium$brujulaBioma(Predicate<Holder<Biome>> filtro, BlockPos origen,
                                          int radio, int pasoH, int pasoV,
                                          CallbackInfoReturnable<Pair<BlockPos, Holder<Biome>>> cir) {
        if (!Brujula.activa()) {
            return;
        }
        Brujula.BusquedaBioma b = Brujula.buscarBioma((ServerLevel) (Object) this, filtro, origen, radio, pasoH, pasoV);
        if (b.concluyente()) {
            cir.setReturnValue(b.par());
        }
    }
}
