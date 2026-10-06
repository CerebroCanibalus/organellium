// [DELTA] Ribosoma Fase 1 (ADR 0011): bitsets de tag por bloque para Rust.
package team.visceral.organellium.ribosome;

import java.util.IdentityHashMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.TagKey;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest;

/**
 * Por cada RuleTest elegible (clase EXACTA TagMatchTest) exporta un bitset
 * sobre block-ids: bit[id] = 1 si {@code block.defaultBlockState()} pasa el
 * test (= state.is(tag), puro). Rust testea con dos operaciones en vez de
 * upcalls por candidato.
 *
 * <p>Invalidacion: TagsUpdatedEvent (TagKey por nombre -> el contenido del
 * tag puede cambiar sin cambiar la instancia). Sincronizado porque con el
 * motor workers de varias threads pueden construir a la vez.
 */
public final class OreTagTables {

    private OreTagTables() {}

    private static final IdentityHashMap<RuleTest, long[]> TABLES = new IdentityHashMap<>();

    /** Devuelve (o construye) el bitset del test; nulos para clases no soportadas. */
    public static synchronized long[] tableFor(RuleTest rule) {
        if (rule.getClass() != net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest.class) {
            return null;
        }
        long[] table = TABLES.get(rule);
        if (table != null) {
            return table;
        }
        int size = BuiltInRegistries.BLOCK.size();
        long[] built = new long[(size + 63) >> 6];
        RandomSource dummy = RandomSource.create(0L); // TagMatchTest lo ignora
        BuiltInRegistries.BLOCK.stream().forEach((Block b) -> {
            int id = BuiltInRegistries.BLOCK.getId(b);
            if (id >= 0 && rule.test(b.defaultBlockState(), dummy)) {
                built[id >> 6] |= 1L << (id & 63);
            }
        });
        TABLES.put(rule, built);
        return built;
    }

    /** true si TODOS los targets del config son exportables (TagMatchTest). */
    public static boolean exportable(net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration config) {
        if (config.targetStates.isEmpty()) {
            return false;
        }
        for (net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration.TargetBlockState t
                : config.targetStates) {
            if (t.target.getClass()
                    != net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest.class) {
                return false;
            }
        }
        return true;
    }

    public static synchronized void invalidate() {
        TABLES.clear();
    }
}
