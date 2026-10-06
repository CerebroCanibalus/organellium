// [DELTA]
package team.visceral.organellium.ribosome;

import java.util.HashMap;
import java.util.IdentityHashMap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest;

/**
 * H4-1 de Ribosoma (ADR 0010): memo del RuleTest de vetas en canPlaceOre.
 *
 * <p>Por que es exacto: {@code TagMatchTest.test} = {@code state.is(tag)}
 * - puro, ignora el RandomSource (verificado en el extract). La memo solo
 * blanquea la clase EXACTA TagMatchTest; cualquier otra (RandomBlockMatchTest
 * que consume RNG, wrappers de mods, ...) pasa a vanilla sin tocar.
 *
 * <p>Invalidacion: las recargas de datapack cambian el CONTENIDO del tag sin
 * cambiar la instancia TagMatchTest (TagKey es por nombre) -> generacion
 * global; cada hilo valida su slot contra la generacion al leer
 * (el TagsUpdatedEvent corre en el server thread, los workers lo chequean
 * de forma lazy). Identidad por design: BlockState es canonico y RuleTest no
 * overridea equals.
 */
public final class OreRuleMemo {

    private OreRuleMemo() {}

    /** Se incrementa en cada TagsUpdatedEvent (ver RibosomeTagsEvent). */
    private static volatile long generation = 0;

    /** Memo por (RuleTest identity, BlockState identity) con marca de generacion. */
    private static final class Slot {
        long gen;
        final IdentityHashMap<BlockState, Boolean> map = new IdentityHashMap<>();
    }

    private static final ThreadLocal<HashMap<RuleTest, Slot>> MEMO =
            ThreadLocal.withInitial(HashMap::new);

    /**
     * Equivalento exacto de {@code rule.test(state, random)} para la clase
     * TagMatchTest (memoizado); vanilla para todo lo demas.
     */
    public static boolean test(RuleTest rule, BlockState state, RandomSource random) {
        if (RibosomeStats.ENABLED) {
            RibosomeStats.TEST_CALLS.increment();
        }
        if (rule.getClass() != TagMatchTest.class) {
            // Clases que pueden consumir RNG o ser estado-dependientes:
            // camino vanilla exacto, sin memo.
            return rule.test(state, random);
        }
        if (RibosomeStats.ENABLED) {
            RibosomeStats.TAG_CALLS.increment();
        }
        long g = generation;
        HashMap<RuleTest, Slot> memo = MEMO.get();
        Slot slot = memo.get(rule);
        if (slot == null) {
            slot = new Slot();
            slot.gen = g;
            memo.put(rule, slot);
        } else if (slot.gen != g) {
            slot.map.clear();
            slot.gen = g;
        }
        Boolean cached = slot.map.get(state);
        if (cached == null) {
            if (RibosomeStats.ENABLED) {
                RibosomeStats.MEMO_FILLS.increment();
            }
            cached = rule.test(state, random);
            slot.map.put(state, cached);
        } else if (RibosomeStats.ENABLED) {
            RibosomeStats.MEMO_HITS.increment();
        }
        return cached;
    }

    /** Llamado por RibosomeTagsEvent al recargar tags. */
    public static void invalidate() {
        generation++;
    }

    /** Para tests: generacion actual. */
    public static long generation() {
        return generation;
    }
}
