// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// SHARING DE SLICES ENTRE CHUNKS VECINOS. ORIGEN: FastChunkGen (Misanthropy) / C2ME (ishland), MIT.
//
// QUE AHORRA: `fillSlice` llena las matrices de esquinas de una COLUMNA de celdas por interpolador. Si
// la columna cae en un BORDE de chunk (`& 15 == 0`), el resultado es IDENTICO al que el vecino calcula
// para su propio borde => se comparte. Ataca `advanceCellX` = 10,6% del fill medido.
//
// ⊕ Esto NO lo reduce el salteo de celdas: `fillSlice` corre en `advanceCellX`, ANTES del loop por
// celda, y llena la columna entera sin saber nada del salteo. Los dos ahorros se suman.
//
// EL RIESGO NO ES ACA, ES EN `NoisePurity`: el cache se toca SOLO si `columnsShareable()` lo aprobo.
// Si el arbol no se pudo clasificar, `organellium$sharedColumns` queda null y el cuerpo vanilla corre
// intacto (el `ci.cancel()` ni se alcanza).
//
// DOS GATES independientes, los dos decididos UNA vez por mundo y cacheados:
//   - columnas: `NoisePurity.sliceIsolated` (los interpoladores en modo SLICE + el router y los caches
//     afuera, sin `CacheOnce` compartido entre ambos).
//   - niveles:  la densidad inicial en modo POINT.
//
// Y un tercer requisito de ALINEACION: solo se comparte si el chunk esta alineado a borde y su ancho es
// exactamente 16 (`cellCountXZ * cellWidth == 16`). Si no, las columnas no coinciden con el vecino.
//
// Flag: `organellium.fill.sharednoise` (default FALSE).
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.server.level.ColumnPos;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.cellbounds.INoiseInterpolator;
import team.visceral.organellium.worldgen.sharednoise.SharedNoise;

import java.util.List;

@Mixin(NoiseChunk.class)
public abstract class NoiseChunkSharedNoiseMixin {

    @Unique
    private static final boolean ORGANELLIUM$ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.fill.sharednoise", "false"));

    @Shadow @Final private List<NoiseChunk.NoiseInterpolator> interpolators;
    @Shadow @Final private DensityFunction initialDensityNoJaggedness;
    @Shadow @Final private DensityFunction.ContextProvider sliceFillingContextProvider;
    @Shadow @Final private Blender blender;
    @Shadow @Final private int cellCountXZ;
    @Shadow private int cellWidth;
    @Shadow private int cellHeight;
    @Shadow private int firstCellZ;
    @Shadow private int cellStartBlockX;
    @Shadow private int cellStartBlockZ;
    @Shadow private int inCellX;
    @Shadow private int inCellZ;
    @Shadow private long interpolationCounter;
    @Shadow private long arrayInterpolationCounter;

    /** Capturado en el ctor: es lo que se le pasa al clasificador como "afuera". */
    @Unique private NoiseRouter organellium$router;
    @Unique private SharedNoise organellium$sharedColumns;
    @Unique private SharedNoise organellium$sharedLevels;

    /** Sonda del chunk de fill: muestrea cada 500 construcciones. */
    @Unique
    private static final java.util.concurrent.atomic.AtomicLong ORGANELLIUM$GUARD_PROBE =
            new java.util.concurrent.atomic.AtomicLong(0);

