// [DELTA] G0 (2026-10-17) - Module: neoforge
//
// MEMOIZA `NoiseChunk.cachedClimateSampler`. Es el arreglo que el gate G0 mando construir.
//
// EL HECHO MEDIDO (G0, 3 timers sobre `doCreateBiomes`, --regen, seed 1024, radius 6):
//
//   [SyncBiomes] 512 llamadas: total=5528.0ms (media=10797us)
//       (a)noiseChunk=2300.1ms (42%)   (b)sampler+glue=2402.8ms (43%)   (c)fill=825.1ms (15%)
//
// (c) -- las 1536 celdas de biomas, lo UNICO que un "mapa de biomas" evita -- es el 15%: el mapa
// queda CANCELADO por su propio criterio escrito antes de medir (`docs/plans/mapa-biomas.md` s1).
// (b) es 43% y es un costo POR LLAMADA (~4.7ms) con 3.8 llamadas por chunk: el mismo
// `(NoiseChunk, router, spawnTarget)` reconstruye el arbol de las 6 density functions 3.8 veces.
// **`cachedClimateSampler` no cachea, aunque se llame asi.**
//
// POR QUE ES SEGURO MEMOIZAR (y que queda por VERIFICAR): el resultado depende solo de (router,
// spawnTarget) + el mapa `wrapped` del propio NoiseChunk (`NoiseChunk.java:162-171`), y un NoiseChunk
// pertenece a UN chunk y a UN RandomState -> router fijo, spawnTarget fijo (`settings.value()`).
// CIERTO: devolvemos un sampler construido por el propio vanilla (el primero), no una reimplementacion
// -> los valores son los de vanilla por construccion.
// A VERIFICAR (no argumentar): si un sampler reconstruido mas tarde puede diferir del primero.
// `DensityFunction.SimpleFunction.mapAll` = `visitor.apply(this)` (misma instancia -> `wrap` acierta el
// memo, `NoiseChunk.java:350-352`), pero un nodo COMPUESTO puede pasar un nodo RECONSTRUIDO.
// => se verifica por paridad de terreno (`diagnostics compare-parity`), que es el criterio del proyecto.
//
// Gate: -Dorganellium.sampler.memo=true (default OFF; con OFF el camino es vanilla exacto).
// Anotado en MixinPlugin.FLAG_GATED_MIXINS -> el log [MixinGate] PRUEBA que el tratamiento se aplico.

package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseRouter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.concurrent.atomic.LongAdder;

@Mixin(NoiseChunk.class)
public abstract class NoiseChunkSamplerCacheMixin {

    /** Se lee UNA vez: el JIT lo pliega -> costo cero cuando esta apagado. */
    private static final boolean ENABLED = Boolean.getBoolean("organellium.sampler.memo");

    /**
     * MODO VERIFICACION (G3, 2026-10-17): en vez de CANCELAR en un hit, deja que vanilla construya
     * el sampler FRESCO y COMPARA los dos. Nace porque el comparador de paridad del proyecto
     * (`compare-parity.ps1`) tiene un piso de ruido del 62% en su propio CONTROL (misma config dos
     * corridas -> 62.2% de mismatches): no puede validar nada. Esto mide la pregunta exacta.
     *
     * <p>Dos comparaciones, ambas con `equals` de record (no de memoria: `Climate.Sampler` es
     * record con 6 `DensityFunction` + spawnTarget, `Climate.java:470-478`; `TargetPoint` es record
     * de 6 longs, `:557`):</p>
     * <ul>
     *   <li><b>estructural</b>: `fresh.equals(cached)` -> igualdad componente a componente.</li>
     *   <li><b>conductual (la que manda)</b>: `sample(x,y,z).equals(...)` en 32 posiciones -> si el
     *       TargetPoint coincide, la eleccion de bioma coincide (`ParameterList.findValue` es funcion
     *       pura del TargetPoint).</li>
     * </ul>
     * Gate: -Dorganellium.sampler.memo.verify=true (junto con .memo=true). En verify NO se cancela
     * -> el camino observable es el de vanilla y lo unico que se agrega es la comparacion.
     */
    private static final boolean VERIFY = Boolean.getBoolean("organellium.sampler.memo.verify");
    private static final int SAMPLE_POINTS = 32;
    private static final java.util.concurrent.atomic.LongAdder COMPARISONS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder STRUCT_DIFFS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder SAMPLE_DIFFS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder IDENTICAL_COMPONENTS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder COMPONENTS_CHECKED =
            new java.util.concurrent.atomic.LongAdder();

