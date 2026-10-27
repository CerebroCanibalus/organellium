// [DELTA] Lenin F1 - paridad del formato de salida (2026-10-16).
package team.visceral.organellium.gpu;

import net.minecraft.core.IdMap;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F1.1 - GATE de paridad del formato de salida.
 *
 * <p>El kernel de surface rules va a emitir los longs <b>EMPAQUETADOS</b> en vez de un {@code int[]}
 * por posicion (ver {@code docs/architecture/lenin-storage.md} seccion 8). Este test valida el
 * <b>formato</b> ANTES de tocar un solo kernel:
 *
 * <blockquote>empaquetar a mano con la formula del kernel debe dar EXACTAMENTE los mismos longs que
 * {@link PalettedContainer} de Minecraft.</blockquote>
 *
 * <p><b>Sin device, sin GPU, sin mundo, y SIN registry de bloques.</b> {@code PalettedContainer<T>}
 * es generico sobre {@code T} y su constructor toma cualquier {@link IdMap} -- asi que se usa un
 * {@code IdMap<String>} de juguete. Se evita {@code Block}/{@code Blocks} a proposito: su
 * inicializacion estatica NO existe en el entorno JUnit, y un {@code ExceptionInInitializerError}
 * ahi <b>envenena el JVM entero</b> (todos los tests siguientes reciben
 * {@code NoClassDefFoundError}). Medido 2026-10-16: 19 tests rotos por eso.
 *
 * <p>Lo que se verifica (derivado del codigo real, no de suposiciones):
 * <ul>
 *   <li>el <b>orden del indice</b>: {@code getIndex(x,y,z) = (y &lt;&lt; 4 | z) &lt;&lt; 4 | x};</li>
 *   <li>el <b>empaquetado LSB-first</b>: offset {@code (i % valuesPerLong) * bits};</li>
 *   <li>los <b>anchos de bit REALES</b>: 2..16 estados -&gt; 4 bits; 17..32 -&gt; 5 bits;</li>
 *   <li>la <b>paleta de una entrada</b>: {@code storage()} VACIO (0 bytes).</li>
 * </ul>
 */
class PackedDataParityTest {

    private static final int SIZE = 16;
    private static final int POSITIONS = SIZE * SIZE * SIZE;   // 4096

    /** IdMap de juguete: n estados "s0".."sN-1". Sin clases del juego. */
    private static final class TestIdMap implements IdMap<String> {
        private final List<String> values;

        TestIdMap(int n) {
            this.values = java.util.stream.IntStream.range(0, n).mapToObj(i -> "s" + i).toList();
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

        // IdMap<T> extiende Iterable<T>: la declaracion esta en la linea que mi lectura
        // anterior se salteo. Sin esto el test no compila.
        @Override
        public java.util.Iterator<String> iterator() {
            return this.values.iterator();
        }
    }

    /** El indice lineal EXACTO de Minecraft. Verificado en {@code PalettedContainer.Strategy}. */
    private static int mcIndex(int x, int y, int z) {
        return (y << 4 | z) << 4 | x;
    }

    /** Patron deterministico: cubre todas las entradas de la paleta. */
    private static int pick(int x, int y, int z, int n) {
        return (x * 31 + y * 17 + z * 7) % n;
    }

    private static String state(int i) {
        return "s" + i;
    }

    /** Arma el container por el camino "viejo" (set() por posicion). */
    private static PalettedContainer<String> build(int states) {
        PalettedContainer<String> c = new PalettedContainer<>(
                new TestIdMap(states), state(0), PalettedContainer.Strategy.SECTION_STATES);
        for (int y = 0; y < SIZE; y++) {
            for (int z = 0; z < SIZE; z++) {
                for (int x = 0; x < SIZE; x++) {
                    c.set(x, y, z, state(pick(x, y, z, states)));
                }
            }
        }
        return c;
    }

    /**
     * Empaqueta a mano con la formula que va a usar el KERNEL:
     * {@code packed[i / vpl] |= (idx & mask) << ((i % vpl) * bits)}, con {@code vpl = 64 / bits}.
     */
    private static long[] packByHand(int states, List<String> entries, int bits) {
        int valuesPerLong = 64 / bits;
        long mask = (1L << bits) - 1L;
        long[] out = new long[(POSITIONS + valuesPerLong - 1) / valuesPerLong];
        for (int y = 0; y < SIZE; y++) {
            for (int z = 0; z < SIZE; z++) {
                for (int x = 0; x < SIZE; x++) {
                    int idx = mcIndex(x, y, z);
                    int s = entries.indexOf(state(pick(x, y, z, states)));
                    assertTrue(s >= 0, "estado fuera de la paleta");
                    out[idx / valuesPerLong] |= ((long) s & mask) << ((idx % valuesPerLong) * bits);
                }
            }
        }
        return out;
    }

