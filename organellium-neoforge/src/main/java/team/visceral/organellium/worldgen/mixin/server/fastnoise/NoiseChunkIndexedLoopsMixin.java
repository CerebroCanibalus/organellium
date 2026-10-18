// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// LOOPS INDEXADOS en `updateForY/X/Z`. ORIGEN: FastChunkGen (Misanthropy), MIT.
//
// QUE EVITA: vanilla usa `this.interpolators.forEach(interpolator -> interpolator.updateForY(y))`.
// La lambda CAPTURA `y` => es una instancia nueva por llamada, y estos metodos se llaman **por bloque**:
// 98.304 bloques x 3 metodos por chunk. Medido por nosotros: `updateForY/X` = **6,3% del fill**.
//
// POR QUE ES BIT-EXACTO: mismo orden de iteracion (indice creciente = el mismo de `forEach` sobre una
// List), mismo `updateForY/X/Z` por elemento, mismos campos actualizados antes del loop. No se cambia
// ni un valor: solo la forma de recorrer (o_O)
//
// `@Inject` HEAD + cancel en vez de `@Overwrite` por la misma razon que en el resto del modulo: el
// cuerpo vanilla queda intacto y la intervencion es reversible con el flag.
//
// Flag: `organellium.fill.indexedloops` (default FALSE hasta medir).
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(NoiseChunk.class)
public abstract class NoiseChunkIndexedLoopsMixin {

    @Unique
    private static final boolean ORGANELLIUM$ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.fill.indexedloops", "false"));

    @Shadow @Final private List<NoiseChunk.NoiseInterpolator> interpolators;
    @Shadow private int inCellX;
    @Shadow private int inCellY;
    @Shadow private int inCellZ;
    @Shadow private int cellStartBlockX;
    @Shadow private int cellStartBlockY;
    @Shadow private int cellStartBlockZ;
    @Shadow private long interpolationCounter;

    @Inject(method = "updateForY", at = @At("HEAD"), cancellable = true)
    private void organellium$updateForYIndexed(int blockY, double y, CallbackInfo ci) {
        if (!ORGANELLIUM$ENABLED) {
            return;
        }
        this.inCellY = blockY - this.cellStartBlockY;
        // Capacidad leida UNA vez: la lista no cambia durante el fill.
        final List<NoiseChunk.NoiseInterpolator> list = this.interpolators;
        for (int i = 0, n = list.size(); i < n; i++) {
            list.get(i).updateForY(y);
        }
        ci.cancel();
    }

    @Inject(method = "updateForX", at = @At("HEAD"), cancellable = true)
    private void organellium$updateForXIndexed(int blockX, double x, CallbackInfo ci) {
        if (!ORGANELLIUM$ENABLED) {
            return;
        }
        this.inCellX = blockX - this.cellStartBlockX;
        final List<NoiseChunk.NoiseInterpolator> list = this.interpolators;
        for (int i = 0, n = list.size(); i < n; i++) {
            list.get(i).updateForX(x);
        }
        ci.cancel();
    }

    @Inject(method = "updateForZ", at = @At("HEAD"), cancellable = true)
    private void organellium$updateForZIndexed(int blockZ, double z, CallbackInfo ci) {
        if (!ORGANELLIUM$ENABLED) {
            return;
        }
        this.inCellZ = blockZ - this.cellStartBlockZ;
        // OJO: vanilla incrementa el contador ACÁ (es el que keyean los CacheOnce). No moverlo.
        this.interpolationCounter++;
        final List<NoiseChunk.NoiseInterpolator> list = this.interpolators;
        for (int i = 0, n = list.size(); i < n; i++) {
            list.get(i).updateForZ(z);
        }
        ci.cancel();
    }
}
