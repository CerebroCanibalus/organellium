// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// LA PUERTA DEL INTERNADO DE PREDICADOS MULTIPART.
//
// Lo que puede romperse en silencio: (a) internar DOS predicados distintos bajo la misma clave (una
// luz que se enciende donde no toca), (b) devolver la MISMA instancia para contenidos distintos, o
// (c) que la carrera del horneado de modelos fabrique dos instancias para el mismo contenido (se
// pierde el ahorro sin que nada falle). Se fija la semantica contra la expresion de vanilla estado
// por estado y la identidad en secuencia y en paralelo.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import team.visceral.organellium.support.TestBootstrap;

class InternerPredicadosTest {

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
    }

    @BeforeEach
    void limpio() {
        InternerPredicados.reiniciar();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Property<?> propiedad(String nombre) {
        return Blocks.OAK_FENCE.getStateDefinition().getProperty(nombre);
    }

    @ParameterizedTest
    @CsvSource({"north,true", "south,false", "waterlogged,true", "east,true"})
    void elMismoContenidoEsLaMismaInstancia(String nombre, String valor) {
        Property<?> p = propiedad(nombre);
        Predicate<BlockState> a = InternerPredicados.igual(p, valor);
        Predicate<BlockState> b = InternerPredicados.igual(p, valor);
        assertSame(a, b, "dos lecturas del mismo blockstate JSON comparten predicado");
        Predicate<BlockState> otro = InternerPredicados.igual(p, valor.equals("true") ? "false" : "true");
        assertNotSame(a, otro, "valores distintos nunca comparten predicado");
        assertEquals(2, InternerPredicados.tamano());
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void elPredicadoEsLaExpresionDeVanillaEstadoPorEstado() {
        var definicion = Blocks.OAK_FENCE.getStateDefinition();
        for (BlockState estado : definicion.getPossibleStates()) {
            for (Property<?> p : definicion.getProperties()) {
                for (Comparable<?> v : p.getPossibleValues()) {
                    boolean esperado = estado.getValue((Property) p).equals(v);
                    assertEquals(esperado, InternerPredicados.igual(p, v).test(estado),
                            () -> "propiedad " + p.getName() + "=" + v + " en " + estado);
                }
            }
        }
    }

    @Test
    void laNegacionTambienSeInternaYNiegaDeVerdad() {
        Property<?> p = propiedad("north");
        Predicate<BlockState> afirmado = InternerPredicados.igual(p, "true");
        Predicate<BlockState> negado1 = InternerPredicados.negado(afirmado);
        Predicate<BlockState> negado2 = InternerPredicados.negado(afirmado);
        assertSame(negado1, negado2, "la negacion del mismo predicado se comparte");
        assertNotSame(negado1, afirmado);
        BlockState conMuro = Blocks.OAK_FENCE.defaultBlockState().setValue(
                (Property) p, (Comparable) p.getValue("true").orElseThrow());
        assertEquals(!afirmado.test(conMuro), negado1.test(conMuro));
    }

    @Test
    void concurrenteDaUnaSolaInstancia() throws Exception {
        Property<?> p = propiedad("north");
        Set<Predicate<BlockState>> vistas = ConcurrentHashMap.newKeySet();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (int h = 0; h < 8; h++) {
                pool.submit(() -> {
                    for (int i = 0; i < 500; i++) {
                        vistas.add(InternerPredicados.igual(p, "true"));
                    }
                });
            }
        } finally {
            pool.shutdown();
            pool.awaitTermination(30, TimeUnit.SECONDS);
        }
        assertEquals(1, vistas.size(), "ocho hilos de horneado no fabrican dos instancias");
        assertEquals(1, InternerPredicados.tamano());
    }
}
