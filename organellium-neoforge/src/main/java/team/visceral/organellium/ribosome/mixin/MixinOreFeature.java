// [DELTA]
package team.visceral.organellium.ribosome.mixin;

import com.mojang.logging.LogUtils;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.ribosome.OreRuleMemo;
import team.visceral.organellium.ribosome.OreRustBridge;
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
    @Unique
    private static final AtomicBoolean RIBOSOME_ORE_RUST_LOGGED = new AtomicBoolean();
    @Unique
    private static final java.util.concurrent.atomic.AtomicLong RIBOSOME_ORE_RUST_ERRORS =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * Fase 1 Ferrumius-Features (ADR 0011): doPlace en Rust para configs
     * elegibles (discard == 0 y targets TagMatchTest). El node-gen con RNG
     * lo replica el bridge con el MISMO RandomSource => el stream compartido
     * queda intacto. Cualquier throw => sin cancel, vanilla re-corre.
     * Orden de RNG de place() no se toca (el intercept esta en doPlace).
     */
    @Inject(method = "doPlace", at = @At("HEAD"), cancellable = true)
    private void ribosome$oreRust(WorldGenLevel level, RandomSource random, OreConfiguration config,
            double d0, double d1, double d2, double d3, double d4, double d5,
            int k, int l, int i1, int j1, int k1,
            CallbackInfoReturnable<Boolean> cir) {
        // [DELTA] 2026-12-03: OreRustBridge tambien es preview (FFM de Java 21). Se pregunta
        // primero por la CARGA de la clase, sin definirla, para que un JVM sin --enable-preview
        // caiga al camino CPU en vez de romper la generacion. (o_-)
        if (!RibosomeEngine.oreRustEnabled()
                || !team.visceral.organellium.common.util.PreviewFfm
                        .disponible("team.visceral.organellium.ribosome.OreRustBridge")
                || !OreRustBridge.eligible(config)) {
            return;
        }
        if (RibosomeStats.ENABLED) {
            RibosomeStats.begin(RibosomeStats.ZONE_DOPLACE);
        }
        try {
            boolean ok = OreRustBridge.run(level, random, config,
                    d0, d1, d2, d3, d4, d5, k, l, i1, j1, k1);
            if (RibosomeStats.ENABLED) {
                RibosomeStats.DOPLACE_CALLS.increment();
                RibosomeStats.DOPLACE_NS.add(RibosomeStats.end(RibosomeStats.ZONE_DOPLACE));
                if (ok) {
                    RibosomeStats.DOPLACE_OK.increment();
                }
            }
            if (RIBOSOME_ORE_RUST_LOGGED.compareAndSet(false, true)) {
                LogUtils.getLogger().info(
                        "[Ribosoma] orerust ACTIVO (doPlace en Rust, clase elegible)");
            }
            cir.setReturnValue(ok);
        } catch (Throwable t) {
            // Anti-flood (leccion: un fallo por veta = 919MB de log y
            // worldgen ahogado): stack completo solo la primera vez; despues
            // cada 1000a corto. El fallback vanilla sigue siendo correcto.
            long n = RIBOSOME_ORE_RUST_ERRORS.incrementAndGet();
            if (n == 1L) {
                LogUtils.getLogger().error(
                        "[Ribosoma] orerust fallo, deja vanilla correr: ", t);
            } else if (n % 1000L == 0L) {
                LogUtils.getLogger().error(
                        "[Ribosoma] orerust fallo x{} (veces); primera causa: {}",
                        n, String.valueOf(t));
            }
        }
    }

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
