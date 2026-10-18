// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// EL SALTEO: salta celdas que las cotas PRUEBAN uniformes, en vez de evaluarlas.
// ORIGEN: FastChunkGen (Misanthropy) / C2ME (ishland), MIT. Flag: `organellium.fill.cellbounds`.
//
// QUE EVITA: `selectCellYZ` hace `for (CacheAllInCell c : cellCaches) c.noiseFiller.fillArray(...)` y
// ese `noiseFiller` es el ARBOL ENTERO => evalua la densidad punto por punto, una vez por celda.
// Medido: **22,0% del fill**. Medido con la sonda: **82,4% de las celdas tienen veredicto**
// (60,4% aire + 22,0% solido) => el techo del ahorro es grande.
//
// ⊘ SIN `@Overwrite` DE `doFill` (a diferencia del original): vanilla filtra `if (blockstate != AIR)`
// en su propio loop. Devolviendo AIRE desde `getInterpolatedState()` en la celda salteada, la celda no
// escribe NADA y los heightmaps quedan intactos, sin tocar el loop de fill.
//
// ★ LANDMINE #1 - LOS CONTADORES. `CacheOnce` y `CacheAllInCell` KEYEAN en `interpolationCounter` y
// `arrayInterpolationCounter` (extract, NoiseChunk.java:562-586). Si el salteo no los avanza EXACTAMENTE
// como vanilla, los caches devuelven el valor de OTRA celda: **corrupcion silenciosa** (plausible, sin
// crash). Vanilla en `selectCellYZ`: `arrayInterpolationCounter += 2` y, por bloque,
// `interpolationCounter++` en `updateForZ` => una celda de width*width*height bloques aporta
// `width*width*height`. Por eso se replica `width*width*height` de una.
//
// Solo se saltea el modo AIRE, y ADEMAS con la prueba del acuifero (`allHighAir`): densidad negativa
// = aire por densidad, pero bajo el nivel freatico el acuifero puede meter AGUA. El modo SOLID existe
// en el original pero NO se implementa aca: necesita el chequeo de vetas (sin el, escribiria piedra
// donde vanilla pone mena) (o_O)
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.cellbounds.CellBounds;
import team.visceral.organellium.worldgen.cellbounds.CellBoundsTelemetry;
import team.visceral.organellium.worldgen.cellbounds.ICacheAllInCell;
import team.visceral.organellium.worldgen.cellbounds.IHighAir;

import java.util.List;

@Mixin(NoiseChunk.class)
public abstract class CellBoundsSkipMixin implements team.visceral.organellium.worldgen.cellbounds.ICellSortState {

    @Unique
    private static final boolean ORGANELLIUM$ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.fill.cellbounds", "false"));

    @Shadow @Final private List<?> cellCaches;
    @Shadow @Final private Blender blender;
    @Shadow private int cellWidth;
    @Shadow private int cellHeight;
    @Shadow private int cellNoiseMinY;
    @Shadow private int firstCellZ;
    @Shadow private int cellStartBlockX;
    @Shadow private int cellStartBlockY;
    @Shadow private int cellStartBlockZ;
    @Shadow private boolean fillingCell;
    @Shadow private long interpolationCounter;
    @Shadow private long arrayInterpolationCounter;

    @Shadow
    public abstract Aquifer aquifer();

    @Unique private CellBounds.Node[] organellium$bounds;
    /** true mientras se recorre una celda salteada: `getInterpolatedState` devuelve AIRE. */
    @Unique private boolean organellium$skipping;
    /** Modo de la celda actual: NORMAL / AIR / SOLID. Lo consume `doFill` (mixin aparte). */
    @Unique private int organellium$cellMode = team.visceral.organellium.worldgen.cellbounds.ICellSortState.NORMAL;

    @Override
    public int organellium$cellMode() {
        return this.organellium$cellMode;
    }

    @Override
    public void organellium$setCellMode(int mode) {
        this.organellium$cellMode = mode;
    }

