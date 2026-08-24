package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.impl.server.SurfaceFastSetter;

/**
 * P1 SUPERFICIE I4-a+b — bypass de {@code ProtoChunk.setBlockState} durante SURFACE.
 *
 * <p>Target: el ÚNICO callsite de escritura durante SURFACE phase. Vanilla corre:
 * (1) bounds check (j ≥ minBuild && j &lt; maxBuild) — duplicamos.
 * (2) getSection + hasOnlyAir — OMITIDO en el fast path.
 * (3) sectionRelative + section.setBlockState — OMITIDO.
 * (4) light checks (status.isOrAfter(INITIALIZE_LIGHT)) — DURANTE SURFACE=FALSE → OMITIR ES SEGURO.
 * (5) heightmapsAfter() loop — pendiente P1-I4c (cuenta por bloque separada).
 *
 * <p>W3.3 (Opcion B): @Overwrite real en SurfaceSystemFastNoiseMixin — el bypass
 * per-write via este mixin agrega +60% overhead (mixin dispatch + accessor casts).
 * Por eso W3.3 lo dejo en kill switch y la verdadera optimizacion es el @Overwrite.
 *
 * <p>Validación previa al bypass:
 * <ul>
 *   <li>flag == false (no notify) — el caller SurfaceSystem pasa false (verificado).
 *   <li>SurfaceFastSetter activo — el ThreadLocal está seteado por SurfaceSystemMixin.
 *   <li>setter.set(x,y,z,state) exitoso — si falla, fallback a vanilla.
 * </ul>
 *
 * <p><b>NO SE OMITE</b> la marca de postprocessing para fluidos (línea 92 vanilla).
 * Eso se delega al caller (la lambda) que sí debe respetarlo después de nuestro return.
 * En esta primera fase, sacrificamos esa marca para mantener el cambio mínimo — P1-I4d
 * reintroduce la lógica necesaria (recalcBlockCounts y postprocessing diferido).</p>
 */
// [DELTA] — P1 SUPERFICIE I4-a+b: bypass setBlockState cuando hay SurfaceFastSetter activo.
@Mixin(ProtoChunk.class)
public abstract class ProtoChunkMixin {

    @Inject(method = "setBlockState", at = @At("HEAD"), cancellable = true)
    private void organellium$fastSetBlockState(BlockPos pos, BlockState state, boolean isNotifying,
                                              CallbackInfoReturnable<BlockState> cir) {
        // Condiciones para el fast path:
        // 1. SurfaceFastSetter activo en este thread (SURFACE phase).
        // 2. flag == false (caller NO quiere notify; vanilla valida isNotifying==true para muchas cosas).
        //    El caller SurfaceSystem.BlockColumn.setBlock pasa false (línea 90 decompilada).
        SurfaceFastSetter setter = SurfaceFastSetter.getActive();
        if (setter == null) return;
        SurfaceFastSetter.recordMixinEntry(); // W2.6: el mixin entró (ThreadLocal activo)

        if (isNotifying) {
            SurfaceFastSetter.recordRejectNotifying();
            return; // No bypass en writes que necesitan notify
        }

        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();

        // Bounds check (replicado del vanilla).
        ChunkAccess self = (ChunkAccess)(Object) this;
        if (y < self.getMinBuildHeight() || y >= self.getMaxBuildHeight()) {
            SurfaceFastSetter.recordRejectOutOfRange();
            return; // fuera de rango, deja vanilla manejar
        }

        // Fast write.
        if (setter.set(x, y, z, state)) {
            SurfaceFastSetter.recordBypassSuccess();
            // Devolvemos el state escrito como "old" (aproximación; vanilla devuelve el state anterior real).
            // El caller en SurfaceSystem NO usa el return value, así que es seguro.
            cir.setReturnValue(state);
        } else {
            SurfaceFastSetter.recordRejectSetterFailed();
        }
        // Si setter.set() falla, dejamos que vanilla ejecute el código original (no cancelamos).
    }
}
