// [DELTA]
package team.visceral.organellium.impl.server.surface;

import net.minecraft.world.level.block.state.BlockState;

/**
 * Bytecode compilado de un arbol de reglas de superficie (ARBOL FUENTE,
 * ver ADR 0007 seccion de reactivacion 2026-10-07: nunca el arbol applied).
 *
 * <p>Contiene un array de int donde cada int es una instruccion:
 * {@code (opcode << 24) | (arg1 << 12) | arg2}. El interprete ejecuta este
 * bytecode con un loop {@code while} + {@code switch} ajustado, sin dispatch
 * virtual ni allocaciones.</p>
 *
 * <p><b>Pools</b>: {@code blockStates} = estados de bloque (OP_BLOCK);
 * {@code constants} = pool heterogeneo de parametros de condiciones (biomes
 * predicate, anchors, umbrales, gradients...). Ambos son SOLO-LECTURA en eval;
 * se llenan UNA vez en compile (cero allocs en el hot path).</p>
 *
 * <p>Ver ADR 0007 para el diseno completo.</p>
 */
public final class CompiledSurfaceRule {

    private final int[] bytecode;
    private final BlockState[] blockStates;
    private final Object[] constants;

    public CompiledSurfaceRule(int[] bytecode, java.util.List<BlockState> blockStates,
                               java.util.List<Object> constants) {
        this.bytecode = bytecode;
        this.blockStates = blockStates.toArray(new BlockState[0]);
        this.constants = constants.toArray(new Object[0]);
    }

    /**
     * Ejecuta el bytecode compilado para un bloque dado.
     *
     * @param x coordenada X del bloque
     * @param y coordenada Y del bloque
     * @param z coordenada Z del bloque
     * @param ctx contexto de evaluacion (bioma, ruido, etc.)
     * @return el estado de bloque resultante, o {@code null} si ninguna regla aplica
     */
    public BlockState tryApply(int x, int y, int z, SurfaceEvalContext ctx) {
        return SurfaceRuleInterpreter.execute(bytecode, blockStates, constants, x, y, z, ctx);
    }

    public int[] bytecode() {
        return bytecode;
    }

    public BlockState[] blockStates() {
        return blockStates;
    }

    public Object[] constants() {
        return constants;
    }
}
