// [DELTA] 2026-10-19: GATE OFFLINE DE LA REGLA DE LA ESQUINA (la luz no se cuela por las aristas).
//
// QUE VERIFICA (y POR QUE hace falta un test y no solo la sonda `[FieldProbe]`):
//   - La sonda `[FieldProbe]` compara el ATLAS DE LA GPU contra el espejo de CPU: verifica que los
//     dos lados DIGAN LO MISMO, no que digan lo correcto. Si los dos dijeran "la luz atraviesa el
//     muro", la sonda daria 0 desajustes y el bug seguiria vivo.
//   - Este test verifica lo correcto, con una rejilla de mentira y un caso CONCRETO por propiedad.
//
// LOS CASOS (son los que el General reporto):
//   1. La luz NO se cuela por la esquina donde se encuentran dos paredes (la diagonal entre dos
//      bloques opacos). Ese era EL bug.
//   2. La luz SI travels en diagonal sobre un suelo (una sola celda rozada solida NO tapa): si no,
//      una antorcha sobre el suelo no iluminaria en ninguna direccion diagonal.
//   3. Una pared recta tapa (el caso basico, que ya funcionaba).
//   4. El camino libre no tapa nada.
//
// EL ALGORITMO PROBADO ES EL MISMO QUE CORRE EN EL JUEGO (`VoxelOcclusion`), no una copia: el
// shader de Vulkan es el otro espejo y ahi no hay test offline (hace falta la GPU).
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoxelOcclusionTest {

    /** Una rejilla de bloques solidos, en coordenadas de bloque de mundo. */
    private static final class Grid implements VoxelOcclusion.Solid {
        private final Set<Long> solid = new HashSet<>();

        Grid add(int x, int y, int z) {
            solid.add(key(x, y, z));
            return this;
        }

        Grid addBox(int x0, int y0, int z0, int x1, int y1, int z1) {
            for (int x = x0; x <= x1; x++) {
                for (int y = y0; y <= y1; y++) {
                    for (int z = z0; z <= z1; z++) {
                        add(x, y, z);
                    }
                }
            }
            return this;
        }

        @Override
        public boolean solid(int bx, int by, int bz) {
            return solid.contains(key(bx, by, bz));
        }

        private static long key(int x, int y, int z) {
            // OJO: NO se puede empaquetar con shifts. Con coordenadas negativas el signo de `x` llena
            // los bits altos y el OR se come los de `y` y `z` => dos bloques distintos darian la
            // MISMA clave => la rejilla de mentira seria incorrecta y el test pasaria por el motivo
            // equivocado (o fallaria sin motivo). Aqui se mezcla con multiplicadores impares.
            long h = (long) x * 0x9E3779B97F4A7C15L;
            h ^= (long) y * 0xC2B2AE3D27D4EB4FL;
            h ^= (long) z * 0x165667B19E3779F9L;
            return h;
        }
    }

    /**
     * CASO 1 (EL BUG): dos paredes que se encuentran en una esquina dejan un hueco DIAGONAL. La luz
     * que va del emisor (a un lado) a la muestra (al otro) pasa exactamente por la arista.
     *
     * <p>La pared X son los bloques (5, y, z) y la pared Z son los bloques (x, y, 4). La diagonal
     * (4,4) -> (5,5) pasa por la arista que comparten: las dos celdas rozadas ((5,4) y (4,5)) estan
     * solidas => la luz NO puede pasar.
     */
    @Test
    void laLuzNoSeCuelaPorLaEsquinaDeDosParedes() {
        Grid grid = new Grid();
        for (int y = 0; y <= 8; y++) {
            for (int z = 0; z <= 8; z++) {
                grid.add(5, y, z);           // la pared X
                grid.add(z, y, 4);           // la pared Z
            }
        }
        // El emisor en (0,0,0) y la muestra en (9,9,9): la diagonal pasa por la arista (4,4)/(5,5).
        assertTrue(VoxelOcclusion.occluded(grid, 0, 0, 0, 9, 9, 9),
                "la luz no debe pasar por la esquina entre dos paredes");
    }

    /**
     * CASO 2 (EL CONTRAPESO): una sola celda rozada solida NO tapa la luz. Es el caso de un cuerpo
     * sobre el suelo: si la regla tapara con una sola celda, la antorcha no iluminaria en diagonal
     * y la escena quedaria a oscuras en las cuatro direcciones.
     */
    @Test
    void laLuzSiTravelsEnDiagonalSobreElSuelo() {
        Grid grid = new Grid();
        for (int x = -2; x <= 12; x++) {
            for (int z = -2; z <= 12; z++) {
                grid.add(x, 0, z);           // el suelo
            }
        }
        // El emisor en (0,1,0) (encima del suelo) y la muestra en (8,9,8): la diagonal rozará el
        // suelo, pero solo UNA celda por paso => la luz pasa.
        assertFalse(VoxelOcclusion.occluded(grid, 0, 1, 0, 8, 9, 8),
                "la luz tiene que viajar en diagonal sobre el suelo");
    }

    /** CASO 3: una pared recta tapa. */
    @Test
    void unaParedRectaTapa() {
        Grid grid = new Grid();
        for (int y = -2; y <= 6; y++) {
            for (int z = -2; z <= 6; z++) {
                grid.add(5, y, z);
            }
        }
        assertTrue(VoxelOcclusion.occluded(grid, 0, 0, 0, 10, 0, 0), "la pared tiene que tapar");
    }

    /** CASO 4: el camino libre no tapa nada. */
    @Test
    void elCaminoLibreNoTapa() {
        Grid grid = new Grid();
        assertFalse(VoxelOcclusion.occluded(grid, 0, 0, 0, 10, 10, 10), "el vacio no tapa");
    }

    /**
     * CASO 5: el emisor y la muestra en el MISMO bloque (o en bloques contiguos) no se sombrean a si
     * mismos. Sin este caso, un bloque solido que emite (una piedra luminosa) apagaria su propia luz.
     */
    @Test
    void elEmisorNoSeSombreaASiMismo() {
        Grid grid = new Grid();
        grid.add(3, 3, 3);
        assertFalse(VoxelOcclusion.occluded(grid, 3, 3, 3, 3, 3, 3), "el mismo bloque");
        assertFalse(VoxelOcclusion.occluded(grid, 3, 3, 3, 4, 3, 3), "el bloque contiguo");
    }

    /**
     * CASO 7 (EL BUG DEL SUELO, 2026-10-19 noche): el bloque que se ilumina es SOLIDO y esta dentro
     * del propio rayo. Con el march arrancando en la MUESTRA, la primera celda visitada es la del
     * propio bloque => el bloque se tapa a si mismo => el suelo de una sala con antorcha sale a 0
     * (medido en la escena "cueva": la pared se ilumina, el suelo no). Con el march arrancando en el
     * EMISOR, la celda visitada es la de AIRE => el bloque recibe la luz de su superficie.
     *
     * <p>Este caso es el que fija el ORDEN: {@code occluded(emisor, bloque)}.
     */
    @Test
    void laSuperficieDelSueloRecibeLaLuzDelEmisor() {
        Grid grid = new Grid();
        for (int x = -2; x <= 12; x++) {
            for (int z = -2; z <= 12; z++) {
                grid.add(x, 0, z);           // el suelo
            }
        }
        // El emisor (antorcha) en (0,1,0), sobre el suelo; la muestra es el bloque de suelo (2,0,2).
        assertFalse(VoxelOcclusion.occluded(grid, 0, 1, 0, 2, 0, 2),
                "la superficie del suelo tiene que recibir la luz de la antorcha");
    }

    /**
     * CASO 8 (EL CONTRAPESO DEL 7): un MURO de verdad en medio del camino sigue tapando. Con el
     * orden nuevo (emisor -> bloque) no se cuela luz por las paredes.
     */
    @Test
    void unMuroEnMedioDelCaminoSigueTapando() {
        Grid grid = new Grid();
        for (int x = -2; x <= 12; x++) {
            for (int z = -2; z <= 12; z++) {
                grid.add(x, 0, z);           // el suelo
            }
        }
        for (int y = 0; y <= 6; y++) {
            for (int z = -2; z <= 12; z++) {
                grid.add(5, y, z);          // el muro
            }
        }
        assertTrue(VoxelOcclusion.occluded(grid, 0, 1, 0, 10, 0, 0),
                "el muro tiene que tapar: la luz no se cuela por las paredes");
    }

    /**
     * CASO 6 (LA PARIDAD CON EL GLSL, POR TEXTO): el compute de Vulkan tiene que tener la MISMA regla.
     * No se puede ejecutar el shader sin GPU, pero se puede COMPROBAR que la regla esta escrita ahi:
     * si alguien cambia el shader y no el espejo, la sonda `[FieldProbe]` daria desajustes (y este
     * test daria la pista de POR QUE).
     *
     * <p>[DELTA] P2 (2026-10-20): LA REGLA DE LA ESQUINA VIVE EN EL INCLUDE COMPARTIDO
     * (`organellium_occlusion.glsl`), que usan el horneado Y el splat de la luz dinamica: si
     * divergieran, la luz de la antorcha en la mano se veria distinta de la del mundo. El test mira
     * el include (donde esta la regla) Y que los DOS computes lo INCLUYAN (si alguien lo copia en
     * vez de incluirlo, aparecen dos copias que pueden divergir).
     */
    @Test
    void elComputeDeVulkanTieneLaMismaReglaDeEsquina() throws Exception {
        String include = readShader("/assets/vulkanmod/shaders/include/organellium_occlusion.glsl");
        String bake = readShader("/assets/vulkanmod/shaders/basic/field_bake/field_bake.csh");
        String splat = readShader("/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh");
        assertTrue(include.contains("mov >= 2"), "la regla tiene que comprobar la esquina");
        assertTrue(include.contains("ivec3(px, oy, oz)"), "tiene que mirar la celda rozada");
        assertTrue(include.contains("ivec3(ox, py, oz)"), "tiene que mirar la celda rozada");
        assertTrue(include.contains("ivec3(ox, oy, pz)"), "tiene que mirar la celda rozada");
        // [DELTA] 2026-10-19 (noche): el ORDEN del march (emisor -> bloque) es parte de la regla: sin
        // esto el suelo no se ilumina. Si alguien lo da vuelta, este test lo dice.
        // [DELTA] P7 (2026-10-20): el march lleva el flag de la regla ESTRICTA de la esquina
        // (`strict`), asi que la llamada tiene 4 argumentos (los tres computes y el rebote).
        assertTrue(bake.contains("orgTransmitencia255(ep, blk, org, pc.pad != 0u)"),
                "el compute tiene que marchar del EMISOR a la muestra y ATENUAR por medios bloques");
        // [DELTA] P7 (2026-10-20): la regla ESTRICTA tiene que existir en el include (el flag del A/B
        // de la fuga de luz: un muro de un bloque tiene que tapar siempre, como en vanilla).
        assertTrue(include.contains("if (strict)"),
                "el include tiene que tener la regla estricta de la esquina");
        // [DELTA] P2: los DOS computes tienen que usar el MISMO include (una copia cada uno puede
        // divergir => la luz de la mano se veria distinta de la del mundo).
        assertTrue(bake.contains("#include \"organellium_occlusion.glsl\""),
                "el horneado tiene que incluir la oclusion compartida");
        assertTrue(splat.contains("#include \"organellium_occlusion.glsl\""),
                "el splat tiene que incluir la oclusion compartida");
    }

    /**
     * [DELTA] (2026-11-14) LOS MEDIOS BLOQUES ATENUAN, NO BLOQUEAN (el reporte del General).
     *
     * <p>Una rejilla con una capa de nieve (codigo 1) y una losa (codigo 2) en el camino: la luz
     * PASA, pero llega atenuada. Con la version de un bit las dos bloqueaban del todo, porque
     * `canOcclude()` responde que si a las dos. (o_O)</p>
     */
    @Test
    void unaLosaAtenuaLaMitadYNoBloquea() {
        OpacidadGrid grid = new OpacidadGrid();
        // Un plano de losas en x = 5 (el camino del emisor (0,0,0) a la muestra (10,0,0)).
        for (int y = -2; y <= 2; y++) {
            for (int z = -2; z <= 2; z++) {
                grid.add(5, y, z, VoxelOccupancy.MEDIO);
            }
        }
        int t = VoxelOcclusion.transmitencia(grid, 0, 0, 0, 10, 0, 0, false);
        assertTrue(t > 0, "una losa NO bloquea la luz");
        assertTrue(t <= 130, "una losa tiene que atenuar alrededor de la mitad, y dio " + t);
        assertFalse(VoxelOcclusion.occluded(grid, 0, 0, 0, 10, 0, 0, false),
                "el predicado binario tampoco la puede cortar");
    }

    /** [DELTA] (2026-11-14) Una capa de nieve deja pasar CASI toda la luz (es 1/8 de bloque). (o_-) */
    @Test
    void unaCapaDeNieveDejaPasarCasiTodaLaLuz() {
        OpacidadGrid grid = new OpacidadGrid();
        for (int y = -2; y <= 2; y++) {
            for (int z = -2; z <= 2; z++) {
                grid.add(5, y, z, VoxelOccupancy.FINO);
            }
        }
        int fino = VoxelOcclusion.transmitencia(grid, 0, 0, 0, 10, 0, 0, false);
        assertTrue(fino > 200, "una capa de nieve atenua poco, y dio " + fino);

        OpacidadGrid losa = new OpacidadGrid();
        for (int y = -2; y <= 2; y++) {
            for (int z = -2; z <= 2; z++) {
                losa.add(5, y, z, VoxelOccupancy.MEDIO);
            }
        }
        int medio = VoxelOcclusion.transmitencia(losa, 0, 0, 0, 10, 0, 0, false);
        assertTrue(fino > medio, "la nieve tiene que atenuar MENOS que una losa");
    }

    /** [DELTA] (2026-11-14) El cubo lleno sigue cortando en seco (no hay regresion). (o_-) */
    @Test
    void elCuboLlenoCortAEnSecoYDevuelveCero() {
        OpacidadGrid grid = new OpacidadGrid();
        for (int y = -2; y <= 2; y++) {
            for (int z = -2; z <= 2; z++) {
                grid.add(5, y, z, VoxelOccupancy.OPACO);
            }
        }
        assertTrue(VoxelOcclusion.transmitencia(grid, 0, 0, 0, 10, 0, 0, false) == 0,
                "un cubo lleno tapa del todo");
        assertTrue(VoxelOcclusion.occluded(grid, 0, 0, 0, 10, 0, 0, false),
                "y el predicado binario tiene que decir que si");
    }

    /** [DELTA] (2026-11-14) Dos losas seguidas atenuan el doble que una (el producto es por celda). (o_-) */
    @Test
    void dosLosaAtenuanElDobleQueUna() {
        OpacidadGrid una = new OpacidadGrid();
        for (int y = -2; y <= 2; y++) {
            for (int z = -2; z <= 2; z++) {
                una.add(5, y, z, VoxelOccupancy.MEDIO);
            }
        }
        OpacidadGrid dos = new OpacidadGrid();
        for (int y = -2; y <= 2; y++) {
            for (int z = -2; z <= 2; z++) {
                dos.add(5, y, z, VoxelOccupancy.MEDIO);
                dos.add(6, y, z, VoxelOccupancy.MEDIO);
            }
        }
        int t1 = VoxelOcclusion.transmitencia(una, 0, 0, 0, 10, 0, 0, false);
        int t2 = VoxelOcclusion.transmitencia(dos, 0, 0, 0, 10, 0, 0, false);
        assertTrue(t2 < t1, "dos losas atenuan mas que una (" + t2 + " contra " + t1 + ")");
        assertTrue(t2 > 0, "pero no la cortan");
    }

    /** [DELTA] (2026-11-14) El INDICE de la tabla de transmitancia tiene que ser el codigo. (o_-) */
    @Test
    void laTablaDeTransmitanciaEsMonotona() {
        assertTrue(VoxelOccupancy.TRANSMITANCIA[VoxelOccupancy.NADA] == 255, "nada = pasa entera");
        assertTrue(VoxelOccupancy.TRANSMITANCIA[VoxelOccupancy.FINO] > VoxelOccupancy.TRANSMITANCIA[VoxelOccupancy.MEDIO],
                "fino tiene que dejar pasar mas que medio");
        assertTrue(VoxelOccupancy.TRANSMITANCIA[VoxelOccupancy.MEDIO] > 0, "medio no corta");
        assertTrue(VoxelOccupancy.TRANSMITANCIA[VoxelOccupancy.OPACO] == 0, "opaco corta");
    }

    /** Una rejilla de OPACIDADES (0..3) en coordenadas de bloque de mundo. (o_-) */
    private static final class OpacidadGrid implements VoxelOcclusion.Opacidad {
        private final java.util.Map<Long, Integer> codigos = new java.util.HashMap<>();

        void add(int x, int y, int z, int codigo) {
            codigos.put(Grid.key(x, y, z), codigo);
        }

        @Override
        public int opacidad(int bx, int by, int bz) {
            Integer c = codigos.get(Grid.key(bx, by, bz));
            return c == null ? VoxelOccupancy.NADA : c;
        }
    }

    /** Lee un shader del classpath de recursos (los .csh/.glsl del mod). */
    private static String readShader(String path) throws Exception {
        try (java.io.InputStream in = VoxelOcclusionTest.class.getResourceAsStream(path)) {
            assertTrue(in != null, "no se encuentra el shader: " + path);
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
        }
    }
}