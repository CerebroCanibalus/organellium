// [DELTA] Organellium (2026-10-28) - Module: neoforge - G3.1 PUERTA DE PARIDAD del heightmap.
//
// Lo que se afirma (y por que es la unica forma honesta de probarlo):
//   1. `PolisomaHeightmap.calcular` da EXACTAMENTE las mismas alturas que el cuerpo de
//      `Heightmap.primeHeightmaps` de vanilla, columna a columna y tipo a tipo.
//   2. El reparto en N tramos da lo mismo que un solo tramo (no hay indices compartidos).
//
// COMO: el cuerpo de vanilla se transcribe VERBATIM - incluidos los dos detalles que parecen
// estado compartido y que la cabecera de `PolisomaHeightmap` justifica: la `ObjectList` que se
// vuelve a LLENAR en cada columna y el `objectListIterator.back(i)`. Si la afirmacion "cada
// (columna,tipo) es independiente" fuera falsa, esta transcripcion lo vera y el test cae. (o_o)
//
// El mundo sintetico es determinista (LCG) y esta elegido para tocar TODOS los predicados de
// `Heightmap.Types`: piedra (opaca y con colision), agua (no aire, sin colision, con fluido),
// hojas (con colision pero excluidas por MOTION_BLOCKING_NO_LEAVES), hierba alta (ni aire ni
// colision ni fluido) y columnas ENTERAS de aire, que son las que ejercitan el camino en el que
// vanilla deja tipos colgando en la lista. (x_x)
package team.visceral.organellium.polisoma;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.ObjectListIterator;
import java.util.function.Predicate;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;

class PolisomaHeightmapTest {

