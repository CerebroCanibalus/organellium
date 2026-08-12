package team.visceral.cytoplasm.profiling;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link MixinRuntimeSampler} handler attribution.
 * Invariants: only handler frames with the mod prefix are attributed; samples without
 * handlers are counted in totals but not attributed; reset clears everything.
 */
class MixinRuntimeSamplerTest {

    @Test
    void attributesHandlerToMod() {
        var sampler = new MixinRuntimeSampler("team.visceral.organellium");
        sampler.consumeSample(
                "net.minecraft.server.MinecraftServer.tick",
                "team.visceral.organellium.impl.mixin.core.ServerMixin.organellium$onTick");
        assertEquals(1, sampler.totalSamples());
        assertEquals(1, sampler.modsBySamples().get(0).getValue());
        assertEquals(100.0, sampler.modShare("team.visceral.organellium"), 0.01);
        assertEquals("organellium$onTick", sampler.topHandlers(5).get(0).getKey());
    }

    @Test
    void nonHandlerFramesNotAttributedToAnyMod() {
        var sampler = new MixinRuntimeSampler("team.visceral.organellium");
        sampler.consumeSample(
                "net.minecraft.world.level.chunk.ChunkStatus.tick",
                "net.minecraft.util.SimplePackedArray.get");
        assertEquals(1, sampler.totalSamples());
        assertTrue(sampler.modsBySamples().isEmpty());
    }

    @Test
    void modShareIsRelativeToTotal() {
        var sampler = new MixinRuntimeSampler("team.visceral.organellium");
        sampler.consumeSample("team.visceral.organellium.impl.mixin.X.XMixin.organellium$a");
        sampler.consumeSample("team.visceral.organellium.impl.mixin.X.XMixin.organellium$b");
        sampler.consumeSample("net.minecraft.server.MinecraftServer.tick"); // non-handler
        assertEquals(3, sampler.totalSamples());
        assertEquals(2, sampler.modsBySamples().get(0).getValue());
        assertEquals(66.6, sampler.modShare("team.visceral.organellium"), 0.1);
    }

    @Test
    void resetClearsEverything() {
        var sampler = new MixinRuntimeSampler("team.visceral.organellium");
        sampler.consumeSample("team.visceral.organellium.impl.mixin.X.XMixin.organellium$a");
        sampler.reset();
        assertEquals(0, sampler.totalSamples());
        assertTrue(sampler.modsBySamples().isEmpty());
    }

    @Test
    void reportIsHumanReadable() {
        var sampler = new MixinRuntimeSampler("team.visceral.organellium");
        sampler.consumeSample("team.visceral.organellium.impl.mixin.X.XMixin.organellium$a");
        String report = sampler.report(3);
        assertTrue(report.contains("Mixin runtime attribution"));
        assertTrue(report.contains("organellium$a"));
    }
}