    private static long[] mcStorage(PalettedContainer<String> c, IdMap<String> idMap) {
        var packed = c.pack(idMap, PalettedContainer.Strategy.SECTION_STATES);
        assertTrue(packed.storage().isPresent(),
                "un container con >1 estado DEBE tener storage");
        return packed.storage().get().toArray();
    }

    private static List<String> mcPalette(PalettedContainer<String> c, IdMap<String> idMap) {
        return c.pack(idMap, PalettedContainer.Strategy.SECTION_STATES).paletteEntries();
    }

    @Test
    void packingParityFourStatesLinearFourBits() {
        // 2..16 estados viven en LINEAR con 4 bits (umbral real: size >= 1 << bits = 16).
        IdMap<String> idMap = new TestIdMap(4);
        PalettedContainer<String> c = build(4);
        List<String> entries = mcPalette(c, idMap);
        assertEquals(4, entries.size(), "la paleta debe tener 4 entradas");

        long[] mc = mcStorage(c, idMap);
        long[] mine = packByHand(4, entries, 4);

        assertArrayEquals(mc, mine, "el packing de 4 bits NO coincide con PalettedContainer");
        assertEquals(POSITIONS / 16, mc.length, "cantidad de longs (4096/16 = 256)");
    }

    @Test
    void packingParityEightStatesStillLinearFourBits() {
        // CORREGIDO 2026-10-16 por este mismo test: 8 entradas NO son HASHMAP/8 bits.
        // LinearPalette resiza cuando `size >= values.length` (= 1 << bits = 16 con bits=4).
        IdMap<String> idMap = new TestIdMap(8);
        PalettedContainer<String> c = build(8);
        List<String> entries = mcPalette(c, idMap);
        assertEquals(8, entries.size(), "la paleta debe tener 8 entradas");

        long[] mc = mcStorage(c, idMap);
        long[] mine = packByHand(8, entries, 4);   // <- 4 bits, NO 8

        assertArrayEquals(mc, mine, "el packing de 4 bits (8 entradas) NO coincide");
        assertEquals(POSITIONS / 16, mc.length, "cantidad de longs (4096/16 = 256)");
    }

    @Test
    void packingParitySeventeenStatesHashMapFiveBits() {
        // El 17mo estado ES el primer resize a HASHMAP: onResize(bits + 1 = 5).
        IdMap<String> idMap = new TestIdMap(17);
        PalettedContainer<String> c = build(17);
        List<String> entries = mcPalette(c, idMap);
        assertEquals(17, entries.size(), "la paleta debe tener 17 entradas");

        long[] mc = mcStorage(c, idMap);
        long[] mine = packByHand(17, entries, 5);   // <- HASHMAP con 5 bits

        assertArrayEquals(mc, mine, "el packing de 5 bits (17 entradas, HASHMAP) NO coincide");
        // valuesPerLong = 64/5 = 12 -> ceil(4096/12) = 342 longs
        assertEquals((POSITIONS + 11) / 12, mc.length, "cantidad de longs (4096/12 = 342)");
    }

    @Test
    void singleValuePaletteHasNoStorage() {
        // Paleta de UNA entrada -> storage VACIO: 0 bytes. Es la razon por la que una seccion de
        // aire puro no cuesta nada en el campo lejano.
        IdMap<String> idMap = new TestIdMap(1);
        PalettedContainer<String> c = new PalettedContainer<>(
                idMap, state(0), PalettedContainer.Strategy.SECTION_STATES);
        for (int y = 0; y < SIZE; y++) {
            for (int z = 0; z < SIZE; z++) {
                for (int x = 0; x < SIZE; x++) {
                    c.set(x, y, z, state(0));
                }
            }
        }
        var packed = c.pack(idMap, PalettedContainer.Strategy.SECTION_STATES);

        assertEquals(1, packed.paletteEntries().size());
        assertTrue(packed.storage().isEmpty(),
                "una paleta de una entrada NO debe emitir storage (0 bytes)");
    }

    @Test
    void indexOrderIsXFastest() {
        // Trampa S1: equivocar el orden TRANSPONE el chunk sin dar error. Se fija aca.
        assertEquals(0, mcIndex(0, 0, 0));
        assertEquals(1, mcIndex(1, 0, 0), "X es el mas rapido");
        assertEquals(16, mcIndex(0, 0, 1), "luego Z");
        assertEquals(256, mcIndex(0, 1, 0), "luego Y");
        assertEquals(4095, mcIndex(15, 15, 15));
    }
}
