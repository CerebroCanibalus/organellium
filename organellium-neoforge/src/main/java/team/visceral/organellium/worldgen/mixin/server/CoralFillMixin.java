// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.corazon.OrganelliumCoralEnganche;

import java.util.concurrent.CompletableFuture;

/**
 * [DELTA] EL ENGANCHE (el coral dentro del pipeline del chunk).
 *
 * <p><b>1. EL FILL</b> ({@code fillFromNoise}, el paso NOISE): si el mundo declaro el motor
 * <b>coral</b> y el cuadro de la celda esta, el chunk se rellena del cuadro y <b>vanilla no
 * rellena</b>. Si el esqueleto no esta, el enganche devuelve {@code false} y vanilla hace su
 * trabajo (la CPU <b>nunca espera</b> a la GPU: ese fue el fallo del camino GPU viejo).
 *
 * <p><b>2. LA SUPERFICIE</b> ({@code buildSurface}, el paso SURFACE): el cuadro ya trae la piel
 * (hierba, tierra, grava...) =&gt; si el chunk lo sirvio el coral, la superficie de vanilla se
 * <b>calla</b> (si no, se aplicaria dos veces sobre el mismo terreno).
 *
 * <p><b>SEGURIDAD</b>: todo va dentro de {@code try/catch} =&gt; un fallo del coral cae a vanilla
 * y se cuenta (nunca rompe la generacion del mundo). Con el flag apagado
 * ({@code organellium.coral.enabled}, ausente = false) los dos metodos son los de vanilla
 * EXACTO.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class CoralFillMixin {

    @Inject(method = "fillFromNoise", at = @At("HEAD"), cancellable = true)
    private void organellium$fillCoral(Blender blender, RandomState randomState,
                                       StructureManager structureManager, ChunkAccess chunk,
                                       CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        try {
            if (OrganelliumCoralEnganche.servir(chunk, structureManager, randomState)) {
                cir.setReturnValue(CompletableFuture.completedFuture(chunk));
            }
        } catch (Throwable t) {
            OrganelliumCoralEnganche.fallo(t);
        }
    }

    @Inject(
            method = "buildSurface(Lnet/minecraft/server/level/WorldGenRegion;"
                    + "Lnet/minecraft/world/level/StructureManager;"
                    + "Lnet/minecraft/world/level/levelgen/RandomState;"
                    + "Lnet/minecraft/world/level/chunk/ChunkAccess;)V",
            at = @At("HEAD"),
            cancellable = true)
    private void organellium$sinSuperficie(WorldGenRegion region, StructureManager structureManager,
                                           RandomState randomState, ChunkAccess chunk,
                                           CallbackInfo ci) {
        try {
            if (OrganelliumCoralEnganche.silenciarSuperficie(region.getLevel(), chunk)) {
                ci.cancel();
            }
        } catch (Throwable t) {
            OrganelliumCoralEnganche.fallo(t);
        }
    }
}