    private static final int MIN_Y = -64;
    private static final int ALTURA_MUNDO = 96;
    private static final int ARRIBA = MIN_Y + ALTURA_MUNDO;

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
    }

    // ------------------------------------------------------------------ mundo sintetico (o_-)

    /** Mezcla entera determinista (nada de `new Random()`: el test tiene que ser reproducible). (o_-) */
    private static int mezcla(int a, int b) {
        int h = a * 0x27D4EB2D ^ b * 0x165667B1;
        h ^= h >>> 15;
        h *= 0x2545F491;
        h ^= h >>> 13;
        return h;
    }

    /**
     * Mundo de bloques: por columna, un `tope` (o -1 = columna entera de aire) y, debajo, un
     * reparto de piedra/agua/hojas/hierba. (o_O)
     */
    private static PolisomaHeightmap.Bloque mundo() {
        BlockState piedra = Blocks.STONE.defaultBlockState();
        BlockState agua = Blocks.WATER.defaultBlockState();
        BlockState hojas = Blocks.OAK_LEAVES.defaultBlockState();
        BlockState hierba = Blocks.SHORT_GRASS.defaultBlockState();
        BlockState aire = Blocks.AIR.defaultBlockState();
        return (x, y, z) -> {
            if (y < MIN_Y || y >= ARRIBA) {
                return aire;
            }
            int col = mezcla(x, z);
            if ((col & 7) == 0) {
                return aire; // 1/8 de columnas sin nada: ejercita el camino "tipo colgado"
            }
            int tope = MIN_Y + Math.floorMod(col >>> 3, ALTURA_MUNDO);
            if (y > tope) {
                return aire;
            }
            int que = mezcla(col ^ y, y * 31 + x * 7 + z) & 15;
            if (que < 11) {
                return piedra;
            }
            if (que < 13) {
                return agua;
            }
            if (que < 15) {
                return hojas;
            }
            return hierba;
        };
    }

    // ------------------------------------------------------------------ vanilla verbatim (o_O)

    /**
     * Transcripcion LITERAL de `Heightmap.primeHeightmaps` (extract L38-72) sobre el mundo
     * abstracto. Lo unico cambiado es que "escribir la altura" anota en `h[t][col]` en vez de
     * llamar a `Heightmap.setHeight` (no hace falta un ChunkAccess para el contrato). (^o^)
     */
    private static int[][] vanilla(PolisomaHeightmap.Bloque mundo, Heightmap.Types[] tipos) {
        int i = tipos.length;
        ObjectList<Integer> objectlist = new ObjectArrayList<>(i);
        ObjectListIterator<Integer> it = objectlist.iterator();
        int j = ARRIBA;
        int[][] h = new int[tipos.length][PolisomaHeightmap.COLUMNAS];

        for (int k = 0; k < 16; k++) {
            for (int l = 0; l < 16; l++) {
                for (int t = 0; t < tipos.length; t++) {
                    objectlist.add(t);
                }
                for (int i1 = j - 1; i1 >= MIN_Y; i1--) {
                    BlockState blockstate = mundo.en(k, i1, l);
                    if (!blockstate.is(Blocks.AIR)) {
                        while (it.hasNext()) {
                            int t = it.next();
                            if (tipos[t].isOpaque().test(blockstate)) {
                                h[t][k + (l << 4)] = i1 + 1 - MIN_Y;
                                it.remove();
                            }
                        }
                        if (objectlist.isEmpty()) {
                            break;
                        }
                        it.back(i);
                    }
                }
            }
        }
        return h;
    }

    /** El camino nuevo, con el reparto pedido. (o_-) */
    private static int[][] nuevo(PolisomaHeightmap.Bloque mundo, Heightmap.Types[] tipos, int hilos) {
        @SuppressWarnings("unchecked")
        Predicate<BlockState>[] predicados = new Predicate[tipos.length];
        for (int t = 0; t < tipos.length; t++) {
            predicados[t] = tipos[t].isOpaque();
        }
        int[] off = new int[tipos.length * PolisomaHeightmap.COLUMNAS];
        int resto = PolisomaHeightmap.COLUMNAS % hilos;
        int tam = PolisomaHeightmap.COLUMNAS / hilos;
        int desde = 0;
        for (int s = 0; s < hilos; s++) {
            int hasta = desde + tam + (s < resto ? 1 : 0);
            PolisomaHeightmap.calcular(mundo, predicados, desde, hasta, MIN_Y, ARRIBA, off, tipos.length);
            desde = hasta;
        }
        int[][] h = new int[tipos.length][PolisomaHeightmap.COLUMNAS];
        for (int t = 0; t < tipos.length; t++) {
            System.arraycopy(off, t << 8, h[t], 0, PolisomaHeightmap.COLUMNAS);
        }
        return h;
    }

    // ------------------------------------------------------------------ puertas (^o^)

    @Test
    void lasAlturasSonLasDeVanillaEnLosSeisTipos() {
        Heightmap.Types[] tipos = Heightmap.Types.values();
        PolisomaHeightmap.Bloque mundo = mundo();
        int[][] esperado = vanilla(mundo, tipos);
        int[][] obtenido = nuevo(mundo, tipos, 1);
        for (int t = 0; t < tipos.length; t++) {
            assertArrayEquals(esperado[t], obtenido[t],
                    "tipo " + tipos[t] + " difiere del cuerpo de vanilla");
        }
    }

    @Test
    void elRepartoEnTramosNoCambiaNada() {
        Heightmap.Types[] tipos = Heightmap.Types.values();
        PolisomaHeightmap.Bloque mundo = mundo();
        int[][] secuencial = nuevo(mundo, tipos, 1);
        for (int hilos : new int[]{2, 3, 4, 8}) {
            int[][] repartido = nuevo(mundo, tipos, hilos);
            for (int t = 0; t < tipos.length; t++) {
                assertArrayEquals(secuencial[t], repartido[t],
                        "con " + hilos + " tramos el tipo " + tipos[t] + " cambio");
            }
        }
    }

    @Test
    void elMundoSinteticoTocaTodasLasRamas() {
        Heightmap.Types[] tipos = Heightmap.Types.values();
        PolisomaHeightmap.Bloque mundo = mundo();
        int[][] h = vanilla(mundo, tipos);
        int wg = h[Heightmap.Types.WORLD_SURFACE_WG.ordinal()][0];
        // (1) hay columnas SIN match (offset 0 = default de vanilla): el caso "tipo colgado". (o_-)
        int vacias = 0;
        for (int col = 0; col < PolisomaHeightmap.COLUMNAS; col++) {
            if (h[Heightmap.Types.WORLD_SURFACE_WG.ordinal()][col] == 0) {
                vacias++;
            }
        }
        assertTrue(vacias > 0 && vacias < PolisomaHeightmap.COLUMNAS,
                "el mundo de prueba debe tener columnas vacias Y llenas (vacias=" + vacias + ")");
        // (2) el agua separa OCEAN_FLOOR (colision) de MOTION_BLOCKING (colision o fluido). (mu_mu)
        boolean distinto = false;
        for (int col = 0; col < PolisomaHeightmap.COLUMNAS; col++) {
            if (h[Heightmap.Types.OCEAN_FLOOR_WG.ordinal()][col]
                    != h[Heightmap.Types.MOTION_BLOCKING.ordinal()][col]) {
                distinto = true;
                break;
            }
        }
        assertTrue(distinto, "el agua debe separar OCEAN_FLOOR de MOTION_BLOCKING");
        // (3) y las hojas separan MOTION_BLOCKING de MOTION_BLOCKING_NO_LEAVES. (x_x)
        boolean hojas = false;
        for (int col = 0; col < PolisomaHeightmap.COLUMNAS; col++) {
            if (h[Heightmap.Types.MOTION_BLOCKING.ordinal()][col]
                    != h[Heightmap.Types.MOTION_BLOCKING_NO_LEAVES.ordinal()][col]) {
                hojas = true;
                break;
            }
        }
        assertTrue(hojas, "las hojas deben separar MOTION_BLOCKING de su variante sin hojas");
        assertTrue(wg >= 0, "altura fuera de rango: " + wg);
    }

    @Test
    void laBanderaSeLeeVigente() {
        // Landmine 18: si esto estuviera en un `static final` horneado, el A/B correria dos veces
        // el mismo brazo. Aqui se comprueba que conmuta EN CALIENTE. (o_O)
        System.clearProperty(PolisomaHeightmap.FLAG);
        assertFalse(PolisomaHeightmap.enabled(), "el default debe ser OFF");
        System.setProperty(PolisomaHeightmap.FLAG, "true");
        try {
            assertTrue(PolisomaHeightmap.enabled());
        } finally {
            System.clearProperty(PolisomaHeightmap.FLAG);
        }
        assertFalse(PolisomaHeightmap.enabled());
    }

    @Test
    void losHilosSonUnEnteroPositivoYAcotado() {
        int h = PolisomaHeightmap.hilos();
        assertTrue(h >= 1, "hilos=" + h);
        assertTrue(h <= 8, "hilos=" + h + " supera el techo de 8");
        System.setProperty(PolisomaHeightmap.FLAG_HILOS, "99");
        try {
            assertEquals(8, PolisomaHeightmap.hilos(), "el techo de 8 debe aplicarse");
        } finally {
            System.clearProperty(PolisomaHeightmap.FLAG_HILOS);
        }
        System.setProperty(PolisomaHeightmap.FLAG_HILOS, "1");
        try {
            assertEquals(1, PolisomaHeightmap.hilos());
        } finally {
            System.clearProperty(PolisomaHeightmap.FLAG_HILOS);
        }
    }
}
