// [DELTA] (2026-11-13) - Module: neoforge
//
// SONDA DE LA SUPOSICION QUE SOSTIENE EL PLAN POR PASO.
//
// LA IDEA: si las semillas de todas las menas de un paso se conocen ANTES del bucle de features, un
// solo despacho sirve para las 112 venas del chunk y las aplicaciones dejan de sincronizar. Las
// semillas se pueden reconstruir porque `setFeatureSeed(seed, indice, paso)` hace independiente el
// PRNG de cada feature.
//
// LO QUE HAY QUE PROBAR, y es lo unico arriesgado: que `indice` sea el de
// `biome.getGenerationSettings().features().get(paso)`. Vanilla indexa una lista que construye
// `FeatureSorter` (con su propio orden y deduplicacion); si esa lista NO es la del bioma, planificar
// daria las venas de OTRA feature y el mundo saldria distinto.
//
// ESTA SONDA NO CAMBIA NADA: compara y lo dice. Con `organellium.menas.plan.sonda` apagada ni se
// aplica (el gate vive en MixinPlugin.getMixins).
package team.visceral.organellium.worldgen.mixin.server;

import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.features.MenasPlanSonda;

@Mixin(PlacedFeature.class)
public abstract class PlacedFeaturePlanSondaMixin {

    @Inject(
            method = "placeWithContext(Lnet/minecraft/world/level/levelgen/placement/PlacementContext;"
                    + "Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)Z",
            at = @At("HEAD"))
    private void organellium$probarIndice(PlacementContext ctx, RandomSource rng, BlockPos pos,
                                         CallbackInfoReturnable<Boolean> cir) {
        if (!MenasPlanSonda.ON) {
            return;
        }
        try {
            long[] sem = MenasPlanSonda.semilla();
            if (sem == null) {
                MenasPlanSonda.sinSemilla();
                return;
            }
            int paso = (int) sem[2];
            int indice = (int) sem[1];
            Holder<Biome> bioma = ctx.getLevel().getBiome(pos);
            BiomeGenerationSettings gen = bioma.value().getGenerationSettings();
            List<HolderSet<PlacedFeature>> porPaso = gen.features();
            if (paso < 0 || paso >= porPaso.size()) {
                MenasPlanSonda.fueraDeRango(paso, porPaso.size());
                return;
            }
            HolderSet<PlacedFeature> conjunto = porPaso.get(paso);
            if (indice < 0 || indice >= conjunto.size()) {
                MenasPlanSonda.fueraDeRango(indice, conjunto.size());
                return;
            }
            PlacedFeature yo = (PlacedFeature) (Object) this;
            boolean coincide = conjunto.get(indice).value() == yo;
            MenasPlanSonda.comparar(coincide, paso, indice, conjunto.size(),
                    yo.feature().value().feature().getClass().getSimpleName());
        } catch (Throwable t) {
            MenasPlanSonda.fallo(t.toString());
        }
    }
}
