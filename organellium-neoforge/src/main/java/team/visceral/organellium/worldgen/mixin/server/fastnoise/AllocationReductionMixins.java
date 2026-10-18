// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// REDUCCION DE ALOCACIONES EN LOS CAMINOS POR BLOQUE Y POR FEATURE.
// ORIGEN: FastChunkGen (Misanthropy) `opts-allocs` (noise/object_pooling_caching/surfacebuilder),
// MIT. Adaptado a 1.21.1.
//
// LOS CUATRO COSTOS, y por que son reales:
//   - `SurfaceRules.SequenceRule.tryApply`: corre POR BLOQUE durante SURFACE (la fase mas cara del
//     pipeline). Vanilla recorre un `List` => iterador por bloque. Mismo patron que ModernFix
//     `mixin.perf.worldgen_allocation` toca, pero aca el cambio es solo la iteracion.
//   - `MaterialRuleList.calculate`: idem, POR BLOQUE en SURFACE. Vanilla itera un `List`.
//   - `SurfaceRules.SequenceRuleSource.apply`: se evalua al preparar el contexto, no por bloque;
//     el atajo evita construir un `SequenceRule` con un solo elemento (o ninguno).
//   - `OreFeature.doPlace`: un `BitSet` por colocacion de mena.
//   - `Feature.place(FC, ...)`: **un `FeaturePlaceContext` por colocacion de feature** (verificado en
//     el extract: la alocacion esta en `Feature.place`, NO en `ConfiguredFeature.place` como en 1.20.1,
//     donde FastChunkGen la intercepta).
//
// BIT-EXACTITUD: los cuatro son cambios de RECIPIENTE, no de logica. Mismo orden, mismos cortos
// circuitos (`if (x != null) return x`), mismos valores. El pooling del contexto reusa el objeto
// pero reescribe TODOS sus campos antes de usarlo y los limpia al salir.
//
// SEGURIDAD DEL POOLING: `FeaturePlaceContext` tiene campos `private final`, asi que la subclase no
// puede reescribirlos; se sobreescriben los GETTERS (que es lo que leen las features). El pool es
// ThreadLocal (el worldgen corre en varios hilos) y el contexto se limpia en un `finally`.
//
// QUE NO SE PORTA: `surfacebuilder.MixinMaterialRuleContext` (el memo del biome por `updateY`) YA LO
// TENEMOS: es nuestro `worldgen/SurfaceLazyBiomeSupplier`, que resuelve el mismo problema (vanilla
// crea un `Suppliers.memoize` NUEVO en cada `updateY`).
//
// Flag: `organellium.allocs.reduce` (default FALSE hasta medir).
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.material.MaterialRuleList;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;

/**
 * `SurfaceRules.SequenceRule.tryApply`: POR BLOQUE en SURFACE. Lista -> array.
 *
 * <p>`targets=` con el nombre binario y no `SurfaceRules.SequenceRule.class`: el record es
 * package-private en vanilla, asi que el class literal no compila desde nuestro paquete.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.SurfaceRules$SequenceRule")
abstract class SequenceRuleArrayMixin {

    @Shadow @Final private List<SurfaceRules.SurfaceRule> rules;
    @Unique private SurfaceRules.SurfaceRule[] organellium$rules;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void organellium$toArray(CallbackInfo ci) {
        this.organellium$rules = this.rules.toArray(SurfaceRules.SurfaceRule[]::new);
    }

    @Inject(method = "tryApply", at = @At("HEAD"), cancellable = true)
    private void organellium$arrayLoop(int x, int y, int z, CallbackInfoReturnable<BlockState> cir) {
        for (SurfaceRules.SurfaceRule rule : this.organellium$rules) {
            final BlockState state = rule.tryApply(x, y, z);
            if (state != null) {
                cir.setReturnValue(state);
                return;
            }
        }
        cir.setReturnValue(null);
    }
}

/** `MaterialRuleList.calculate`: POR BLOQUE en SURFACE. Lista -> array. */
@Mixin(MaterialRuleList.class)
abstract class MaterialRuleListArrayMixin {

