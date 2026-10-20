// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.network.PlayerChunkSender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.ExponentialMovingAverage;

/**
 * W-SMOOTH — Suaviza la tasa de envío de chunks al client.
 *
 * <p>En vanilla, los chunks llegan en ráfagas cuando terminan de generar →
 * frame drops. Usa EMA del pending count para suavizar la tasa de envío.</p>
 *
 * <p>Adaptado de C2ME smoothChunkSendingRate (Ishland, MIT).
 * Kill switch: -Dorganellium.smoothSending=false.</p>
 *
 * <p><b>[DELTA] 2026-10-20 - default = TRUE (el del auto-config)</b>: decia
 * {@code Boolean.getBoolean(...)} (ausente = FALSE) mientras el auto-config
 * ({@code config/organellium-engine.properties}) lo pone en true y lo aplica en runtime ⇒
 * en el JAR INSTALADO el suavizado estaba ON y en DEV OFF (=> dev != jar).
 * El default vive en el CODIGO; el Gradle solo reenvia con {@code orNull}.
 * Auditoria: {@code scripts/audit_flag_defaults.py}.</p>
 */
@Mixin(PlayerChunkSender.class)
public class SmoothChunkSendingMixin {

    @Unique
    private static final boolean ORG_SMOOTH_ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.smoothSending", "true"));

    @Unique
    private ExponentialMovingAverage organellium$ema;

    @Unique
    private int organellium$lastTickSent;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void organellium$onInit(boolean bl, CallbackInfo ci) {
        if (!ORG_SMOOTH_ENABLED) return;
        // EMA: τ_rise=10s (suave subida), τ_fall=4s (rápida bajada)
        this.organellium$ema = new ExponentialMovingAverage(1.0 / 20.0, 10.0, 4.0);
        this.organellium$lastTickSent = 0;
    }

    /**
     * Cada tick, alimentar el EMA con el conteo de pending chunks.
     * El target de envío es ema / 10.0 chunks/tick.
     */
    @Inject(method = "sendNextChunks", at = @At("HEAD"))
    private void organellium$onTickHead(net.minecraft.server.level.ServerPlayer player, CallbackInfo ci) {
        if (!ORG_SMOOTH_ENABLED || organellium$ema == null) return;

        try {
            // Leer pendingChunks size
            var pendingField = PlayerChunkSender.class.getDeclaredField("pendingChunks");
            pendingField.setAccessible(true);
            var pendingChunks = (it.unimi.dsi.fastutil.longs.LongSet) pendingField.get(this);
            if (pendingChunks != null) {
                organellium$ema.onTick(pendingChunks.size());
            }

            // Redirigir desiredChunksPerTick al valor suavizado
            var rateField = PlayerChunkSender.class.getDeclaredField("desiredChunksPerTick");
            rateField.setAccessible(true);

            double targetRate = organellium$ema.getCurrent() / 10.0;
            float clamped = (float) Math.max(0.01F, Math.min(64.0F, targetRate));
            rateField.setFloat(this, clamped);

            organellium$lastTickSent = 0;
        } catch (Exception ignored) {
        }
    }
}
