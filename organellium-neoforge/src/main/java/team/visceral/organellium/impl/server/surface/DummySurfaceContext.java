// [DELTA]
package team.visceral.organellium.impl.server.surface;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import net.minecraft.world.level.levelgen.SurfaceRules;

/**
 * Contexto dummy que captura el SurfaceRule cuando se aplica el RuleSource.
 *
 * <p>Usa reflection para crear un contexto minimo y aplicar el RuleSource.
 * Esto permite compilar el arbol de reglas a bytecode sin necesidad de AT
 * o mixins en cada nodo.
 *
 * <p>Ver ADR 0007 para el diseno completo.
 */
public final class DummySurfaceContext {

    private DummySurfaceContext() {}

    /**
     * Aplica el RuleSource y captura el SurfaceRule resultante.
     *
     * <p>Usa reflection para crear un contexto minimo. El contexto no necesita
     * ser funcional — solo necesita permitir que el RuleSource se aplique.
     */
    public static Object captureRule(SurfaceRules.RuleSource source) {
        try {
            // El RuleSource es una Function<Context, SurfaceRule>.
            // Necesitamos crear un Context dummy y aplicar el source.
            //
            // El Context de vanilla tiene un constructor package-private con
            // muchos parametros. Usamos reflection para crear uno dummy.
            Class<?> contextClass = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$Context");
            Constructor<?> constructor = contextClass.getDeclaredConstructors()[0];
            constructor.setAccessible(true);

            // Crear un contexto dummy con parametros null
            // El constructor de Context tiene 7 parametros:
            // (SurfaceSystem, RandomState, ChunkAccess, NoiseChunk,
            //  Function<BlockPos, Holder<Biome>>, Registry<Biome>, WorldGenerationContext)
            Object dummyContext = constructor.newInstance(null, null, null, null, null, null, null);

            // Aplicar el source al contexto dummy
            Method apply = source.getClass().getMethod("apply", contextClass);
            return apply.invoke(source, dummyContext);
        } catch (Exception e) {
            throw new RuntimeException("Failed to capture SurfaceRule from RuleSource", e);
        }
    }
}