    @Shadow @Final private List<NoiseChunk.BlockStateFiller> materialRuleList;
    @Unique private NoiseChunk.BlockStateFiller[] organellium$fillers;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void organellium$toArray(CallbackInfo ci) {
        this.organellium$fillers = this.materialRuleList.toArray(NoiseChunk.BlockStateFiller[]::new);
    }

    @Inject(method = "calculate", at = @At("HEAD"), cancellable = true)
    private void organellium$arrayLoop(DensityFunction.FunctionContext ctx, CallbackInfoReturnable<BlockState> cir) {
        for (NoiseChunk.BlockStateFiller filler : this.organellium$fillers) {
            final BlockState state = filler.calculate(ctx);
            if (state != null) {
                cir.setReturnValue(state);
                return;
            }
        }
        cir.setReturnValue(null);
    }
}

/** `SurfaceRules.SequenceRuleSource.apply`: atajo para 0 o 1 elementos (no se construye el wrapper). */
@Mixin(targets = "net.minecraft.world.level.levelgen.SurfaceRules$SequenceRuleSource")
abstract class SequenceRuleSourceFastPathMixin {

    /**
     * Regla que nunca aplica. Es una LAMBDA sobre `SurfaceRule` (interfaz funcional de un metodo),
     * justamente para no tener que construir un `SequenceRule` -- el record es package-private y su
     * constructor no es alcanzable desde aca.
     */
    @Unique
    private static final SurfaceRules.SurfaceRule ORGANELLIUM$EMPTY = (x, y, z) -> null;

    @Shadow @Final private List<SurfaceRules.RuleSource> sequence;
    @Unique private SurfaceRules.RuleSource[] organellium$sources;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void organellium$toArray(CallbackInfo ci) {
        this.organellium$sources = this.sequence.toArray(SurfaceRules.RuleSource[]::new);
    }

    @Inject(method = "apply", at = @At("HEAD"), cancellable = true)
    private void organellium$fastApply(SurfaceRules.Context ctx, CallbackInfoReturnable<SurfaceRules.SurfaceRule> cir) {
        final int n = this.organellium$sources.length;
        if (n == 0) {
            cir.setReturnValue(ORGANELLIUM$EMPTY);
        } else if (n == 1) {
            cir.setReturnValue(this.organellium$sources[0].apply(ctx));
        }
        // n > 1: camino vanilla intacto (construye el SequenceRule como siempre).
    }
}

/** `OreFeature.doPlace`: un `BitSet` por colocacion. Se reusa uno por hilo. */
@Mixin(OreFeature.class)
abstract class OreFeatureBitSetMixin {

    @Unique
    private static final ThreadLocal<BitSet> ORGANELLIUM$BITSET = ThreadLocal.withInitial(BitSet::new);

    @Redirect(method = "doPlace", at = @At(value = "NEW", target = "java/util/BitSet"))
    private BitSet organellium$reuseBitSet(int nbits) {
        // `BitSet` crece solo: no hace falta reservar `nbits` por adelantado, y reusar conserva el
        // arreglo de palabras ya dimensionado de la colocacion anterior.
        final BitSet cached = ORGANELLIUM$BITSET.get();
        cached.clear();
        return cached;
    }
}

/**
 * `Feature.place(FC, WorldGenLevel, ChunkGenerator, RandomSource, BlockPos)`: aloca un
 * `FeaturePlaceContext` por colocacion. Se reusa uno por hilo.
 *
 * <p>OJO CON LA VERSION: en 1.20.1 la alocacion vive en `ConfiguredFeature.place` y FastChunkGen la
 * intercepta ahi. En 1.21.1 esa funcion delega en `Feature.place(FC, ...)`, que es quien construye el
 * contexto. Interceptar el sitio viejo no haria nada.
 */
