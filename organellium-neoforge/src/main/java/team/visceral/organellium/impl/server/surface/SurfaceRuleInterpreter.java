// [DELTA]
package team.visceral.organellium.impl.server.surface;

import java.util.function.Predicate;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Interprete de bytecode de reglas de superficie (ARBOL FUENTE compilado).
 *
 * <p>Ejecuta el bytecode con un loop {@code while} + {@code switch} ajustado.
 * Sin dispatch virtual, sin allocaciones, sin {@code Suppliers.memoize}, sin
 * {@code LazyCondition} (Bug 2 del ADR 0007: recomputar siempre da el MISMO
 * resultado que el cache de vanilla para las condiciones vanilla - el cache es
 * solo rendimiento).</p>
 *
 * <p><b>ISA R1.a</b> (ver SurfaceRuleCompiler): SEQ_START/END = no-ops (las
 * secuencias van aplanadas: el primer BLOCK que matchea retorna), TESTP pone
 * el acumulador, JZ salta el followup si {@code !acc}, BLOCK retorna el estado.</p>
 *
 * <p><b>R1.b (2026-10-07)</b>: TODAS las condiciones portadas con la semantica
 * exacta del extract: STONE_DEPTH/WATER/YCHECK/NOISE/VGRAD/STEEP/TEMP +
 * HOLE/ABOVE_PRELIM verificados contra los computes de Context. Paridad de
 * EVAL de NOISE/VGRAD/TEMP/ABOVE_PRELIM = R2 gametests (necesitan
 * RandomState/Biome/NoiseChunk reales); unit-testeados: biome/stonedepth/
 * water/ycheck/hole/steep. Queda fail-loud: OP_BANDLANDS + opcodes/conds
 * desconocidos (el flag sigue OFF).</p>
 *
 * <p>Ver ADR 0007 para el diseno completo.</p>
 */
public final class SurfaceRuleInterpreter {

    /**
     * Trace de puertas (solo organellium.surface.parityProbe=true): registra
     * cada TESTP (condId=resultado) de la evaluacion en curso. Lo consume el
     * probe del mixin al ver una divergencia -> nombra la condicion exacta
     * (bug estructural = trace con false pero BLOCK igual; semantico = trace
     * todo true y un valor de contexto sospechoso).
     */
    public static final boolean PROBE_TRACE =
            Boolean.getBoolean("organellium.surface.parityProbe");

    private static final ThreadLocal<StringBuilder> TRACE = ThreadLocal.withInitial(StringBuilder::new);

    /** Devuelve y limpia el trace de la ultima evaluacion de este hilo. */
    public static String consumeTrace() {
        StringBuilder sb = TRACE.get();
        String s = sb.toString();
        sb.setLength(0);
        return s;
    }

    private SurfaceRuleInterpreter() {}

    /**
     * Ejecuta el bytecode compilado para un bloque dado.
     *
     * @return el estado de bloque resultante, o {@code null} si ninguna regla aplica
     */
    public static BlockState execute(
        int[] bytecode, BlockState[] blockStates, Object[] constants,
        int x, int y, int z,
        SurfaceEvalContext ctx
    ) {
        int pc = 0;
        int len = bytecode.length;
        boolean acc = false;
        if (PROBE_TRACE) {
            TRACE.get().setLength(0);
        }
        // Sincronizar posicion en el contexto (vanilla: context.blockY por
        // posicion; los callers "clasicos" seteaban los campos a mano, pero
        // tryApply(x,y,z) debe ser autocontenido).
        ctx.blockX = x;
        ctx.blockY = y;
        ctx.blockZ = z;

        while (pc < len) {
            int instr = bytecode[pc];
            int opcode = (instr >> 24) & 0xFF;
            int arg1 = (instr >> 12) & 0xFFF;
            int arg2 = instr & 0xFFF;

            switch (opcode) {
                case SurfaceRuleCompiler.OP_SEQ_START:
                case SurfaceRuleCompiler.OP_SEQ_END: {
                    // Marcadores: las secuencias se aplanan inline.
                    pc++;
                    break;
                }
                case SurfaceRuleCompiler.OP_TESTP: {
                    int condId = arg1 >> 1;
                    int invert = arg1 & 1;
                    boolean raw = evaluateCondition(condId, arg2, constants, x, y, z, ctx);
                    acc = invert == 1 ? !raw : raw;
                    if (PROBE_TRACE) {
                        TRACE.get().append(condId).append('=').append(acc ? 1 : 0)
                                .append(invert == 1 ? 'N' : '.').append(' ');
                    }
                    pc++;
                    break;
                }
                case SurfaceRuleCompiler.OP_JZ: {
                    if (acc) {
                        pc++;
                    } else {
                        pc += arg2 + 1;
                    }
                    break;
                }
                case SurfaceRuleCompiler.OP_BLOCK: {
                    if (arg1 >= 0 && arg1 < blockStates.length) {
                        return blockStates[arg1];
                    }
                    return null;
                }
                case SurfaceRuleCompiler.OP_BANDLANDS: {
                    throw new UnsupportedOperationException(
                            "I1 R1.b: OP_BANDLANDS sin implementar (eval)");
                }
                default: {
                    throw new UnsupportedOperationException(
                            "I1: opcode desconocido " + opcode + " en pc=" + pc);
                }
            }
        }

        // Fin de programa sin match = ninguna regla aplica (como vanilla).
        return null;
    }

