// [DELTA] (2026-10-28) - Module: neoforge
//
// SONDA DE REPARTO DE MENAS: cuanto de `OreFeature` es PREDICADO y cuanto es geometria+escritura.
//
// POR QUE EXISTE (y por que ANTES de disenar el kernel): Polisoma valido el contrato CBRNG pero no
// midio el reparto, asi que nadie sabe si un kernel puede ganar. Para menas la escritura es ruido
// (~100 bloques por vena a 177 ns = 18 us, medido en carvers), asi que el premio esta en el PLAN.
// Pero el plan son dos cosas MUY distintas:
//
//   - geometria: RNG + lerps + elipsoides + resolucion por pares  -> paralelizable y puro
//   - predicado: `canPlaceOre` -> `target.test` + `isAdjacentToAir` -> LEE ESTADOS DE BLOQUE
//
// Si manda el predicado, el kernel NECESITA el snapshot de bloques de la celda en VRAM (ADR-0023
// s2-bis) y es un proyecto grande. Si manda la geometria, el kernel es pequeno y el contrato ya
// esta validado. Sin este numero, disenar el kernel es adivinar — el mismo error que estuvimos a
// punto de cometer con el `NoiseChunk` (que resulto costar 0,02 ms/chunk).
//
// COSTE CERO CUANDO ESTA APAGADA: cada enganche pregunta `PolisomaSonda.on()` (lectura de propiedad)
// antes de tocar `System.nanoTime`. Con la sonda apagada el unico coste es un `getBoolean` por
// llamada, que el JIT pliega. (o_-)
//
// Bandera: -Dorganellium.polisoma.sonda=true
package team.visceral.organellium.worldgen.mixin.server;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.polisoma.PolisomaSonda;

@Mixin(OreFeature.class)
public abstract class OreFeatureRepartoMixin {

    /** Marca de entrada a `doPlace` (por hilo: las features corren en el pool). (o_-) */
    @Unique
    private static final ThreadLocal<long[]> organellium$t0 = ThreadLocal.withInitial(() -> new long[1]);

    @Inject(method = "doPlace", at = @At("HEAD"))
    private void organellium$entrar(WorldGenLevel nivel, RandomSource azar, OreConfiguration config,
                                    double d0, double d1, double d2, double d3, double d4,
                                    double d5, int a, int b, int c, int d, int e,
                                    CallbackInfoReturnable<Boolean> cir) {
        if (PolisomaSonda.on()) {
            organellium$t0.get()[0] = System.nanoTime();
        }
    }

    @Inject(method = "doPlace", at = @At("RETURN"))
    private void organellium$salir(WorldGenLevel nivel, RandomSource azar, OreConfiguration config,
                                   double d0, double d1, double d2, double d3, double d4,
                                   double d5, int a, int b, int c, int d, int e,
                                   CallbackInfoReturnable<Boolean> cir) {
        if (!PolisomaSonda.on()) {
            return;
        }
        long t0 = organellium$t0.get()[0];
        if (t0 != 0L) {
            PolisomaSonda.NS_DOPLACE.addAndGet(System.nanoTime() - t0);
            organellium$t0.get()[0] = 0L;
        }
        PolisomaSonda.VENAS_VANILLA.incrementAndGet();
    }

    /** El PREDICADO: `canPlaceOre` por cada (bloque del elipsoide, target). Aqui se lee el mundo. */
    @WrapOperation(method = "doPlace",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/feature/OreFeature;canPlaceOre("
                            + "Lnet/minecraft/world/level/block/state/BlockState;"
                            + "Ljava/util/function/Function;"
                            + "Lnet/minecraft/util/RandomSource;"
                            + "Lnet/minecraft/world/level/levelgen/feature/configurations/OreConfiguration;"
                            + "Lnet/minecraft/world/level/levelgen/feature/configurations/"
                            + "OreConfiguration$TargetBlockState;"
                            + "Lnet/minecraft/core/BlockPos$MutableBlockPos;)Z"))
    private static boolean organellium$predicado(BlockState estado,
                                                 Function<BlockPos, BlockState> lector,
                                                 RandomSource azar, OreConfiguration config,
                                                 OreConfiguration.TargetBlockState target,
                                                 BlockPos.MutableBlockPos pos,
                                                 Operation<Boolean> original) {
        // [DELTA] (2026-11-12) La SOMBRA DE LAS MENAS usa este mismo gancho: apunta la celda y el
        // VEREDICTO, que es la puerta de la Fase 1 (comparar estados del mundo no vale: una
        // escritura que no cambia nada es invisible). Va ANTES del gate de Polisoma: son dos
        // diagnosticos distintos. (o_-)
        int vx = pos.getX();
        int vy = pos.getY();
        int vz = pos.getZ();
        boolean sonda = PolisomaSonda.on();
        long a = sonda ? System.nanoTime() : 0L;
        boolean veredicto;
        try {
            veredicto = original.call(estado, lector, azar, config, target, pos);
        } finally {
            if (sonda) {
                PolisomaSonda.NS_PREDICADO.addAndGet(System.nanoTime() - a);
                PolisomaSonda.CANDIDATOS.incrementAndGet();
            }
        }
        team.visceral.organellium.worldgen.features.MenasSombra.decisionVanilla(
                vx, vy, vz, veredicto);
        return veredicto;
    }
}
