// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// LA PUERTA DE LA TABLA DE VECINOS PLANA.
//
// Lo que puede romperse en silencio: que un `setValue` devuelva OTRO estado (una escalera que se
// orienta mal, un redstone que no conecta). Se reproduce la tabla de vanilla estado por estado de
// bloques con muchas propiedades y se compara CELDA A CELDA contra la plana, ademas de `isEmpty`.
//
// ASCII puro. (o_-)
package team.visceral.organellium.memoria;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;

import com.google.common.collect.HashBasedTable;
import com.google.common.collect.Table;
import it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import team.visceral.organellium.support.TestBootstrap;

class VecinosCompactosTest {

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
    }

    @ParameterizedTest
    @ValueSource(strings = {"oak_stairs", "oak_fence", "redstone_wire", "oak_slab"})
    void esLaMismaRelacionQueLaTablaDeVanilla(String id) {
        Block bloque = BuiltInRegistries_Block(id);
        var definicion = bloque.getStateDefinition();
        Map<Map<Property<?>, Comparable<?>>, BlockState> indice = new HashMap<>();
        for (BlockState estado : definicion.getPossibleStates()) {
            indice.put(Map.copyOf(estado.getValues()), estado);
        }
        for (BlockState estado : definicion.getPossibleStates()) {
            // Reproduce `populateNeighbours` de vanilla: (propiedad, valor) -> estado vecino.
            Table<Property<?>, Comparable<?>, BlockState> tabla = HashBasedTable.create();
            for (Map.Entry<Property<?>, Comparable<?>> e : estado.getValues().entrySet()) {
                for (Comparable<?> valor : e.getKey().getPossibleValues()) {
                    if (!valor.equals(e.getValue())) {
                        Map<Property<?>, Comparable<?>> clave = new Reference2ObjectArrayMap<>(estado.getValues());
                        clave.put(e.getKey(), valor);
                        tabla.put(e.getKey(), valor, indice.get(Map.copyOf(clave)));
                    }
                }
            }
            VecinosCompactos<BlockState> plana = VecinosCompactos.de(tabla, estado.getProperties());
            assertEquals(tabla.isEmpty(), plana.isEmpty());
            for (Property<?> p : estado.getProperties()) {
                for (Comparable<?> v : p.getPossibleValues()) {
                    assertEquals(tabla.get(p, v), plana.get(p, v),
                            () -> id + " " + estado + " " + p.getName() + "=" + v);
                }
            }
        }
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void elValorActualEsNullYUnaTablaVaciaEstaVacia() {
        BlockState escalera = Blocks.OAK_STAIRS.defaultBlockState();
        Table<Property<?>, Comparable<?>, BlockState> tabla = HashBasedTable.create();
        VecinosCompactos<BlockState> plana = VecinosCompactos.de(tabla, escalera.getProperties());
        assertTrue(plana.isEmpty());
        for (Property<?> p : escalera.getProperties()) {
            assertNull(plana.get(p, escalera.getValue((Property) p)));
        }
    }

    private static Block BuiltInRegistries_Block(String id) {
        return net.minecraft.core.registries.BuiltInRegistries.BLOCK.get(
                net.minecraft.resources.ResourceLocation.withDefaultNamespace(id));
    }
}
