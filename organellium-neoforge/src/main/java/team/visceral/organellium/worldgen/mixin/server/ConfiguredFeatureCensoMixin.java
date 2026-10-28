// [DELTA] (2026-10-28) - Module: neoforge
//
// F0-bis, mitad de abajo: cuanto cuesta CADA feature concreto.
//
// `ConfiguredFeature` es un record `(feature, config)`, asi que `feature()` es publico y NO hace
// falta accessor ni `@Shadow`: se castea por `(Object)` y listo (landmine 18: el cast a la clase
// del mixin no compila; el que si compila es este). (mu_mu)
//
// El descriptor se escribe UNA vez en una constante: si se repite a mano en el HEAD y en el
// RETURN, en cuanto uno cambie el otro se cae en silencio y el censo miente. (x_x)
//
// Kill switch: -Dorganellium.features.censo=true (default OFF => el mixin ni se aplica).
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.FeaturesCenso;

@Mixin(ConfiguredFeature.class)
public abstract class ConfiguredFeatureCensoMixin {

    /** Firma exacta del target: `place(WorldGenLevel, ChunkGenerator, RandomSource, BlockPos): boolean`. */
    @Unique
    private static final String organellium$PLACE =
            "place(Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/world/level/chunk/ChunkGenerator;"
                    + "Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)Z";

    /**
     * Un `long[2]` por hilo reutilizado: `{inicio_ns, profundidad}`. La profundidad cubre la
     * reentrada (un feature que coloca otro), que hoy no ocurre pero no cuesta nada prever. (o_-)
     */
    @Unique
    private static final ThreadLocal<long[]> organellium$TIEMPO = ThreadLocal.withInitial(() -> new long[2]);

    @Inject(method = "place", at = @At("HEAD"))
    private void organellium$entra(CallbackInfoReturnable<Boolean> cir) {
        long[] s = organellium$TIEMPO.get();
        if (s[1]++ == 0L) {
            s[0] = System.nanoTime();
        }
    }

    @Inject(method = "place", at = @At("RETURN"))
    private void organellium$sale(CallbackInfoReturnable<Boolean> cir) {
        long[] s = organellium$TIEMPO.get();
        if (--s[1] != 0L) {
            return;
        }
        FeaturesCenso.feature(((ConfiguredFeature<?, ?>) (Object) this).feature().getClass(),
                System.nanoTime() - s[0]);
    }
}