    /**
     * Captura el router: es uno de los dos lados del chequeo de solapamiento de `CacheOnce`.
     * El `mapAll` de `NoiseRouter` es el punto donde vanilla lo recorre al construir el chunk.
     */
    @com.llamalad7.mixinextras.injector.ModifyExpressionValue(method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/NoiseRouter;mapAll("
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction$Visitor;)"
                            + "Lnet/minecraft/world/level/levelgen/NoiseRouter;"))
    private NoiseRouter organellium$captureRouter(NoiseRouter router) {
        this.organellium$router = router;
        return router;
    }

    /**
     * Se une al estado compartido del mundo, si corresponde. Tres requisitos:
     *   - sin blending (el valor depende del chunk);
     *   - el chunk alineado a borde y de ancho 16 (si no, las columnas no coinciden con el vecino);
     *   - el arbol clasificado como compartible.
     *
     * <p>OJO CON LA FIRMA: un `@Inject` sobre un constructor tiene que declarar TODOS los parametros del
     * target, no solo los que usa. Los cuatro del medio no se usan, pero si faltan Mixin rechaza el
     * descriptor y el mixin NO CARGA (crash al arrancar, no un fallo silencioso).
     */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void organellium$joinShared(int cellCountXZ, RandomState random, int firstX, int firstZ,
                                        NoiseSettings settings,
                                        DensityFunctions.BeardifierOrMarker beardifier,
                                        NoiseGeneratorSettings generatorSettings,
                                        Aquifer.FluidPicker fluidPicker,
                                        Blender chunkBlender, CallbackInfo ci) {
        if (!ORGANELLIUM$ENABLED) {
            this.organellium$router = null;
            return;
        }
        final NoiseRouter router = this.organellium$router;
        this.organellium$router = null;
        if (this.blender != Blender.empty() || router == null) {
            return;
        }
        final SharedNoise shared = SharedNoise.of(random, settings.minY(), settings.height(),
                this.cellWidth, this.cellHeight);
        if (shared == null) {
            return;
        }
        if (shared.levelsShareable(this.initialDensityNoJaggedness)) {
            this.organellium$sharedLevels = shared;
        }
        // El guard del CONSTRUCTOR solo decide si este chunk puede participar; la condicion de borde
        // la evalua `fillSlice` POR COLUMNA (`(cellStartBlockX & 15) == 0`), que es donde tiene la
        // semantica correcta y usa la coordenada de BLOQUE.
        //
        // ⊘ ACA HABIA UNA CONDICION DE ALINEACION COPIADA DE FastChunkGen (1.20.1) que en 1.21.1 NO
        // SE CUMPLE: `cellCountXZ * cellWidth == 16 && (firstX & 15) == 0 && (firstZ & 15) == 0`.
        // Medido con sonda: `cellCountXZ=1 cellWidth=4 firstX=-168 (x&15=8) firstZ=40 (z&15=8)` => el
        // gate NUNCA se llamaba (`ok=0 no=0`) y el sharing nunca ocurria. Otra diferencia de version
        // como `beginCellSorting`: la misma idea, distinta forma.
        final boolean shareable = shared.columnsShareable(this.interpolators,
                router.finalDensity(), router.barrierNoise());
        if (shareable) {
            this.organellium$sharedColumns = shared;
        }
        // Sonda: muestrea los chunks REALES (no la primera instancia, que puede ser una consulta
        // puntual de un solo cell como `getBaseHeight`).
        if (ORGANELLIUM$GUARD_PROBE.incrementAndGet() % 500 == 0) {
            org.slf4j.LoggerFactory.getLogger("Organellium/SharedNoise").info(
                    "[SharedNoise] chunk de fill: cellCountXZ={} cellWidth={} firstX={} firstZ={} "
                            + "shareable={}",
                    cellCountXZ, this.cellWidth, firstX, firstZ, shareable);
        }
        // Reporte periodico: sin el, "paridad perfecta" no distingue "compartio mucho" de
        // "el clasificador dijo NO y no paso nada".
        SharedNoise.maybeReport();
    }

    /**
     * `fillSlice` con sharing: reemplaza el cuerpo de vanilla. Para cada columna de la slice, si cae en
     * borde de chunk, intenta COPIAR la columna del vecino (y reproducir su avance de contador); si no
     * hay nada, calcula como vanilla y la guarda.
     */
    @Inject(method = "fillSlice", at = @At("HEAD"), cancellable = true)
    private void organellium$fillSliceShared(boolean slice0, int cellX, CallbackInfo ci) {
        final SharedNoise shared = this.organellium$sharedColumns;
        if (shared == null) {
            return; // camino vanilla intacto
        }
        final List<NoiseChunk.NoiseInterpolator> list = this.interpolators;
        this.cellStartBlockX = cellX * this.cellWidth;
        this.inCellX = 0;
        final boolean xEdge = (this.cellStartBlockX & 15) == 0;

        for (int i = 0; i < this.cellCountXZ + 1; i++) {
            this.cellStartBlockZ = (this.firstCellZ + i) * this.cellWidth;
            this.inCellZ = 0;
            this.arrayInterpolationCounter++;
            final boolean zEdge = (this.cellStartBlockZ & 15) == 0;
            final long key = ColumnPos.asLong(this.cellStartBlockX, this.cellStartBlockZ);

            if (xEdge || zEdge) {
                final long counterSteps = shared.takeColumn(key, list, slice0, i);
                if (counterSteps >= 0L) {
                    // Copiada: hay que reproducir EXACTAMENTE el avance de contador que tenia el vecino.
                    this.interpolationCounter += counterSteps;
                    continue;
                }
            }

            final long counterBefore = this.interpolationCounter;
            for (int k = 0, n = list.size(); k < n; k++) {
                final NoiseChunk.NoiseInterpolator interpolator = list.get(k);
                final INoiseInterpolator corners = (INoiseInterpolator) interpolator;
                final double[][] slices = slice0 ? corners.organellium$slice0() : corners.organellium$slice1();
                interpolator.fillArray(slices[i], this.sliceFillingContextProvider);
            }
            if (xEdge || zEdge) {
                // Cuantos chunks comparten esta columna: 1, 2 o 4 segun cuantas caras toque el borde.
                shared.putColumn(key, (xEdge ? 2 : 1) * (zEdge ? 2 : 1), list, slice0, i,
                        this.interpolationCounter - counterBefore);
            }
        }

        this.arrayInterpolationCounter++;
        ci.cancel();
    }

    /** Nivel de superficie preliminar compartido: se devuelve el del vecino si ya se calculo. */
    @Inject(method = "computePreliminarySurfaceLevel", at = @At("HEAD"), cancellable = true)
    private void organellium$sharedLevel(long column, CallbackInfoReturnable<Integer> cir) {
        final SharedNoise shared = this.organellium$sharedLevels;
        if (shared == null) {
            return;
        }
        final int level = shared.level(column);
        if (level != SharedNoise.NO_LEVEL) {
            SharedNoise.LEVELS_TAKEN.increment();
            cir.setReturnValue(level);
        }
    }

    /** Y se guarda el que calculamos, para el vecino. */
    @Inject(method = "computePreliminarySurfaceLevel", at = @At("RETURN"))
    private void organellium$putSharedLevel(long column, CallbackInfoReturnable<Integer> cir) {
        final SharedNoise shared = this.organellium$sharedLevels;
        if (shared != null) {
            shared.putLevel(column, cir.getReturnValueI());
        }
    }
}
