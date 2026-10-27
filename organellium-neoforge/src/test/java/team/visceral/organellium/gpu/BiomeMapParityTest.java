// [DELTA] ORACULO / FASE W v4 - paridad del formato de BIOMAS (2026-10-17).
package team.visceral.organellium.gpu;

import net.minecraft.core.IdMap;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PARIDAD DEL FORMATO DE BIOMAS: el pre-requisito del MAPA.
 *
 * <p>El mapa va a servir los biomas ya resueltos (celdas 4x4x4) para que la etapa BIOMES del
 * pipeline sea INSTANTANEA -- y eso exige construir el {@link PalettedContainer} de biomas
 * MULTI-valor, que es justo el caso que {@code OrganelliumFastBiomeGen} declara como no soportado
 * (solo maneja {@code SingleValuePalette}).
 *
 * <p>Este test fija el FORMATO <b>antes</b> de tocar la implementacion, con el mismo patron que
 * {@code PackedDataParityTest} (F1.1): <b>la propia Minecraft es el oraculo</b>
 * ({@code pack(strategy)} devuelve el {@code PackedData} real) y empaquetar a mano debe dar
 * EXACTAMENTE los mismos longs.
 *
 * <p><b>Sin device, sin GPU, sin mundo y SIN registry de bloques</b>: {@code PalettedContainer<T>}
 * es generico -> se usa un {@code IdMap<String>} de juguete. Evitar {@code Block}/{@code Blocks} es
 * deliberado: su init estatica no existe en JUnit y un {@code ExceptionInInitializerError} ahi
 * <b>envenena el JVM</b> (medido 2026-10-16: 19 tests rotos).
 *
 * <p><b>El ancho de bit NO se asume</b>: se DESCUBRE por la longitud del storage real de MC. Es la
 * landmine que F1 pago (el ancho no se deriva del conteo de entradas) generalizada a biomas.
 */
class BiomeMapParityTest {

    /** Los biomas viven en celdas 4x4x4 (quarts): 64 por seccion. */
    private static final int SIZE = 4;
    private static final int POSITIONS = SIZE * SIZE * SIZE;   // 64

    /** IdMap de juguete: n biomas "b0".."bN-1". Sin clases del juego. */
    private static final class TestIdMap implements IdMap<String> {
        private final List<String> values;

        TestIdMap(int n) {
            this.values = java.util.stream.IntStream.range(0, n).mapToObj(i -> "b" + i).toList();
        }

        @Override
        public int getId(String v) {
            return this.values.indexOf(v);
        }

        @Nullable
        @Override
        public String byId(int id) {
            return id >= 0 && id < this.values.size() ? this.values.get(id) : null;
        }

        @Override
        public int size() {
            return this.values.size();
        }

        @Override
        public java.util.Iterator<String> iterator() {
            return this.values.iterator();
        }
    }

    /** Indice lineal de la estrategia de BIOMAS (size=4): X el mas rapido, luego Z, luego Y. */
    private static int biomeIndex(int x, int y, int z) {
        return (y << 2 | z) << 2 | x;
    }

    /** Patron deterministico: cubre todas las entradas de la paleta. */
    private static int pick(int x, int y, int z, int n) {
        return (x * 31 + y * 17 + z * 7) % n;
    }

    private static String biome(int i) {
        return "b" + i;
    }

    /** Camino "vanilla": set() por posicion. ES EL ORACULO. */
    private static PalettedContainer<String> buildBySet(IdMap<String> idMap, int states) {
        PalettedContainer<String> c =
                new PalettedContainer<>(idMap, biome(0), PalettedContainer.Strategy.SECTION_BIOMES);
        for (int y = 0; y < SIZE; y++) {
            for (int z = 0; z < SIZE; z++) {
                for (int x = 0; x < SIZE; x++) {
                    c.set(x, y, z, biome(pick(x, y, z, states)));
                }
            }
        }
        return c;
    }

