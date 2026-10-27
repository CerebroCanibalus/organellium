// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// SONDA: compila las cotas de celda y CUENTA cuantas celdas se saltearian. NO saltea nada.
//
// Flag: `organellium.fill.cellbounds.probe` (sonda, no feature: comportamiento identico a vanilla).
// Con la sonda apagada, el mixin ni se aplica.
//
// COMO SE ENGANCHA (verificado en el extract, no supuesto):
//   - `initializeForFirstCellX()` corre UNA vez por chunk (y resetea `interpolationCounter`):
//     compilar ahi las cotas. Los `cellCaches` ya existen (se construyen en el ctor).
//   - `selectCellYZ(cellY, cellZ)` corre una vez por celda: evaluar las cotas y contar.
// ⊘ `beginCellSorting(solidAllowed)` NO existe en 1.21.1 (era API de 1.20.1): por eso la compilacion
// se cuelga de `initializeForFirstCellX` y no de un bracket de "cell sorting".
//
// LA UNION MANDA: un chunk puede tener VARIOS `CacheAllInCell` y `selectCellYZ` los llena a TODOS
// (`for (CacheAllInCell c : cellCaches) c.noiseFiller.fillArray(...)`). Saltear la celda solo es
// VALIDO si TODOS coinciden en el mismo veredicto: si uno queda desconocido, su `values` quedaria
// con datos de OTRA celda => terreno corrupto. Por eso la decision es un AND, no un OR.
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.cellbounds.CellBounds;
import team.visceral.organellium.worldgen.cellbounds.CellBoundsTelemetry;
import team.visceral.organellium.worldgen.cellbounds.ICacheAllInCell;

import java.util.List;

@Mixin(NoiseChunk.class)
public abstract class CellBoundsProbeMixin {

    @Shadow @Final private List<?> cellCaches;
    @Shadow @Final private Blender blender;
    @Shadow private int cellWidth;
    @Shadow private int cellHeight;
    @Shadow private int cellNoiseMinY;
    @Shadow private int firstCellZ;
    @Shadow private int cellStartBlockX;

    /** Un nodo por `CacheAllInCell`. Vacio = nada que evaluar. */
    @Unique
    private CellBounds.Node[] organellium$bounds;

    @Inject(method = "initializeForFirstCellX", at = @At("HEAD"))
    private void organellium$compile(CallbackInfo ci) {
        final boolean emptyBlender = this.blender == Blender.empty();
        final List<?> caches = this.cellCaches;
        if (caches == null || caches.isEmpty()) {
            this.organellium$bounds = null;
            return;
        }
        final CellBounds.Node[] nodes = new CellBounds.Node[caches.size()];
        int compiled = 0;
        int unrecognized = 0;
        for (int i = 0; i < caches.size(); i++) {
            final Object cache = caches.get(i);
            if (!(cache instanceof ICacheAllInCell accessor)) {
                // No es un cache que podamos leer: el duck no matcheo (el mixin no se aplico) o el
                // tipo no es el esperado. Es una causa DISTINTA de "la hoja no se maneja".
                unrecognized++;
                continue;
            }
            final DensityFunction root = accessor.organellium$noiseFiller();
            nodes[i] = CellBounds.compile(root, this.cellWidth, this.cellHeight, emptyBlender);
            if (nodes[i] != null) {
                compiled++;
            }
        }
        this.organellium$bounds = nodes;
        CellBoundsTelemetry.chunk(caches.size(), compiled, unrecognized);
    }

    @Inject(method = "selectCellYZ", at = @At("HEAD"))
    private void organellium$count(int cellY, int cellZ, CallbackInfo ci) {
        final CellBounds.Node[] nodes = this.organellium$bounds;
        if (nodes == null || nodes.length == 0) {
            return;
        }
        final int minY = (cellY + this.cellNoiseMinY) * this.cellHeight;
        final int minZ = (this.firstCellZ + cellZ) * this.cellWidth;
        final int minX = this.cellStartBlockX;

        boolean allAir = true;
        boolean allSolid = true;
        for (final CellBounds.Node node : nodes) {
            if (node == null) {
                // Un cache sin cotas: su `values` no se puede predecir => la celda NO es salteable.
                allAir = false;
                allSolid = false;
                break;
            }
            node.eval(cellY, cellZ, minX, minY, minZ);
            if (node.hi >= -CellBounds.MARGIN) {
                allAir = false;
            }
            if (node.lo <= CellBounds.MARGIN) {
                allSolid = false;
            }
        }
        final boolean decisive = allAir || allSolid;
        CellBoundsTelemetry.cell(decisive, allAir, allSolid);
        CellBoundsTelemetry.maybeReport();
    }
}
