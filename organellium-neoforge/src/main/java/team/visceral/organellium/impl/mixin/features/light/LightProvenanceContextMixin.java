// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.light;

import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.lighting.SkyLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.light.LightProvenance;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * [DELTA] LUX-1.G0 - pone el CONTEXTO de procedencia al entrar a cada callee de
 * {@code SkyLightEngine} (los unicos que encolan nodos de cielo):
 *
 * <ul>
 *   <li>{@code propagateLightSources} -> CTX_SEEDING (edges del seeding);</li>
 *   <li>{@code propagateIncrease} -> CTX_FLOOD_INC (flood interno del BFS);</li>
 *   <li>{@code propagateDecrease} -> CTX_FLOOD_DEC;</li>
 *   <li>{@code propagateFromEmptySections} -> CTX_EMPTY_SECTIONS (anidado bajo
 *       increase/decrease);</li>
 *   <li>{@code checkNode} -> CTX_CHECK (ediciones);</li>
 *   <li>{@code updateSourcesInColumn} -> CTX_SOURCES (anidado bajo checkNode).</li>
 * </ul>
 *
 * <p>{@code removeSourcesBelow}/{@code addSourcesAbove} solo se llaman desde
 * {@code updateSourcesInColumn} -> heredan CTX_SOURCES sin inyectar. El block engine
 * nunca pasa por aqui -> sus enqueues caen en CTX_NONE (reportado como other/block).</p>
 *
 * <p><b>Patron de restore</b>: cada metodo tiene SU pila ThreadLocal y en HEAD hace
 * {@code stack.push(push(ctx))} y en RETURN {@code pop(stack.pop())} - restore del
 * valor PREVIO con reentrancia segura (los anidamientos checkNode->sources y
 * flood->empty lo exigen; uniforme para todos = razonamiento simple). Patron
 * equivalente al save/restore de las sondas W4.0.</p>
 *
 * <p><b>Por que @Inject en CALLEES y no en callers</b>: el callee captura TODOS los
 * caminos (incluida la ejecucion del @Overwrite de LUX-1.1 si skySeeding esta ON: la
 * inyeccion se aplica al metodo fusionado).</p>
 *
 * <p><b>Kill switch</b>: MixinPlugin con {@code organellium.lux.skyProbe} (OFF = ni un
 * byte se reescribe). La salida es la linea {@code PROVENANCE} de [LightStats].</p>
 */
@Mixin(SkyLightEngine.class)
public abstract class LightProvenanceContextMixin {

    @Unique
    private static final ThreadLocal<Deque<Integer>> ORG_SEEDING_STACK =
            ThreadLocal.withInitial(ArrayDeque::new);
    @Unique
    private static final ThreadLocal<Deque<Integer>> ORG_FLOOD_INC_STACK =
            ThreadLocal.withInitial(ArrayDeque::new);
    @Unique
    private static final ThreadLocal<Deque<Integer>> ORG_FLOOD_DEC_STACK =
            ThreadLocal.withInitial(ArrayDeque::new);
    @Unique
    private static final ThreadLocal<Deque<Integer>> ORG_EMPTY_STACK =
            ThreadLocal.withInitial(ArrayDeque::new);
    @Unique
    private static final ThreadLocal<Deque<Integer>> ORG_CHECK_STACK =
            ThreadLocal.withInitial(ArrayDeque::new);
    @Unique
    private static final ThreadLocal<Deque<Integer>> ORG_SOURCES_STACK =
            ThreadLocal.withInitial(ArrayDeque::new);

    @Inject(method = "propagateLightSources", at = @At("HEAD"))
    private void organellium$ctxSeeding(ChunkPos pos, CallbackInfo ci) {
        ORG_SEEDING_STACK.get().push(LightProvenance.push(LightProvenance.CTX_SEEDING));
    }

    @Inject(method = "propagateLightSources", at = @At("RETURN"))
    private void organellium$popSeeding(ChunkPos pos, CallbackInfo ci) {
        LightProvenance.pop(ORG_SEEDING_STACK.get().pop());
    }

    @Inject(method = "propagateIncrease", at = @At("HEAD"))
    private void organellium$ctxFloodInc(long pos, long entry, int level, CallbackInfo ci) {
        ORG_FLOOD_INC_STACK.get().push(LightProvenance.push(LightProvenance.CTX_FLOOD_INC));
    }

    @Inject(method = "propagateIncrease", at = @At("RETURN"))
    private void organellium$popFloodInc(long pos, long entry, int level, CallbackInfo ci) {
        LightProvenance.pop(ORG_FLOOD_INC_STACK.get().pop());
    }

    @Inject(method = "propagateDecrease", at = @At("HEAD"))
    private void organellium$ctxFloodDec(long pos, long entry, CallbackInfo ci) {
        ORG_FLOOD_DEC_STACK.get().push(LightProvenance.push(LightProvenance.CTX_FLOOD_DEC));
    }

    @Inject(method = "propagateDecrease", at = @At("RETURN"))
    private void organellium$popFloodDec(long pos, long entry, CallbackInfo ci) {
        LightProvenance.pop(ORG_FLOOD_DEC_STACK.get().pop());
    }

    @Inject(method = "propagateFromEmptySections", at = @At("HEAD"))
    private void organellium$ctxEmpty(long pos, Direction direction, int level,
                                      boolean bool, int levelFrom, CallbackInfo ci) {
        ORG_EMPTY_STACK.get().push(LightProvenance.push(LightProvenance.CTX_EMPTY_SECTIONS));
    }

    @Inject(method = "propagateFromEmptySections", at = @At("RETURN"))
    private void organellium$popEmpty(long pos, Direction direction, int level,
                                      boolean bool, int levelFrom, CallbackInfo ci) {
        LightProvenance.pop(ORG_EMPTY_STACK.get().pop());
    }

    @Inject(method = "checkNode", at = @At("HEAD"))
    private void organellium$ctxCheck(long pos, CallbackInfo ci) {
        ORG_CHECK_STACK.get().push(LightProvenance.push(LightProvenance.CTX_CHECK));
    }

    @Inject(method = "checkNode", at = @At("RETURN"))
    private void organellium$popCheck(long pos, CallbackInfo ci) {
        LightProvenance.pop(ORG_CHECK_STACK.get().pop());
    }

    @Inject(method = "updateSourcesInColumn", at = @At("HEAD"))
    private void organellium$ctxSources(int x, int z, int sectionY, CallbackInfo ci) {
        ORG_SOURCES_STACK.get().push(LightProvenance.push(LightProvenance.CTX_SOURCES));
    }

    @Inject(method = "updateSourcesInColumn", at = @At("RETURN"))
    private void organellium$popSources(int x, int z, int sectionY, CallbackInfo ci) {
        LightProvenance.pop(ORG_SOURCES_STACK.get().pop());
    }
}
