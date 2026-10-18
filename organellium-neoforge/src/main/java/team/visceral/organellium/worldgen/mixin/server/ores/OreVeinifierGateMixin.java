// [DELTA] Organellium (2026-10-18) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.server.ores;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.ores.OreVeinFillerGate;
import team.visceral.organellium.worldgen.ores.OreVeinProbe;

/**
 * [DELTA] D2 (noche 2026-10-18): envuelve el filler de VETAS de ruido y sonda la anatomia
 * del {@code wrap} del router.
 *
 * <p><b>Por que se envuelve el RETORNO de {@code OreVeinifier.create} y no el lambda</b>:
 * el filler es un lambda sintetico ({@code lambda$create$0}) cuyo nombre depende de javac
 * => un mixin ahi es fragil (y con {@code defaultRequire: 1} un nombre equivocado es crash
 * al arrancar). El sitio de construccion es ESTABLE y verificado
 * ({@code NoiseChunk.java:155}, dentro del ctor):</p>
 *
 * <pre>
 *   builder.add(p -> this.aquifer.computeSubstance(...));                 // 1er add (NO se toca)
 *   builder.add(OreVeinifier.create(...veinToggle, veinRidged, veinGap));  // 2do add (ESTE)
 * </pre>
 *
 * <p><b>Gate</b>: este mixin NO va en {@code FLAG_GATED_MIXINS} a proposito - siempre
 * aplica, y los flags ({@code organellium.ores.veinYGate} default TRUE,
 * {@code organellium.ores.probe} default FALSE) se leen en el codigo. Con ambos OFF,
 * {@code wrap()} devuelve el filler original: vanilla exacto, cero overhead. Es el patron
 * que {@code MixinPlugin.evaluateFlag} documenta como CORRECTO. (o^_^o)</p>
 */
@Mixin(NoiseChunk.class)
public abstract class OreVeinifierGateMixin {

    /**
     * Envuelve el filler de vetas. Tipos EXACTOS (retorno Y parametros) - es la landmine
     * #1 de MixinExtras: si un tipo no coincide, COMPILA igual y explota solo al encender
     * el flag. El {@code create} de vanilla es {@code protected static} y su AT lo hace
     * publico ({@code accesstransformer.cfg}) para que {@code original.call(...)} pueda
     * invocarlo desde este paquete. (^_^)
     */
    @WrapOperation(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/OreVeinifier;create("
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction;"
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction;"
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction;"
                            + "Lnet/minecraft/world/level/levelgen/PositionalRandomFactory;"
                            + ")Lnet/minecraft/world/level/levelgen/NoiseChunk$BlockStateFiller;"))
    private NoiseChunk.BlockStateFiller organellium$gateVeinFiller(
            DensityFunction veinToggle,
            DensityFunction veinRidged,
            DensityFunction veinGap,
            PositionalRandomFactory oreRandom,
            Operation<NoiseChunk.BlockStateFiller> original) {
        return OreVeinFillerGate.wrap(original.call(veinToggle, veinRidged, veinGap, oreRandom));
    }

    /**
     * Anatomia del wrap (solo con la sonda ON): que funcion del router entra y en que se
     * envuelve. Decide el diseno de D2: {@code NoiseInterpolator} = su {@code compute} es
     * un trilerp de esquinas (barato); cualquier otra cosa = arbol de ruido por bloque
     * (caro => el early-out por Y vale oro). (o_O)
     */
    @Inject(method = "wrapNew", at = @At("RETURN"))
    private void organellium$wrapAnatomy(DensityFunction in, CallbackInfoReturnable<DensityFunction> cir) {
        if (OreVeinProbe.on()) {
            OreVeinProbe.anatomy(in, cir.getReturnValue());
        }
    }
}