    private static boolean evaluateCondition(
        int condId, int poolIdx, Object[] constants,
        int x, int y, int z, SurfaceEvalContext ctx
    ) {
        switch (condId) {
            case SurfaceRuleCompiler.OP_BIOME: {
                @SuppressWarnings("unchecked")
                Predicate<ResourceKey<Biome>> pred =
                        (Predicate<ResourceKey<Biome>>) constants[poolIdx];
                var key = ctx.getBiome().unwrapKey();
                return key.isPresent() && pred.test(key.get());
            }
            case SurfaceRuleCompiler.OP_STONE_DEPTH: {
                // Extract StoneDepthCheck.compute (exacto, 2026-10-07):
                // i = ceiling ? stoneDepthBelow : stoneDepthAbove
                // j = addSurfaceDepth ? surfaceDepth : 0
                // k = range==0 ? 0 : Mth.map(surfaceSecondary, -1, 1, 0, range)
                // return i <= 1 + offset + j + k
                Object[] p = (Object[]) constants[poolIdx];
                int offset = (Integer) p[0];
                boolean addSurfaceDepth = (Boolean) p[1];
                int range = (Integer) p[2];
                net.minecraft.world.level.levelgen.placement.CaveSurface surfaceType =
                        (net.minecraft.world.level.levelgen.placement.CaveSurface) p[3];
                int i = surfaceType == net.minecraft.world.level.levelgen.placement.CaveSurface.CEILING
                        ? ctx.stoneDepthBelow : ctx.stoneDepthAbove;
                int j = addSurfaceDepth ? ctx.surfaceDepth : 0;
                int k = range == 0 ? 0
                        : (int) net.minecraft.util.Mth.map(ctx.surfaceSecondary,
                                -1.0, 1.0, 0.0, (double) range);
                return i <= 1 + offset + j + k;
            }
            case SurfaceRuleCompiler.OP_WATER: {
                // Extract WaterConditionSource.compute (exacto, 2026-10-07).
                Object[] p = (Object[]) constants[poolIdx];
                int offset = (Integer) p[0];
                int mult = (Integer) p[1];
                boolean add = (Boolean) p[2];
                return ctx.waterHeight == Integer.MIN_VALUE
                        || y + (add ? ctx.stoneDepthAbove : 0)
                                >= ctx.waterHeight + offset + ctx.surfaceDepth * mult;
            }
            case SurfaceRuleCompiler.OP_YCHECK: {
                // Extract YConditionSource.compute (exacto, 2026-10-07).
                Object[] p = (Object[]) constants[poolIdx];
                net.minecraft.world.level.levelgen.VerticalAnchor anchor =
                        (net.minecraft.world.level.levelgen.VerticalAnchor) p[0];
                int mult = (Integer) p[1];
                boolean add = (Boolean) p[2];
                return y + (add ? ctx.stoneDepthAbove : 0)
                        >= ctx.resolveAnchorY(anchor) + ctx.surfaceDepth * mult;
            }
            case SurfaceRuleCompiler.OP_HOLE: {
                // Extract Context.HoleCondition.compute (VERIFICADO exacto):
                return ctx.surfaceDepth <= 0;
            }
            case SurfaceRuleCompiler.OP_ABOVE_PRELIM: {
                // Extract Context.AbovePreliminarySurfaceCondition (VERIFICADO):
                // blockY >= getMinSurfaceLevel() (lerp2 exacto en el contexto).
                return y >= ctx.minSurfaceLevel;
            }
            case SurfaceRuleCompiler.OP_NOISE: {
                // Extract NoiseThresholdConditionSource.compute (exacto):
                // v = normalNoise.getValue(blockX, 0, blockZ); min <= v <= max.
                // Memo LazyXZ (vanilla evalua 1x por columna, no por bloque).
                int memo = ctx.xzMemoGet(condId, poolIdx);
                if (memo >= 0) {
                    return memo == 1;
                }
                Object[] p = (Object[]) constants[poolIdx];
                @SuppressWarnings("unchecked")
                net.minecraft.resources.ResourceKey<net.minecraft.world.level.levelgen.synth.NormalNoise.NoiseParameters> noiseKey =
                        (net.minecraft.resources.ResourceKey<net.minecraft.world.level.levelgen.synth.NormalNoise.NoiseParameters>) p[0];
                double min = (Double) p[1];
                double max = (Double) p[2];
                double v = ctx.getNoise(noiseKey, x, 0.0, z);
                boolean res = v >= min && v <= max;
                ctx.xzMemoPut(condId, poolIdx, res);
                return res;
            }
            case SurfaceRuleCompiler.OP_VGRAD: {
                // Extract VerticalGradientConditionSource.compute (exacto):
                // k<=trueBelow -> true; k>=falseAbove -> false;
                // else map(k, i, j, 1, 0) > randomFloat.
                Object[] p = (Object[]) constants[poolIdx];
                net.minecraft.resources.ResourceLocation name =
                        (net.minecraft.resources.ResourceLocation) p[0];
                int trueBelow = ctx.resolveAnchorY(
                        (net.minecraft.world.level.levelgen.VerticalAnchor) p[1]);
                int falseAbove = ctx.resolveAnchorY(
                        (net.minecraft.world.level.levelgen.VerticalAnchor) p[2]);
                if (y <= trueBelow) {
                    return true;
                }
                if (y >= falseAbove) {
                    return false;
                }
                double d0 = net.minecraft.util.Mth.map((double) y,
                        (double) trueBelow, (double) falseAbove, 1.0, 0.0);
                return (double) ctx.getGradientFloat(name, x, y, z) < d0;
            }
            case SurfaceRuleCompiler.OP_STEEP: {
                // Extract Context.SteepMaterialCondition.compute (exacto):
                // pendiente >= 4 en WORLD_SURFACE_WG vecino dentro del chunk
                // (coordenadas locales con clamp 0..15). Memo LazyXZ: 4
                // heightmaps 1x por columna, no por bloque.
                int memo = ctx.xzMemoGet(condId, poolIdx);
                if (memo >= 0) {
                    return memo == 1;
                }
                int i = x & 15;
                int j = z & 15;
                int baseX = x - i;
                int baseZ = z - j;
                int k = Math.max(j - 1, 0);
                int l = Math.min(j + 1, 15);
                int h1 = ctx.getHeight(baseX + i, baseZ + k);
                int h2 = ctx.getHeight(baseX + i, baseZ + l);
                boolean steep;
                if (h2 >= h1 + 4) {
                    steep = true;
                } else {
                    int k1 = Math.max(i - 1, 0);
                    int l1 = Math.min(i + 1, 15);
                    int i2 = ctx.getHeight(baseX + k1, baseZ + j);
                    int j2 = ctx.getHeight(baseX + l1, baseZ + j);
                    steep = i2 >= j2 + 4;
                }
                ctx.xzMemoPut(condId, poolIdx, steep);
                return steep;
            }
            case SurfaceRuleCompiler.OP_TEMP: {
                // Extract Context.TemperatureHelperCondition.compute (exacto).
                return ctx.coldEnoughToSnow(x, y, z);
            }
            default: {
                throw new UnsupportedOperationException(
                        "I1: cond id desconocida " + condId);
            }
        }
    }
}
