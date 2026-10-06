// [DELTA]
package team.visceral.organellium.ribosome.mixin;

import java.util.Iterator;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.ribosome.RibosomeEngine;

/**
 * H2 de Ribosoma (ADR 0010): {@code placeWithContext} SIN pipelines de Stream.
 *
 * <p>Vanilla construye {@code Stream.of(pos)} + un {@code flatMap} por
 * placement modifier + terminal {@code forEach} con MutableBoolean - medicion
 * R0: ese plumbing es ~13% de FEATURES (frames StreamBuilderImpl/
 * ReferencePipeline dominan el top crudo).
 *
 * <p>Equivalencia de orden (critica para RNG y determinismo): el chain de
 * flatMap de Java consume en DEPTH-FIRST por elemento (cada sub-posicion baja
 * por todos los modifiers hasta el terminal ANTES de la siguiente) y la
 * recursion {@code for (sub : modifier_i(pos)) recurse(i+1, sub)} reproduce
 * exactamente ese orden de invocacion - mismos calls a getPositions, misma
 * secuencia de random(), mismo orden de place(). El dispatch por modifier se
 * mantiene virtual: {@code getPositions} sigue siendo el del mod, asi que
 * modifiers de mods de terceros funcionan igual.
 *
 * <p>Seguridad: flag {@code organellium.ribosome.placeloop} default OFF ->
 * sin cancel vanilla corre su version.
 */
@Mixin(PlacedFeature.class)
public class MixinPlacedFeature {

    /** Log una sola vez: senal positiva de que el place-loop esta activo. */
    @Unique
    private static final java.util.concurrent.atomic.AtomicBoolean RIBOSOME_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    @Inject(method = "placeWithContext", at = @At("HEAD"), cancellable = true)
    private void ribosome$placeWithoutStreams(PlacementContext context, RandomSource random,
            BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (!RibosomeEngine.placeLoopEnabled()) {
            return;
        }
        if (RIBOSOME_LOGGED.compareAndSet(false, true)) {
            com.mojang.logging.LogUtils.getLogger()
                    .info("[Ribosoma] placeloop ACTIVO (placeWithContext sin Streams, DFS identico)");
        }
        PlacedFeature self = (PlacedFeature) (Object) this;
        boolean[] ok = {false};
        ribosome$placeAt(context, random, pos, self.placement(), 0, self.feature().value(), ok);
        cir.setReturnValue(ok[0]);
    }

    /**
     * Recursion depth-first equivalente al flatMap-chain. Profundidad maxima =
     * cantidad de modifiers (~5-8), sin riesgo de stack.
     */
    @Unique
    private static void ribosome$placeAt(PlacementContext ctx, RandomSource rnd, BlockPos pos,
            List<PlacementModifier> mods, int depth, ConfiguredFeature<?, ?> cf, boolean[] ok) {
        if (depth == mods.size()) {
            if (cf.place(ctx.getLevel(), ctx.generator(), rnd, pos)) {
                ok[0] = true;
            }
            return;
        }
        Iterator<BlockPos> it = mods.get(depth).getPositions(ctx, rnd, pos).iterator();
        while (it.hasNext()) {
            ribosome$placeAt(ctx, rnd, it.next(), mods, depth + 1, cf, ok);
        }
    }
}
