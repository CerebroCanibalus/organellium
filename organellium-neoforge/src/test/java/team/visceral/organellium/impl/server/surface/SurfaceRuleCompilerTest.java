// [DELTA]
package team.visceral.organellium.impl.server.surface;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests unitarios para el compilador de reglas de superficie (R1.a).
 *
 * <p>Ver ADR 0007 para el diseno completo.</p>
 */
class SurfaceRuleCompilerTest {

    /**
     * Bootstrap ANTES de tocar SurfaceRules/VerticalAnchor: su cadena de
     * clinit (YConditionSource.CODEC -> VerticalAnchor -> DimensionType ->
     * IntProvider) llega a BuiltInRegistries y SIN bootstrap la envenena
     * PERMANENTEMENTE ("Not bootstrapped") - cascada: toda la suite GPU que
     * llama Bootstrap.despues muere. (Leccion 2026-10-07.)
     */
    @org.junit.jupiter.api.BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    private static final ResourceKey<Biome> PLAINS =
            ResourceKey.create(Registries.BIOME, ResourceLocation.withDefaultNamespace("plains"));
    private static final ResourceKey<Biome> DESERT =
            ResourceKey.create(Registries.BIOME, ResourceLocation.withDefaultNamespace("desert"));

    @Test
    void testEmptyBytecode() {
        CompiledSurfaceRule rule = new CompiledSurfaceRule(
                new int[0], Collections.emptyList(), Collections.emptyList());
        assertNotNull(rule);
        assertEquals(0, rule.bytecode().length);
        assertEquals(0, rule.blockStates().length);
        assertEquals(0, rule.constants().length);
    }

    @Test
    void testOpcodeEncoding() {
        // Verificar que los opcodes se codifican correctamente
        int instr = (SurfaceRuleCompiler.OP_BLOCK << 24) | (5 << 12) | 0;
        assertEquals(SurfaceRuleCompiler.OP_BLOCK, (instr >> 24) & 0xFF);
        assertEquals(5, (instr >> 12) & 0xFFF);
        assertEquals(0, instr & 0xFFF);
    }

    @Test
    void testOpcodeDecoding() {
        // Verificar que los opcodes se decodifican correctamente (ISA nueva)
        int instr = (SurfaceRuleCompiler.OP_TESTP << 24)
                | (((SurfaceRuleCompiler.OP_BIOME << 1) | 1) << 12) | 10;
        int opcode = (instr >> 24) & 0xFF;
        int arg1 = (instr >> 12) & 0xFFF;
        int arg2 = instr & 0xFFF;
        assertEquals(SurfaceRuleCompiler.OP_TESTP, opcode);
        assertEquals(SurfaceRuleCompiler.OP_BIOME, arg1 >> 1); // condId
        assertEquals(1, arg1 & 1);                             // invert
        assertEquals(10, arg2);                                // pool
    }

