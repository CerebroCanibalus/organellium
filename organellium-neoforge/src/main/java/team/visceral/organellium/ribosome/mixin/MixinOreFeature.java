// [DELTA]
package team.visceral.organellium.ribosome.mixin;

import com.mojang.logging.LogUtils;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.ribosome.OreRuleMemo;
import team.visceral.organellium.ribosome.RibosomeEngine;
import team.visceral.organellium.ribosome.RibosomeStats;

/**
 * H4-1 de Ribosoma (ADR 0010): memo del RuleTest de vetas en canPlaceOre.
 *
 * <p>La esfera de doPlace repite target.test sobre los mismos estados
 * cientos de veces; TagMatchTest.test es puro ({@code state.is(tag)},
 * ignora el RandomSource - verificado) asi que se memoiza por identidad
 * (RuleTest, BlockState). Solo la clase EXACTA TagMatchTest:
 * RandomBlockMatchTest (consume RNG) y wrappers de mods pasan a vanilla sin
 * tocar. Invalidacion por TagsUpdatedEvent (TagKey por nombre).
 *
 * <p><b>H4-2 (heightmap OCEAN_FLOOR) REFUTADO y removido</b>: se intento
 * consultar OCEAN_FLOOR (ya primado) en vez de OCEAN_FLOOR_WG - el A/B de
 * paridad dio 51.2% de chunks distintos (piso = 10.2%). Mecanismo: durante
 * worldgen los mapas se mantienen por {@code ChunkStatus.heightmapsAfter()}
 * (CARVERS/FEATURES = FINAL_HEIGHTMAPS = set NO-WG): vanilla lee _WG
 * congelado a su primera query de ore, OCEAN_FLOOR se refresca en cada
 * escritura -> intermedios (arboles) voltean la condicion de la veta.
 * Ver ChunkStatus.WORLDGEN_HEIGHTMAPS/FINAL_HEIGHTMAPS.
 *
 * <p>Flag {@code organellium.ribosome.ore} default OFF; sin cancel vanilla
 * corre.
 */
@Mixin(OreFeature.class)
public abstract class MixinOreFeature {

    @Unique
    private static final AtomicBoolean RIBOSOME_ORE_LOGGED = new AtomicBoolean();

    // --- Instrumentacion (idea A): ns/place y ns/doPlace, con stats flag ---
    @Inject(
        method = "place(Lnet/minecraft/world/level/levelgen/feature/FeaturePlaceContext;)Z",
        at = @At("HEAD")
    )
    private void ribosome$placeStatsHead(CallbackInfoReturnable<Boolean> cir) {
        if (RibosomeStats.ENABLED) {
            RibosomeStats.begin(RibosomeStats.ZONE_PLACE);
        }
    }

    @Inject(
        method = "place(Lnet/minecraft/world/level/levelgen/feature/FeaturePlaceContext;)Z",
        at = @At("RETURN")
    )
    private void ribosome$placeStatsReturn(CallbackInfoReturnable<Boolean> cir) {
        if (!RibosomeStats.ENABLED) {
            return;
        }
        RibosomeStats.PLACE_CALLS.increment();
        RibosomeStats.PLACE_NS.add(RibosomeStats.end(RibosomeStats.ZONE_PLACE));
        if (Boolean.TRUE.equals(cir.getReturnValue())) {
            RibosomeStats.PLACE_OK.increment();
        }
    }

    @Inject(method = "doPlace", at = @At("HEAD"))
    private void ribosome$doPlaceStatsHead(CallbackInfoReturnable<Boolean> cir) {
        if (RibosomeStats.ENABLED) {
            RibosomeStats.begin(RibosomeStats.ZONE_DOPLACE);
        }
    }

    @Inject(method = "doPlace", at = @At("RETURN"))
    private void ribosome$doPlaceStatsReturn(CallbackInfoReturnable<Boolean> cir) {
        if (!RibosomeStats.ENABLED) {
            return;
        }
        RibosomeStats.DOPLACE_CALLS.increment();
        RibosomeStats.DOPLACE_NS.add(RibosomeStats.end(RibosomeStats.ZONE_DOPLACE));
        if (Boolean.TRUE.equals(cir.getReturnValue())) {
            RibosomeStats.DOPLACE_OK.increment();
        }
    }

    /**
     * Memo del predicate: handler ESTATICO porque canPlaceOre es estatico.
     * El INVOKE redirigido es {@code RuleTest.test} ( invokevirtual, clase
     * concreta templatesystem/RuleTest - descriptor estable).
     */
    @Redirect(
        method = "canPlaceOre",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/structure/templatesystem/RuleTest;test(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/util/RandomSource;)Z"
        )
    )
    private static boolean ribosome$memoRuleTest(RuleTest rule, BlockState state, RandomSource random) {
        if (!RibosomeEngine.oreEnabled()) {
            return rule.test(state, random);
        }
        if (RIBOSOME_ORE_LOGGED.compareAndSet(false, true)) {
            LogUtils.getLogger().info("[Ribosoma] ore ACTIVO (memo TagMatchTest en canPlaceOre)");
        }
        return OreRuleMemo.test(rule, state, random);
    }
}