@Mixin(Feature.class)
abstract class FeaturePlaceContextPoolMixin<FC extends FeatureConfiguration> {

    @Shadow
    public abstract boolean place(FeaturePlaceContext<FC> context);

    /**
     * POOL POR HILO, COMO PILA -- y no un unico contexto, que es lo que parecia alcanzar.
     *
     * <p><b>LANDMINE MEDIDO (costo: un A/B entero, crash al primer chunk)</b>: `Feature.place` es
     * REENTRANTE -- una feature puede colocar otra en el mismo hilo. Con un solo contexto por hilo,
     * la llamada interna hacia `init` sobre el MISMO objeto y su `finally` lo limpiaba, asi que
     * cuando la externa seguia, `chunkGenerator()` devolvia `null`:
     *     "Cannot invoke ChunkGenerator.getMinY() because generator is null"
     * Una pila resuelve la reentrancia: cada nivel de anidamiento toma SU contexto y lo devuelve al
     * salir. La profundidad es la del anidamiento (chica), no la del numero de colocaciones. (0_0)
     */
    @Unique
    private static final ThreadLocal<ArrayDeque<PooledContext<?>>> ORGANELLIUM$CONTEXT_POOL =
            ThreadLocal.withInitial(ArrayDeque::new);

    @Inject(method = "place(Lnet/minecraft/world/level/levelgen/feature/configurations/FeatureConfiguration;"
            + "Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/world/level/chunk/ChunkGenerator;"
            + "Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)Z",
            at = @At("HEAD"), cancellable = true)
    @SuppressWarnings("unchecked")
    private void organellium$pooledPlace(FC config, WorldGenLevel level, ChunkGenerator generator,
                                         RandomSource random, BlockPos origin,
                                         CallbackInfoReturnable<Boolean> cir) {
        if (!level.ensureCanWrite(origin)) {
            cir.setReturnValue(false);
            return;
        }
        final ArrayDeque<PooledContext<?>> pool = ORGANELLIUM$CONTEXT_POOL.get();
        PooledContext<FC> context = (PooledContext<FC>) pool.pollLast();
        if (context == null) {
            context = new PooledContext<>();
        }
        try {
            context.organellium$init(level, generator, random, origin, config);
            cir.setReturnValue(this.place(context));
        } finally {
            context.organellium$clear();
            // Devolver a la pila DESPUES de limpiar: el nivel externo (si lo hay) tiene su propio
            // contexto tomado, asi que limpiar este no lo afecta.
            pool.addLast(context);
        }
    }

    /**
     * Los campos de `FeaturePlaceContext` son `private final`, asi que no se pueden reescribir: se
     * sobreescriben los GETTERS, que es lo unico que leen las features.
     */
    @Unique
    private static final class PooledContext<FC extends FeatureConfiguration>
            extends FeaturePlaceContext<FC> {

        @Unique private WorldGenLevel organellium$level;
        @Unique private ChunkGenerator organellium$generator;
        @Unique private RandomSource organellium$random;
        @Unique private BlockPos organellium$origin;
        @Unique private FC organellium$config;

        private PooledContext() {
            super(Optional.empty(), null, null, null, null, null);
        }

        void organellium$init(WorldGenLevel level, ChunkGenerator generator, RandomSource random,
                              BlockPos origin, FC config) {
            this.organellium$level = level;
            this.organellium$generator = generator;
            this.organellium$random = random;
            this.organellium$origin = origin;
            this.organellium$config = config;
        }

        void organellium$clear() {
            this.organellium$level = null;
            this.organellium$generator = null;
            this.organellium$random = null;
            this.organellium$origin = null;
            this.organellium$config = null;
        }

        @Override public WorldGenLevel level() { return this.organellium$level; }
        @Override public ChunkGenerator chunkGenerator() { return this.organellium$generator; }
        @Override public RandomSource random() { return this.organellium$random; }
        @Override public BlockPos origin() { return this.organellium$origin; }
        @Override public FC config() { return this.organellium$config; }
    }
}