    @Test
    void testCompileWalkSourceTree() {
        // sequence(ifTrue(isBiome(PLAINS), state(STONE))) -> compila sin null,
        // con TESTP + JZ parcheado (offset=1) + BLOCK.
        SurfaceRules.RuleSource src = SurfaceRules.sequence(
                SurfaceRules.ifTrue(
                        SurfaceRules.isBiome(PLAINS),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())));
        CompiledSurfaceRule rule = SurfaceRuleCompiler.compile(src);
        assertNotNull(rule, "compile debe producir bytecode para fuentes conocidas");
        int[] code = rule.bytecode();
        assertTrue(code.length >= 5, "seq + testp + jz + block esperado, got " + code.length);
        assertEquals(SurfaceRuleCompiler.OP_SEQ_START, (code[0] >> 24) & 0xFF);
        assertEquals(SurfaceRuleCompiler.OP_TESTP, (code[1] >> 24) & 0xFF);
        assertEquals(SurfaceRuleCompiler.OP_JZ, (code[2] >> 24) & 0xFF);
        // JZ parcheado: offset = followupLen = 1 (el BLOCK)
        assertEquals(1, code[2] & 0xFFF, "JZ debe saltar 1 instruccion (el BLOCK)");
        assertEquals(SurfaceRuleCompiler.OP_BLOCK, (code[3] >> 24) & 0xFF);
        assertEquals(1, rule.blockStates().length);
        assertEquals(1, rule.constants().length);
    }

    @Test
    void testCompileFailClosedOnUnknownSource() {
        // Un RuleSource desconocido (clase custom de mod) -> null, jamas
        // placeholder silencioso. Proxy: RuleSource NO es funcional (codec()
        // abstract) y Context/SurfaceRule son protected -> no se puede
        // implementar anonimamente desde aca; el proxy si (sin nombrar tipos).
        SurfaceRules.RuleSource unknown = (SurfaceRules.RuleSource)
                java.lang.reflect.Proxy.newProxyInstance(
                        SurfaceRules.RuleSource.class.getClassLoader(),
                        new Class<?>[]{SurfaceRules.RuleSource.class},
                        (proxy, method, args) -> null);
        assertNull(SurfaceRuleCompiler.compile(unknown),
                "fuente desconocida debe abortar (fail-closed)");
    }

    @Test
    void testEvalYCheckTrueAndFalse() {
        // Round-trip de la ISA nueva con yBlockCheck(absolute(64), 0):
        // fake ctx: surfaceDepth=0, stoneDepthAbove=0 -> cond = y >= 64.
        SurfaceRules.RuleSource src = SurfaceRules.sequence(
                SurfaceRules.ifTrue(
                        SurfaceRules.yBlockCheck(
                                net.minecraft.world.level.levelgen.VerticalAnchor.absolute(64), 0),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())));
        CompiledSurfaceRule rule = SurfaceRuleCompiler.compile(src);
        assertNotNull(rule);

        BlockState stone = Blocks.STONE.defaultBlockState();
        assertSame(stone, rule.tryApply(0, 64, 0, fakeCtx()), "y=64 >= 64 -> STONE");
        assertNull(rule.tryApply(0, 63, 0, fakeCtx()), "y=63 < 64 -> sin match (JZ salta)");
    }

    @Test
    void testEvalNestedNotFoldsInvertBit() {
        // not(yBlockCheck(absolute(64))) -> invert=1: y>=64 -> null; y<64 -> STONE.
        SurfaceRules.RuleSource src = SurfaceRules.sequence(
                SurfaceRules.ifTrue(
                        SurfaceRules.not(SurfaceRules.yBlockCheck(
                                net.minecraft.world.level.levelgen.VerticalAnchor.absolute(64), 0)),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())));
        CompiledSurfaceRule rule = SurfaceRuleCompiler.compile(src);
        assertNotNull(rule);
        assertNull(rule.tryApply(0, 64, 0, fakeCtx()), "invert: y>=64 no matchea");
        assertSame(Blocks.STONE.defaultBlockState(),
                rule.tryApply(0, 63, 0, fakeCtx()), "invert: y<64 matchea");
    }

    @Test
    void testEvalSequenceFallsThroughToNextTest() {
        // Secuencia de 2 tests: el primero falla -> cae al segundo (los SEQ_END
        // internos son no-ops; no devuelven null prematuro).
        SurfaceRules.RuleSource src = SurfaceRules.sequence(
                SurfaceRules.ifTrue(
                        SurfaceRules.yBlockCheck(
                                net.minecraft.world.level.levelgen.VerticalAnchor.absolute(100), 0),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())),
                SurfaceRules.ifTrue(
                        SurfaceRules.yBlockCheck(
                                net.minecraft.world.level.levelgen.VerticalAnchor.absolute(64), 0),
                        SurfaceRules.state(Blocks.DIRT.defaultBlockState())));
        CompiledSurfaceRule rule = SurfaceRuleCompiler.compile(src);
        assertNotNull(rule);
        assertSame(Blocks.DIRT.defaultBlockState(), rule.tryApply(0, 70, 0, fakeCtx()),
                "primer test falla -> segundo test aplica DIRT");
        assertNull(rule.tryApply(0, 50, 0, fakeCtx()), "ambos fallan -> null");
    }

    // ------------------------------------------------------------------

    @Test
    void testCompileAllConditionSources() {
        // Walk de TODAS las familias de condiciones del overworld (lado fuente):
        // si alguna fallara -> compile=null (fail-closed) y el assertNotNull
        // revienta aqui, no en runtime.
        SurfaceRules.RuleSource src = SurfaceRules.sequence(
                SurfaceRules.ifTrue(SurfaceRules.hole(),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())),
                SurfaceRules.ifTrue(SurfaceRules.steep(),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())),
                SurfaceRules.ifTrue(SurfaceRules.temperature(),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())),
                SurfaceRules.ifTrue(SurfaceRules.abovePreliminarySurface(),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())),
                SurfaceRules.ifTrue(SurfaceRules.not(SurfaceRules.hole()),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())),
                SurfaceRules.ifTrue(SurfaceRules.isBiome(PLAINS),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())),
                SurfaceRules.ifTrue(
                        SurfaceRules.yBlockCheck(
                                net.minecraft.world.level.levelgen.VerticalAnchor.absolute(0), 0),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())),
                SurfaceRules.ifTrue(
                        SurfaceRules.waterBlockCheck(0, 0),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())),
                SurfaceRules.ifTrue(
                        SurfaceRules.stoneDepthCheck(0, false, 0,
                                net.minecraft.world.level.levelgen.placement.CaveSurface.FLOOR),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())),
                SurfaceRules.ifTrue(
                        SurfaceRules.noiseCondition(
                                net.minecraft.resources.ResourceKey.create(
                                        net.minecraft.core.registries.Registries.NOISE,
                                        ResourceLocation.withDefaultNamespace("temperature")),
                                -0.5, 0.5),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())),
                SurfaceRules.ifTrue(
                        SurfaceRules.verticalGradient("minecraft:bedrock_floor",
                                net.minecraft.world.level.levelgen.VerticalAnchor.bottom(),
                                net.minecraft.world.level.levelgen.VerticalAnchor.aboveBottom(5)),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())));
        CompiledSurfaceRule rule = SurfaceRuleCompiler.compile(src);
        assertNotNull(rule, "todas las familias de condiciones deben compilar");
        assertTrue(rule.bytecode().length > 20, "bytecode esperado no vacio");
    }

    @Test
    void testEvalHole() {
        // Context.HoleCondition: surfaceDepth <= 0.
        SurfaceRules.RuleSource src = SurfaceRules.sequence(
                SurfaceRules.ifTrue(SurfaceRules.hole(),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())));
        CompiledSurfaceRule rule = SurfaceRuleCompiler.compile(src);
        assertNotNull(rule);

        SurfaceEvalContext ctx = fakeCtx();
        ctx.surfaceDepth = 0;
        assertSame(Blocks.STONE.defaultBlockState(), rule.tryApply(0, 64, 0, ctx),
                "surfaceDepth=0 -> hole -> STONE");
        ctx.surfaceDepth = 1;
        assertNull(rule.tryApply(0, 64, 0, ctx), "surfaceDepth=1 -> no hole");
    }

    @Test
    void testEvalSteep() {
        // Context.SteepMaterialCondition: pendiente >= 4 en el eje Z vecino.
        SurfaceRules.RuleSource src = SurfaceRules.sequence(
                SurfaceRules.ifTrue(SurfaceRules.steep(),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState())));
        CompiledSurfaceRule rule = SurfaceRuleCompiler.compile(src);
        assertNotNull(rule);

        // Rampa: z>=1 sube 4 -> h2 - h1 = 4 -> steep.
        SurfaceEvalContext ramp = ctxWithHeight((x, z) -> z >= 1 ? 64 : 60);
        assertSame(Blocks.STONE.defaultBlockState(), rule.tryApply(0, 64, 0, ramp),
                "pendiente 4 -> steep -> STONE");
        // Plano: todas iguales -> no steep.
        SurfaceEvalContext flat = ctxWithHeight((x, z) -> 64);
        assertNull(rule.tryApply(0, 64, 0, flat), "plano -> no steep");
    }

    // ------------------------------------------------------------------

    /** Contexto con getHeight custom (para STEEP). */
    private static SurfaceEvalContext ctxWithHeight(java.util.function.IntBinaryOperator h) {
        return new SurfaceEvalContext(new SurfaceEvalContext.SurfaceSystemRef() {
            @Override public int getSurfaceDepth(int x, int z) { return 0; }
            @Override public double getSurfaceSecondary(int x, int z) { return 0.0; }
            @Override public Holder<Biome> getBiome(int x, int y, int z) { return null; }
            @Override public int getHeight(int x, int z) { return h.applyAsInt(x, z); }
            @Override public BlockState getDefaultBlock() { return Blocks.STONE.defaultBlockState(); }
            @Override public int getSeaLevel() { return 63; }
        }, null, null);
    }

    /** Contexto de eval fake default (sin bioma/ruido: condiciones de campos). */
    private static SurfaceEvalContext fakeCtx() {
        // Sin updateXZ: computeMinSurfaceLevel necesita noiseChunk (null aca);
        // los campos default (0) bastan para y/water/stonedepth.
        return new SurfaceEvalContext(new SurfaceEvalContext.SurfaceSystemRef() {
            @Override public int getSurfaceDepth(int x, int z) { return 0; }
            @Override public double getSurfaceSecondary(int x, int z) { return 0.0; }
            @Override public Holder<Biome> getBiome(int x, int y, int z) { return null; }
            @Override public int getHeight(int x, int z) { return 64; }
            @Override public BlockState getDefaultBlock() { return Blocks.STONE.defaultBlockState(); }
            @Override public int getSeaLevel() { return 63; }
        }, null, null);
    }
}
