// [DELTA] Organellium (2026-09-11) - Module: neoforge
// FASE 2.6.1 — CheckedThreadLocalRandom wiring (replaces C2ME random_instances/MixinWorld).
//
// Innovation vs C2ME: C2ME wraps vanilla LocalRandom and CRASHES on off-thread access.
// Our CheckedThreadLocalRandom is opt-in (default OFF) so production runs are zero-overhead
// and never crash. When `cyt.threadcheck=true` is set, vanilla random access asserts the
// current thread is in the worldgen-safe whitelist.
package team.visceral.organellium.impl.mixin.features.worldgen_threading;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.worldgen_threading.RandomProxyFactory;

/**
 * Wraps the vanilla {@code Level.random} field so every call to a random method first
 * passes through {@code CheckedThreadLocalRandom.assertThreadSafe()}. When detection is
 * disabled (production default), this mixin is a no-op at the call site (the wrapper
 * delegates without asserting).
 *
 * <p><b>Approach</b>: We hook the end of the Level constructor and replace the
 * {@code random} field with our asserting proxy. The proxy delegates to the original
 * vanilla RandomSource for bit generation (zero bit-exact risk) and asserts thread
 * safety before each delegation.</p>
 *
 * <p><b>Innovation vs C2ME</b>: C2ME replaces {@code Random.create()} with
 * {@code new CheckedThreadLocalRandom(seed, ...)} which extends LocalRandom and
 * either crashes or falls back to a ThreadLocal random on off-thread access. This
 * is invasive (touches the bitstream on fallback) and crashes the server by default.</p>
 *
 * <p>Our approach: wrap, don't replace. The proxy is transparent to all callers
 * (vanilla keeps calling random methods), the bitstream is preserved bit-exactly,
 * and detection is opt-in (zero overhead in production).</p>
 */
@Mixin(Level.class)
public abstract class MixinLevel {

    @Shadow
    @Mutable
    private RandomSource random;

    /**
     * Replace the vanilla random with our asserting proxy at the end of Level
     * construction. The proxy delegates bit-for-bit to the original (no bitstream
     * changes) but adds a thread-safety assertion before each delegation.
     *
     * <p>The {@code @Inject} at TAIL fires after the constructor body has
     * assigned {@code this.random}, so we can swap it safely.</p>
     */
    @Inject(method = "<init>", at = @At("TAIL"))
    private void organellium$wrapRandom(CallbackInfo ci) {
        RandomSource original = this.random;
        RandomSource wrapped = RandomProxyFactory.wrapIfDetectionEnabled(original);
        if (wrapped != original) {
            this.random = wrapped;
        }
    }
}
