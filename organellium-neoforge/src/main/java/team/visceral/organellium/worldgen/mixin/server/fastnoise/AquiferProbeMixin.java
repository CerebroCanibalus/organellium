// [DELTA] Organellium (2026-10-18) - Module: worldgen/fastnoise
//
// SONDA DEL ACUIFERO (gate `organellium.aquifer.probe`, default FALSE).
//
// POR QUE: el acuifero quedo identificado como el costo del EVAL **por eliminacion**, no por
// medicion. El instrumento `organellium.stepwork.fill` mide shares pero infla el fill ~33% (un
// `AtomicLong.addAndGet` por bloque), asi que sus porcentajes no son confiables. Esta sonda cuesta
// **2 nanoTime por LLAMADA** (~36k por chunk) en vez de por bloque x iteracion => inflacion ~2%.
//
// QUE RESPONDE: cuanto del fill es realmente `Aquifer.computeSubstance`, y cuantas de esas llamadas
// entran al cuerpo caro (densidad <= 0 => el triple loop 2x3x2). Con eso se decide si la cirugia
// vale (+6% estimado a cambio de un `@Overwrite` de worldgen core) o si el costo esta en otro lado.
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import team.visceral.organellium.worldgen.fastnoise.AquiferProbeState;

@Mixin(Aquifer.NoiseBasedAquifer.class)
public abstract class AquiferProbeMixin {

    @Unique
    private static final boolean ORGANELLIUM$ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.aquifer.probe", "false"));

    @Unique
    private static final ThreadLocal<long[]> ORGANELLIUM$T0 =
            ThreadLocal.withInitial(() -> new long[1]);

    @Inject(method = "computeSubstance", at = @At("HEAD"))
    private void organellium$probeBegin(DensityFunction.FunctionContext ctx, double density,
                                        CallbackInfoReturnable<BlockState> cir) {
        if (ORGANELLIUM$ENABLED) {
            ORGANELLIUM$T0.get()[0] = System.nanoTime();
        }
    }

    @Inject(method = "computeSubstance", at = @At("RETURN"))
    private void organellium$probeEnd(DensityFunction.FunctionContext ctx, double density,
                                      CallbackInfoReturnable<BlockState> cir) {
        if (!ORGANELLIUM$ENABLED) {
            return;
        }
        AquiferProbeState.NANOS.add(System.nanoTime() - ORGANELLIUM$T0.get()[0]);
        AquiferProbeState.CALLS.increment();
        if (density <= 0.0) {
            AquiferProbeState.SLOW.increment();
        }
    }
}
