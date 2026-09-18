// [DELTA] Organellium (2026-09-11) - Module: neoforge
// FASE 2.6.1 — WorldGenRegion (Mojang = C2ME's ChunkRegion) P0 threading fixes.
//
// Two P0 fixes ported from C2ME's c2me-fixes-worldgen-threading-issues/mixin/threading/MixinChunkRegion.java
// and c2me-fixes-worldgen-threading-issues/mixin/threading_detections/readonly_protection/MixinChunkRegion.java,
// adapted to Mojang mappings (WorldGenRegion in 1.21.1).
//
// Bug 1 (destroyBlock drops): During parallel worldgen, two chunks may "break" the same block
//   (cross-feature decoration, vines/coral touching a boundary block). With drop=true, vanilla
//   spawns ItemEntity and tries to access block entity state, which is NOT thread-safe.
//   C2ME fix: force drop=false. We do the same but only when motor is enabled.
//
// Bug 2 (far chunk tick): A feature that calls getBlockTicks() or getFluidTicks() on a position
//   outside the 8-chunk region (e.g., vines extending into a chunk that hasn't been generated yet)
//   will throw IllegalStateException in vanilla. C2ME fix: wrap method to return empty scheduler.
//   We do the same.
package team.visceral.organellium.impl.mixin.features.worldgen_threading;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelTickAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.impl.server.EngineConfig;
import team.visceral.organellium.impl.server.worldgen_threading.EmptyTickSchedulers;

@Mixin(WorldGenRegion.class)
public abstract class MixinWorldGenRegion {

    /**
     * FASE 2.6.1 — Bug 1: force {@code drop=false} during worldgen to prevent
     * ItemEntity leaks from cross-chunk breakBlock calls. Only when motor is active
     * (otherwise we don't touch vanilla behavior at all).
     *
     * <p>C2ME approach: always drop=false. We add gating so vanilla behavior is
     * preserved when {@code -Dorganellium.motor.enabled=false} (the default).</p>
     */
    @ModifyVariable(method = "destroyBlock", at = @At("HEAD"), index = 2, argsOnly = true)
    private boolean organellium$preventDropsDuringWorldgen(boolean drop) {
        if (!EngineConfig.motorEnabled()) {
            return drop;
        }
        // Force drop=false to avoid ItemEntity spawns during parallel generation.
        // Item drops in worldgen are an MC bug (designed for survival gameplay, not parallel gen).
        return false;
    }

    /**
     * FASE 2.6.1 — Bug 2: when getBlockTicks() is called for a position outside
     * the 8-chunk region, vanilla throws ISE. We wrap the returned tick access
     * with a forgiving variant that catches the ISE and returns safe defaults.
     *
     * <p><b>FIX 2026-09-18 (crash real en cliente)</b>: esto estaba en
     * {@code @At("HEAD")} leyendo {@code cir.getReturnValue()} — en HEAD el
     * retorno SIEMPRE es null, asi que se envolvia null y el primer
     * {@code schedule()} real (SpringFeature en el overworld) reventaba con
     * {@code NPE: this.delegate is null}. Latente en gametest (mundo void sin
     * springs); reproducido al habilitar el motor en un cliente real. Ahora
     * {@code @At("RETURN")} envuelve el valor real ({@code this.blockTicks}).</p>
     */
    @Inject(method = "getBlockTicks", at = @At("RETURN"), cancellable = true)
    private void organellium$wrapBlockTicks(CallbackInfoReturnable<LevelTickAccess<Block>> cir) {
        if (!EngineConfig.motorEnabled()) {
            return;
        }
        LevelTickAccess<Block> original = cir.getReturnValue();
        cir.setReturnValue(EmptyTickSchedulers.wrap(original));
    }

    @Inject(method = "getFluidTicks", at = @At("RETURN"), cancellable = true)
    private void organellium$wrapFluidTicks(CallbackInfoReturnable<LevelTickAccess<Fluid>> cir) {
        if (!EngineConfig.motorEnabled()) {
            return;
        }
        LevelTickAccess<Fluid> original = cir.getReturnValue();
        cir.setReturnValue(EmptyTickSchedulers.wrap(original));
    }
}
