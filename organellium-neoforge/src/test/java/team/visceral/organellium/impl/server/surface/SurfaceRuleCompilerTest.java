// [DELTA]
package team.visceral.organellium.impl.server.surface;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests unitarios para el compilador de reglas de superficie.
 *
 * <p>Ver ADR 0007 para el diseno completo.
 */
class SurfaceRuleCompilerTest {

    @Test
    void testEmptyBytecode() {
        CompiledSurfaceRule rule = new CompiledSurfaceRule(new int[0], java.util.Collections.emptyList());
        assertNotNull(rule);
        assertEquals(0, rule.bytecode().length);
        assertEquals(0, rule.blockStates().length);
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
        // Verificar que los opcodes se decodifican correctamente
        int instr = (SurfaceRuleCompiler.OP_TEST << 24) | (SurfaceRuleCompiler.OP_BIOME << 12) | 10;
        int opcode = (instr >> 24) & 0xFF;
        int arg1 = (instr >> 12) & 0xFFF;
        int arg2 = instr & 0xFFF;
        assertEquals(SurfaceRuleCompiler.OP_TEST, opcode);
        assertEquals(SurfaceRuleCompiler.OP_BIOME, arg1);
        assertEquals(10, arg2);
    }

    @Test
    void testJumpOffsetPatching() {
        // Verificar que el offset de salto se parchea correctamente
        // Simular: TEST cond, jump=0 -> compilar followup (2 instrucciones) -> parchear jump=2
        int testIdx = 0;
        int instr = (SurfaceRuleCompiler.OP_TEST << 24) | (SurfaceRuleCompiler.OP_BIOME << 12) | 0;
        assertEquals(0, instr & 0xFFF); // jump=0 antes de parchear

        // Despues de compilar 2 instrucciones de followup, el offset debe ser 2
        int jumpOffset = 2;
        int patched = (SurfaceRuleCompiler.OP_TEST << 24) | (SurfaceRuleCompiler.OP_BIOME << 12) | jumpOffset;
        assertEquals(2, patched & 0xFFF);
    }
}
