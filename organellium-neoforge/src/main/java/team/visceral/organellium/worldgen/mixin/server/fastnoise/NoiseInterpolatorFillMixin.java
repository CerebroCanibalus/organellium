// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuCornerCache;

/**
 * [DELTA] W-GPU G3c-wire: sirve las esquinas del interpolador desde la cache GPU.
 *
 * <p>Target: {@code NoiseChunk$NoiseInterpolator.fillArray(double[], ContextProvider)}.
 * Vanilla llama este metodo desde {@code fillSlice} para calcular TODAS las esquinas
 * de celda del chunk (el hot path del NOISE phase). Si el driver GPU tiene la tabla,
 * llenamos el array bit-exacto y cancelamos; si no, vanilla corre intacto.
 *
 * <p>NO intercepa el caso fillingCell (muestreo trilerp per-bloque): ese camino
 * usa los slices ya servidos y debe seguir siendo 100% vanilla.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.NoiseChunk$NoiseInterpolator")
public abstract class NoiseInterpolatorFillMixin {

    // =========================================================================
    // TECHO (2026-10-18): costo BRUTO de las esquinas = tiempo DENTRO de fillArray,
    // que es la evaluacion de las density functions del arbol. Es el TECHO REAL del
    // offload a GPU: por bien implementada que este, no se puede ahorrar mas que este
    // compartir del fill. NO depende de nuestra implementacion (lo que si media el A/B
    // del productor era el efecto NETO, contaminado por 2 hilos + GPU compartida).
    //
    // Un par de nanoTime por COLUMNA (~50 por chunk), no por bloque (~98k): eso era el
    // landmine que actuaba de barrera del JIT. Costo despreciable.
    // El estado vive en la cache (OrganelliumGpuCornerCache.noteCornerTime) para no
    // referenciar una clase-mixin desde codigo de produccion.
    // =========================================================================
    private static final ThreadLocal<long[]> CORNER_T0 = ThreadLocal.withInitial(() -> new long[1]);

    // =========================================================================
    // RESOLUCION UNICA POR INTERPOLADOR (2026-10-18, handoff)
    // =========================================================================
    // Medido: fillArray se llama ~1.384 VECES POR CHUNK. Resolver el `Compiled` en cada
    // llamada costaba un lookup sobre `SIGS` (WeakHashMap SINCRONIZADO = monitor global con
    // 6 threads) 1.384 veces por chunk EN LA RUTA CRITICA. El interpolador vive por
    // (chunk, arbol) => una resolucion por objeto alcanza: ~11 por chunk.
    //
    // `resolved` distingue "no intente" de "intente y no habia" (el kernel se compila
    // ASINCRONO: los primeros chunks resuelven antes de READY y caen a vanilla; los chunks
    // siguientes ya tienen su propio interpolador y si aciertan).
    @org.spongepowered.asm.mixin.Unique
    private Object organellium$compiled;
    @org.spongepowered.asm.mixin.Unique
    private boolean organellium$compiledResolved;

    @Inject(
            method = "fillArray([DLnet/minecraft/world/level/levelgen/DensityFunction$ContextProvider;)V",
            at = @At("HEAD")
    )
    private void organellium$cornerTimerStart(double[] array,
                                              DensityFunction.ContextProvider provider,
                                              CallbackInfo ci) {
        CORNER_T0.get()[0] = System.nanoTime();
    }

    @Inject(
            method = "fillArray([DLnet/minecraft/world/level/levelgen/DensityFunction$ContextProvider;)V",
            at = @At("RETURN")
    )
    private void organellium$cornerTimerStop(double[] array,
                                             DensityFunction.ContextProvider provider,
                                             CallbackInfo ci) {
        long[] t = CORNER_T0.get();
        if (t[0] != 0L) {
            OrganelliumGpuCornerCache.noteCornerTime(organellium$compiled, System.nanoTime() - t[0]);
            t[0] = 0L;
        }
    }

    @Inject(
            method = "fillArray([DLnet/minecraft/world/level/levelgen/DensityFunction$ContextProvider;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void organellium$gpuCornerFill(double[] array,
                                           DensityFunction.ContextProvider provider,
                                           CallbackInfo ci) {
        if (array == null) {
            return;
        }
        // [DELTA] (2026-10-21) I0: UN SOLO DUENO DEL FILL. Con el coral encendido, este camino
        // (las esquinas del arbol real por GPU: 1,4-3 s por region, dentro del MISMO pool de 2
        // hilos que el coral) es el SEGUNDO dueno: pide el arbol real, satura el pool y deja a
        // los 5 fillers del coral sin turno (medido: `miss: sin-lattice=623`, `coral chunks=0
        // porCpu=625`). Con el coral apagado (default) esto es exactamente lo de antes.
        if (team.visceral.organellium.worldgen.corazon.OrganelliumCoralEnganche.ACTIVO) {
            return;
        }
        // UNA resolucion por interpolador (ver cabecera): NO por columna.
        if (!organellium$compiledResolved) {
            organellium$compiled = OrganelliumGpuCornerCache.compiledForInterpolator(this);
            organellium$compiledResolved = true;
        }
        long t0 = System.nanoTime();
        if (organellium$compiled != null
                && OrganelliumGpuCornerCache.tryFillCorners(this, array, provider,
                        organellium$compiled)) {
            // Costo de SUSTITUIR (lookup + copia del array). Antes invisible: el cancel
            // saltea el RETURN y el contador de esquinas no lo ve.
            OrganelliumGpuCornerCache.noteServeTime(System.nanoTime() - t0);
            ci.cancel();
        }
    }
}