    @Unique
    private Climate.Sampler organellium$cachedClimateSampler;

    // Evidencia de que el memo MUERDE (hits = reconstrucciones de arbol evitadas). Sin esto,
    // "no memoizo nada" y "memoizo pero no se nota" son indistinguibles.
    private static final LongAdder CALLS = new LongAdder();
    private static final LongAdder HITS = new LongAdder();
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium/SamplerMemo");

    @Inject(method = "cachedClimateSampler", at = @At("HEAD"), cancellable = true)
    private void organellium$useCachedSampler(NoiseRouter router, List<Climate.ParameterPoint> spawnTarget,
                                              CallbackInfoReturnable<Climate.Sampler> cir) {
        if (!ENABLED) {
            return;
        }
        CALLS.increment(); // cuenta TODA llamada (antes del early-return)
        Climate.Sampler cached = this.organellium$cachedClimateSampler;
        if (cached == null) {
            return; // primera vez para este NoiseChunk: que lo construya vanilla (se guarda abajo)
        }
        HITS.increment();
        if (VERIFY) {
            // NO se cancela: vanilla construye el sampler fresco y el RETURN compara los dos.
            return;
        }
        if ((HITS.sum() & 255L) == 0L) {
            LOGGER.info("[SamplerMemo] {} llamada(s) al sampler, {} RECONSTRUCCION(es) de arbol evitada(s)"
                            + "  <- si esto no sube, el memo no muerde",
                    CALLS.sum(), HITS.sum());
        }
        cir.setReturnValue(cached);
    }

    @Inject(method = "cachedClimateSampler", at = @At("RETURN"))
    private void organellium$storeSampler(NoiseRouter router, List<Climate.ParameterPoint> spawnTarget,
                                          CallbackInfoReturnable<Climate.Sampler> cir) {
        if (!ENABLED) {
            return;
        }
        Climate.Sampler fresh = cir.getReturnValue();
        Climate.Sampler cached = this.organellium$cachedClimateSampler;
        if (cached == null) {
            this.organellium$cachedClimateSampler = fresh;
            return;
        }
        if (VERIFY) {
            organellium$compare(cached, fresh);
        }
    }

    /**
     * G3: compara el sampler MEMOIZADO contra el RECIEN CONSTRUIDO por vanilla.
     * `Climate.Sampler` es record -> `equals` compara las 6 density functions + spawnTarget.
     * Lo que MANDA es la comparacion conductual: si `sample()` da el mismo TargetPoint en 32
     * posiciones, la eleccion de bioma es la misma (`ParameterList.findValue` es pura del TargetPoint).
     */
    @Unique
    private static void organellium$compare(Climate.Sampler cached, Climate.Sampler fresh) {
        COMPARISONS.increment();
        if (!cached.equals(fresh)) {
            STRUCT_DIFFS.increment();
        }
        DensityFunction[] a = {cached.temperature(), cached.humidity(), cached.continentalness(),
                cached.erosion(), cached.depth(), cached.weirdness()};
        DensityFunction[] b = {fresh.temperature(), fresh.humidity(), fresh.continentalness(),
                fresh.erosion(), fresh.depth(), fresh.weirdness()};
        for (int i = 0; i < a.length; i++) {
            COMPONENTS_CHECKED.increment();
            if (a[i] == b[i]) {
                IDENTICAL_COMPONENTS.increment();
            }
        }
        int diffs = 0;
        for (int i = 0; i < SAMPLE_POINTS; i++) {
            int x = (i & 7) * 16 - 56;
            int y = (i >> 3) * 48 - 72;
            int z = ((i * 5) & 15) * 8 - 60;
            if (!cached.sample(x, y, z).equals(fresh.sample(x, y, z))) {
                diffs++;
            }
        }
        if (diffs > 0) {
            SAMPLE_DIFFS.add(diffs); // LongAdder.add(long); increment() NO toma argumentos
        }
        long n = COMPARISONS.sum();
        if ((n & 63L) == 0L) {
            LOGGER.info("[SamplerVerify] {} comparacion(es) | estructural distintas: {} | muestras"
                            + " distintas: {} de {} | componentes misma INSTANCIA: {}/{}"
                            + "  <- muestras distintas = 0 es el gate",
                    n, STRUCT_DIFFS.sum(), SAMPLE_DIFFS.sum(),
                    n * SAMPLE_POINTS, IDENTICAL_COMPONENTS.sum(), COMPONENTS_CHECKED.sum());
        }
    }
}
