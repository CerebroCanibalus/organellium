// [DELTA] (2026-10-28) - Module: neoforge
//
// F0-bis, mitad de abajo: cuanto cuesta CADA feature concreto, y cuanto los ANIDADOS.
//
// `ConfiguredFeature` es un record `(feature, config)`, asi que `feature()` es publico y NO hace
// falta accessor ni `@Shadow`: se castea por `(Object)` y listo (landmine 18: el cast a la clase
// del mixin no compila; el que si compila es este). (mu_mu)
//
// POR QUE UNA PILA DE TIEMPOS Y NO UN SLOT: `RandomSelectorFeature` ejecuta a otro feature DENTRO
// de su propio `place`. Con un solo slot, el hijo pisaba el inicio del padre y el tiempo del padre
// salia mal. Medido (F0bis, 182.272 colocaciones): el selector daba 425 us por llamada con solo
// 3.283 llamadas - imposible para un selector, era el hijo. Con la pila: profundidad 0 = feature
// raiz, profundidad 1 = lo que el selector ejecuta, y las dos tablas no se suman. (x_x)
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
import team.visceral.organellium.worldgen.RegionIoCenso;

@Mixin(ConfiguredFeature.class)
public abstract class ConfiguredFeatureCensoMixin {

    /** Firma exacta del target: `place(WorldGenLevel, ChunkGenerator, RandomSource, BlockPos): boolean`. */
    @Unique
    private static final String organellium$PLACE =
            "place(Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/world/level/chunk/ChunkGenerator;"
                    + "Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)Z";

    /** Profundidad maxima que se rastrea: por encima se deja de medir, no se rompe nada. */
    @Unique
    private static final int organellium$TOPE = 32;

    /**
     * `long[TOPE + 2]`: `[0..TOPE-1]` inicio de nivel, `[TOPE]` profundidad, `[TOPE+1]` I/O del nivel 0.
     * Un array por hilo reutilizado: cero asignacion en el camino caliente. (o_-)
     */
    @Unique
    private static final ThreadLocal<long[]> organellium$PILA =
            ThreadLocal.withInitial(() -> new long[organellium$TOPE + 2]);

    @Inject(method = "place", at = @At("HEAD"))
    private void organellium$entra(CallbackInfoReturnable<Boolean> cir) {
        long[] s = organellium$PILA.get();
        int d = (int) s[organellium$TOPE];
        if (d < organellium$TOPE) {
            s[d] = System.nanoTime();
        }
        if (d == 0) {
            // La I/O atribuida a esta feature = lo que crezcan los contadores durante su place. (o_-)
            s[organellium$TOPE + 1] = RegionIoCenso.leidos() + RegionIoCenso.escritos();
        }
        s[organellium$TOPE] = d + 1L;
    }

    @Inject(method = "place", at = @At("RETURN"))
    private void organellium$sale(CallbackInfoReturnable<Boolean> cir) {
        long[] s = organellium$PILA.get();
        int d = (int) s[organellium$TOPE] - 1;
        s[organellium$TOPE] = d;
        if (d < 0 || d >= organellium$TOPE) {
            return;
        }
        long dt = System.nanoTime() - s[d];
        Class<?> tipo = ((ConfiguredFeature<?, ?>) (Object) this).feature().getClass();
        if (d == 0) {
            // El boolean es ORO: si hay muchas colocaciones y pocos `ok`, el coste esta en el
            // REINTENTO y no en la escritura - y entonces una memo de lecturas no arregla nada. (x_x)
            long io = RegionIoCenso.leidos() + RegionIoCenso.escritos() - s[organellium$TOPE + 1];
            FeaturesCenso.feature(tipo, dt, Boolean.TRUE.equals(cir.getReturnValue()), io);
        } else if (d == 1) {
            FeaturesCenso.hijo(tipo, dt);
        }
    }
}