// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralGpu;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] PUERTA DE LA SECCION EMPAQUETADA (2026-10-23): <b>el {@code long[]} que produce la GPU
 * es, byte a byte, el que espera {@code SimpleBitStorage}</b>.
 *
 * <p>POR QUE ESTA PUERTA EXISTE: el paso que se comia la CPU (98.304 {@code set} por chunk) se
 * cambio por "la GPU empaqueta y la CPU asigna". Si el layout del empaquetado esta mal, el mundo
 * sale con los bloques BARAJADOS y no habria ningun error: solo terreno incorrecto. Asi que se
 * compara contra la verdad de vanilla:
 * <ul>
 *   <li>el indice interno de la seccion es el de {@code PalettedContainer.Strategy.getIndex} =
 *       {@code (y &lt;&lt; 8) | (z &lt;&lt; 4) | x} (NO el orden del cuadro);</li>
 *   <li>el long de un indice es {@code i / valoresPorLong} y el desplazamiento
 *       {@code (i % valoresPorLong) * bits}, leidos con {@code SimpleBitStorage} de verdad.</li>
 * </ul>
 * Y de propina se comprueban las TRES cuentas que vanilla recalcula con 4.096 {@code get} por
 * seccion ({@code recalcBlockCounts}) y la deteccion de seccion uniforme.
 */
class SeccionEmpaquetadaTest {

    private static final int BX = 32;
    private static final int BY = 32;
    private static final int BZ = 32;

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /** La paleta de la celda del test (20 estados reales =&gt; bits 5). */
    private static List<BlockState> paleta() {
        List<BlockState> l = new ArrayList<>();
        l.add(Blocks.AIR.defaultBlockState());          // 0
        l.add(Blocks.STONE.defaultBlockState());        // 1
        l.add(Blocks.WATER.defaultBlockState());        // 2
        l.add(Blocks.LAVA.defaultBlockState());         // 3
        l.add(Blocks.DIRT.defaultBlockState());         // 4
        l.add(Blocks.GRASS_BLOCK.defaultBlockState());  // 5
        l.add(Blocks.SAND.defaultBlockState());         // 6
        l.add(Blocks.GRAVEL.defaultBlockState());       // 7
        l.add(Blocks.DEEPSLATE.defaultBlockState());    // 8
        l.add(Blocks.CLAY.defaultBlockState());         // 9
        l.add(Blocks.BEDROCK.defaultBlockState());      // 10
        l.add(Blocks.ANDESITE.defaultBlockState());     // 11
        l.add(Blocks.DIORITE.defaultBlockState());      // 12
        l.add(Blocks.GRANITE.defaultBlockState());      // 13
        l.add(Blocks.TUFF.defaultBlockState());         // 14
        l.add(Blocks.CALCITE.defaultBlockState());      // 15
        l.add(Blocks.SNOW_BLOCK.defaultBlockState());   // 16
        l.add(Blocks.PACKED_ICE.defaultBlockState());   // 17
        l.add(Blocks.SANDSTONE.defaultBlockState());    // 18
        l.add(Blocks.SHORT_GRASS.defaultBlockState());  // 19
        return l;
    }