    @Inject(method = "initializeForFirstCellX", at = @At("HEAD"))
    private void organellium$compile(CallbackInfo ci) {
        if (!ORGANELLIUM$ENABLED) {
            this.organellium$bounds = null;
            return;
        }
        final List<?> caches = this.cellCaches;
        if (caches == null || caches.isEmpty()) {
            this.organellium$bounds = null;
            return;
        }
        final boolean emptyBlender = this.blender == Blender.empty();
        final CellBounds.Node[] nodes = new CellBounds.Node[caches.size()];
        for (int i = 0; i < caches.size(); i++) {
            if (caches.get(i) instanceof ICacheAllInCell accessor) {
                nodes[i] = CellBounds.compile(accessor.organellium$noiseFiller(),
                        this.cellWidth, this.cellHeight, emptyBlender);
            }
        }
        this.organellium$bounds = nodes;
        // Reporte periodico desde ACÁ (una vez por chunk): los contadores del salteo viven en la
        // telemetria, pero si nadie la manda a imprimir el numero nunca aparece — y "paridad perfecta"
        // es igual de consistente con "salteo 60%" que con "no salteo NADA".
        CellBoundsTelemetry.maybeReport();
    }

    @Inject(method = "selectCellYZ", at = @At("HEAD"), cancellable = true)
    private void organellium$skipCell(int cellY, int cellZ, CallbackInfo ci) {
        this.organellium$skipping = false;
        this.organellium$cellMode = team.visceral.organellium.worldgen.cellbounds.ICellSortState.NORMAL;
        final CellBounds.Node[] nodes = this.organellium$bounds;
        if (nodes == null || nodes.length == 0) {
            return;
        }
        CellBoundsTelemetry.skipAttempted();

        final int minY = (cellY + this.cellNoiseMinY) * this.cellHeight;
        final int minZ = (this.firstCellZ + cellZ) * this.cellWidth;
        final int minX = this.cellStartBlockX;

        // AND sobre TODOS los caches: si uno queda desconocido (o no es aire), su `values` quedaria con
        // datos de otra celda.
        boolean allAir = true;
        for (final CellBounds.Node node : nodes) {
            if (node == null) {
                return;
            }
            node.eval(cellY, cellZ, minX, minY, minZ);
            if (node.hi >= -CellBounds.MARGIN) {
                return; // no probado "todo aire"
            }
        }

        // Prueba del acuifero: sin esto, una celda sobre el nivel freatico... o BAJO el, se confundiria.
        if (!(this.aquifer() instanceof IHighAir high)) {
            return;
        }
        if (!high.organellium$allHighAir(minX, minY, minZ, this.cellWidth, this.cellHeight)) {
            return;
        }

        // ---- SALTEAR: replicar EXACTAMENTE el estado que vanilla deja en selectCellYZ ----
        this.fillingCell = true;
        this.cellStartBlockY = minY;
        this.cellStartBlockZ = minZ;
        this.arrayInterpolationCounter += 2;                                   // vanilla: ++ antes y despues
        this.interpolationCounter += (long) this.cellWidth * this.cellWidth * this.cellHeight;
        this.fillingCell = false;
        // El flag del acuifero, como lo dejaria vanilla en el ultimo bloque de la celda.
        high.organellium$skippedCell(false, minX + this.cellWidth - 1, minY, minZ + this.cellWidth - 1);

        this.organellium$skipping = true;
        this.organellium$cellMode = team.visceral.organellium.worldgen.cellbounds.ICellSortState.AIR;
        CellBoundsTelemetry.skipDone();
        ci.cancel();
    }

    /**
     * La celda salteada se reporta como AIRE. Vanilla filtra `if (state != AIR)` => no escribe nada y
     * los heightmaps quedan intactos. No hace falta tocar el loop de fill.
     */
    @Inject(method = "getInterpolatedState", at = @At("HEAD"), cancellable = true)
    private void organellium$airForSkipped(CallbackInfoReturnable<BlockState> cir) {
        if (this.organellium$skipping) {
            cir.setReturnValue(Blocks.AIR.defaultBlockState());
        }
    }
}