    /**
     * Empaquetado a mano con la formula del mapa: LSB-first, {@code valuesPerLong = 64 / bits}.
     * Recibe TODO por parametro (sin estado estatico): un helper con mutable compartido es flaky.
     */
    private static long[] packByHand(List<String> entries, int bits, int states) {
        int valuesPerLong = 64 / bits;
        long mask = (1L << bits) - 1L;
        long[] out = new long[(POSITIONS + valuesPerLong - 1) / valuesPerLong];
        for (int y = 0; y < SIZE; y++) {
            for (int z = 0; z < SIZE; z++) {
                for (int x = 0; x < SIZE; x++) {
                    int idx = biomeIndex(x, y, z);
                    int s = entries.indexOf(biome(pick(x, y, z, states)));
                    assertTrue(s >= 0, "bioma fuera de la paleta");
                    out[idx / valuesPerLong] |= ((long) s & mask) << ((idx % valuesPerLong) * bits);
                }
            }
        }
        return out;
    }

    /**
     * LA PRUEBA CLAVE: para varios tamanos de paleta, el empaquetado a mano debe coincidir con el
     * de MC -- y el ancho de bit se DESCUBRE por longitud, no se asume.
     */
    @Test
    void biomePackingMatchesMcAcrossPaletteSizes() {
        for (int states : new int[]{2, 3, 4, 8, 16, 17, 32, 33}) {
            IdMap<String> idMap = new TestIdMap(states);
            PalettedContainer<String> oracle = buildBySet(idMap, states);
            var packed = oracle.pack(idMap, PalettedContainer.Strategy.SECTION_BIOMES);

            assertFalse(packed.paletteEntries().isEmpty(), "la paleta no puede estar vacia");
            assertTrue(packed.paletteEntries().size() <= states,
                    "la paleta no puede tener mas entradas que biomas distintos");
            assertTrue(packed.storage().isPresent(),
                    "un container con >1 bioma DEBE tener storage (" + states + " entradas)");

            long[] mc = packed.storage().get().toArray();
            List<String> entries = packed.paletteEntries();

            // El ancho NO se asume NI se deriva del conteo/longitud: la landmine de F1 dice que
            // varios anchos dan la MISMA longitud -> elegir por longitud es AMBIGUO (este test
            // pago ese error: 3 y 4 bits dan 4 longs con 64 posiciones, y 3 no puede representar
            // 16 entradas). Se busca el ancho cuyo PACKING reproduce los longs reales de MC.
            int bits = -1;
            for (int b = 1; b <= 32; b++) {
                int vpl = 64 / b;
                if (vpl == 0) {
                    break;
                }
                if ((POSITIONS + vpl - 1) / vpl != mc.length) {
                    continue;   // descarte barato por longitud
                }
                if (java.util.Arrays.equals(mc, packByHand(entries, b, states))) {
                    bits = b;
                    break;
                }
            }
            assertTrue(bits > 0, "NINGUN ancho reproduce el packing real de MC con "
                    + states + " entradas (longitud " + mc.length + ")");
            // Se DOCUMENTA el ancho real de biomas: es el analogo de la tabla de F1 para block states.
            System.out.println("[BiomeMapParity] entradas=" + entries.size() + " bits=" + bits
                    + " longs=" + mc.length + " (estados pedidos=" + states + ")");
        }
    }

    @Test
    void singleBiomePaletteHasNoStorage() {
        // Una seccion entera con un solo bioma no debe costar storage: es el caso que el bypass
        // actual SI soporta, y la razon por la que una seccion uniforme es barata.
        IdMap<String> idMap = new TestIdMap(1);
        PalettedContainer<String> c = buildBySet(idMap, 1);
        var packed = c.pack(idMap, PalettedContainer.Strategy.SECTION_BIOMES);

        assertEquals(1, packed.paletteEntries().size());
        assertTrue(packed.storage().isEmpty(), "paleta de una entrada -> SIN storage");
    }

    @Test
    void biomeIndexOrderIsXFastestThenZThenY() {
        // Equivocar el orden TRANSPONE los biomas sin dar error. Se fija aca.
        assertEquals(0, biomeIndex(0, 0, 0));
        assertEquals(1, biomeIndex(1, 0, 0), "X el mas rapido");
        assertEquals(4, biomeIndex(0, 0, 1), "luego Z");
        assertEquals(16, biomeIndex(0, 1, 0), "luego Y");
        assertEquals(63, biomeIndex(3, 3, 3));
    }
}