    @Test
    void laGpuEmpaquetaElLayoutDeSimpleBitStorage() {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        Assumptions.assumeTrue(dev.isAvailable(), "sin GPU no hay pipeline residente");

        List<BlockState> estados = paleta();
        int[][] cuentas = OrganelliumCoralGpu.tablasDeCuentas(estados);
        int bits = OrganelliumCoralGpu.bitsDe(estados.size());
        assertEquals(5, bits, "20 estados tienen que empaquetarse a 5 bits (vanilla)");

        int nBlocks = BX * BY * BZ;
        byte[] ids = new byte[nBlocks];
        // [DELTA] La escena: cada seccion prueba algo distinto.
        //   (0,0,0) UNIFORME (todo piedra)                  -> `uniforme` = 1
        //   (1,0,0) el patron de los 20 ids                 -> no uniforme, todos los ids
        //   (0,1,0) agua abajo / aire arriba (fluido)       -> fluidoCuenta > 0
        //   (1,1,0) un bloque distinto en una esquina       -> UNIFORME FALSO (el caso que engaña)
        //   (0,0,1) / (1,0,1) / (0,1,1) / (1,1,1) vacias de aire
        for (int z = 0; z < BZ; z++) {
            for (int y = 0; y < BY; y++) {
                for (int x = 0; x < BX; x++) {
                    int i = x + BX * (y + BY * z);
                    int cx = x >> 4;
                    int cz = z >> 4;
                    int sy = y >> 4;
                    int id;
                    if (cx == 0 && cz == 0 && sy == 0) {
                        id = 1;
                    } else if (cx == 1 && cz == 0 && sy == 0) {
                        id = ((x * 7 + y * 3 + z * 5) % estados.size());
                    } else if (cx == 0 && cz == 0 && sy == 1) {
                        id = (y < 24) ? 2 : 0;
                    } else if (cx == 1 && cz == 0 && sy == 1) {
                        id = (x == 17 && y == 16 && z == 3) ? 9 : 1;
                    } else {
                        id = 0;
                    }
                    ids[i] = (byte) id;
                }
            }
        }

        OrganelliumCoralGpu.Construccion cons =
                OrganelliumCoralGpu.construccion(dev, BX, BY, BZ, bits);
        OrganelliumCoralGpu.subirIds(dev, cons, ids);
        OrganelliumCoralEscritura.Empaquetado emp = OrganelliumCoralGpu.empaquetar(dev, cons,
                BX, BY, BZ, cuentas[0], cuentas[1], cuentas[2], cuentas[3]);
        assertNotNull(emp);

        int secX = BX / 16;
        int secY = BY / 16;
        int secZ = BZ / 16;
        assertEquals(secX * secY * secZ, emp.uniforme().length);

        int longsPorSec = emp.longsPorSeccion();
        int vpl = 64 / bits;
        // El ORDEN de las secciones (`Empaquetado.seccion`) tiene que coincidir con el del kernel.
        for (int cz = 0; cz < secZ; cz++) {
            for (int cx = 0; cx < secX; cx++) {
                for (int sy = 0; sy < secY; sy++) {
                    int sec = emp.seccion(cx, cz, sy);
                    long[] slice = new long[longsPorSec];
                    System.arraycopy(emp.longsDeSeccion(sec), (sec % emp.secY()) * longsPorSec, slice, 0, longsPorSec);
                    SimpleBitStorage storage = new SimpleBitStorage(bits, 4096, slice);

                    // (1) EL LAYOUT: cada bloque, por la formula de vanilla.
                    int malos = 0;
                    int primero = -1;
                    int unico = 1;
                    int noVacio = 0;
                    int conFluido = 0;
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                int lx = cx * 16 + x;
                                int ly = sy * 16 + y;
                                int lz = cz * 16 + z;
                                int esperado = ids[lx + BX * (ly + BY * lz)] & 0xFF;
                                int idx = PalettedContainer.Strategy.SECTION_STATES
                                        .getIndex(x, y, z);
                                int leido = storage.get(idx);
                                if (leido != esperado) {
                                    malos++;
                                }
                                if (primero < 0) {
                                    primero = esperado;
                                } else if (esperado != primero) {
                                    unico = 0;
                                }
                                BlockState st = estados.get(esperado);
                                if (!st.isEmpty()) {
                                    noVacio++;
                                }
                                if (!st.getFluidState().isEmpty()) {
                                    noVacio++;
                                    conFluido++;
                                }
                            }
                        }
                    }
                    String donde = "seccion(cx=" + cx + ",cz=" + cz + ",sy=" + sy + ")";
                    assertEquals(0, malos, donde + ": " + malos + " bloques barajados");
                    assertEquals(unico == 1 ? primero : -1, emp.uniforme()[sec],
                            donde + ": la deteccion de UNIFORME no cuadra");
                    assertEquals(noVacio, emp.noAire()[sec], donde + ": las cuentas no-aire");
                    assertEquals(conFluido, emp.fluidoCuenta()[sec],
                            donde + ": la cuenta de fluido");
                    assertTrue(storage.getBits() == bits,
                            donde + ": el storage se lee con " + bits + " bits");
                    assertTrue(vpl == 64 / bits);
                }
            }
        }
    }

    @Test
    void elAnchoEnBitsEsElQueVanillaEsperaAlLeer() {
        // [DELTA] Al LEER, vanilla deduce la paleta del byte de bits
        // (`Strategy.getConfiguration`): 0 = valor unico, 1..4 = LINEAL con 4, 5..8 = HASHMAP.
        // Empaquetar a 1, 2 o 3 bits hace que el lector construya una paleta de 4 y los longs no
        // cuadren => el chunk se corrompe al guardarlo. Este test fija esa tabla.
        assertEquals(0, OrganelliumCoralEscritura.bitsDe(1));
        for (int n = 2; n <= 16; n++) {
            assertEquals(4, OrganelliumCoralEscritura.bitsDe(n), "estados=" + n);
        }
        for (int n = 17; n <= 32; n++) {
            assertEquals(5, OrganelliumCoralEscritura.bitsDe(n), "estados=" + n);
        }
        for (int n = 33; n <= 64; n++) {
            assertEquals(6, OrganelliumCoralEscritura.bitsDe(n), "estados=" + n);
        }
        for (int n = 65; n <= 128; n++) {
            assertEquals(7, OrganelliumCoralEscritura.bitsDe(n), "estados=" + n);
        }
        for (int n = 129; n <= 256; n++) {
            assertEquals(8, OrganelliumCoralEscritura.bitsDe(n), "estados=" + n);
        }
    }

    /**
     * [DELTA] LA INSTALACION: los longs empaquetados puestos en un {@code PalettedContainer} de
     * verdad devuelven LOS MISMOS bloques, con la paleta de la celda.
     */
    @Test
    void laSeccionInstaladaDevuelveLosMismosBloques() {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        Assumptions.assumeTrue(dev.isAvailable(), "sin GPU no hay pipeline residente");
        List<BlockState> estados = paleta();
        int[][] cuentas = OrganelliumCoralGpu.tablasDeCuentas(estados);
        int bits = OrganelliumCoralGpu.bitsDe(estados.size());
        int nBlocks = BX * BY * BZ;
        byte[] ids = new byte[nBlocks];
        for (int z = 0; z < BZ; z++) {
            for (int y = 0; y < BY; y++) {
                for (int x = 0; x < BX; x++) {
                    // La seccion (0,0,0) es UNIFORME (piedra); el resto, el patron de los 20 ids.
                    boolean uniforme = (x >> 4) == 0 && (z >> 4) == 0 && (y >> 4) == 0;
                    ids[x + BX * (y + BY * z)] = (byte) (uniforme ? 1
                            : ((x * 7 + y * 3 + z * 5) % estados.size()));
                }
            }
        }
        OrganelliumCoralGpu.Construccion cons =
                OrganelliumCoralGpu.construccion(dev, BX, BY, BZ, bits);
        OrganelliumCoralGpu.subirIds(dev, cons, ids);
        OrganelliumCoralEscritura.Empaquetado emp = OrganelliumCoralGpu.empaquetar(dev, cons,
                BX, BY, BZ, cuentas[0], cuentas[1], cuentas[2], cuentas[3]);

        // La seccion (cx=1, cz=1, sy=1): el patron completo.
        var contenedor = new PalettedContainer<>(net.minecraft.world.level.block.Block
                .BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
        int cx = 1;
        int cz = 1;
        int sy = 1;
        OrganelliumCoralEscritura.instalarEn(contenedor, estados, emp, emp.seccion(cx, cz, sy));

        int malos = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int esperado = ids[(cx * 16 + x) + BX * ((sy * 16 + y) + BY * (cz * 16 + z))] & 0xFF;
                    if (contenedor.get(x, y, z) != estados.get(esperado)) {
                        malos++;
                    }
                }
            }
        }
        assertEquals(0, malos, "bloques que no son los del cuadro tras instalar la seccion");

        // Y la seccion UNIFORME encima de un contenedor que YA tiene aire (el caso real).
        int secUni = emp.seccion(0, 0, 0);
        var uniforme = new PalettedContainer<>(net.minecraft.world.level.block.Block
                .BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
        OrganelliumCoralEscritura.instalarEn(uniforme, estados, emp, secUni);
        for (int i = 0; i < 4096; i++) {
            assertEquals(estados.get(1), uniforme.get(i % 16, i / 256, (i / 16) % 16),
                    "la seccion uniforme no quedo uniforme");
        }
    }

    /**
     * [DELTA] LA LANDMINE DEL 2026-10-22, convertida en test: una seccion instalada como UNIFORME
     * (0 bits, storage inmutable) tiene que ACEPTAR escrituras posteriores de vanilla (las features,
     * los carvers y las menas escriben DESPUES del fill). Antes reventaba con
     * {@code IllegalArgumentException: The value 1 is not in the specified inclusive range 0..0}.
     */
    @Test
    void unaSeccionUniformeAceptaEscriturasDespues() {
        List<BlockState> estados = paleta();
        // Empaquetado sintetico: una sola seccion, uniforme, de agua.
        var emp = new OrganelliumCoralEscritura.Empaquetado(1, 1, 1,
                OrganelliumCoralEscritura.bitsDe(estados.size()), 512, new long[][]{new long[512]},
                new int[]{2}, new int[]{0}, new int[]{0}, new int[]{0}, new int[]{0});
        var contenedor = new PalettedContainer<>(net.minecraft.world.level.block.Block
                .BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
        OrganelliumCoralEscritura.instalarEn(contenedor, estados, emp, 0);
        assertEquals(estados.get(2), contenedor.get(0, 0, 0), "la seccion no quedo en agua");

        // vanilla escribe DESPUES: una mena, y luego un tercer estado (fuerza el crecimiento).
        contenedor.set(3, 4, 5, Blocks.STONE.defaultBlockState());
        assertEquals(Blocks.STONE.defaultBlockState(), contenedor.get(3, 4, 5),
                "la escritura posterior se perdio (storage inmutable sin resize)");
        contenedor.set(6, 7, 8, Blocks.DEEPSLATE.defaultBlockState());
        assertEquals(Blocks.DEEPSLATE.defaultBlockState(), contenedor.get(6, 7, 8),
                "el tercer estado no crecio la seccion");
        assertEquals(estados.get(2), contenedor.get(0, 0, 0), "el agua original se perdio");
        assertEquals(Blocks.STONE.defaultBlockState(), contenedor.get(3, 4, 5),
                "la mena se perdio al crecer la seccion");
    }
}
