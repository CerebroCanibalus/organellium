// [DELTA] (2026-10-30) - Module: neoforge
//
// LA PUERTA DEL MESHER GREEDY.
//
// Lo que se fija, y por que cada cosa:
//  - EL NUMERO EXACTO de quads de formas conocidas. Es la unica forma de saber que el merge no se
//    ha comido caras (agujero) ni ha dejado de fundir (no gana nada). "Sale algo" no vale.
//  - QUE NO SE FUNDE LO QUE NO ES IGUAL. Dos caras con distinto bloque o distinta luz en un solo
//    quad = un manchon de color y de luz. Es el bug facil de este algoritmo y no da ningun error.
//  - EL WINDING, que era el hueco del mesher viejo: `MallaVoxelTest` comprobaba que los vertices
//    caen dentro de la seccion, NO hacia donde mira el quad. Un quad del reves lo descarta la GPU y
//    el terreno se ve hueco por dentro (landmine 31). Aqui se calcula la normal de verdad.
//  - QUE NUNCA EMITE MAS QUE EL INGENUO. El greedy puede empatar (un voxel suelto) pero nunca perder.
package team.visceral.organellium.worldgen.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MesherGreedyTest {

    /** La normal que DEBE tener cada cara (indice = constante CARA_* de `MallaVoxel`). (x_x) */
    private static final int[] NX = {1, -1, 0, 0, 0, 0};
    private static final int[] NY = {0, 0, 1, -1, 0, 0};
    private static final int[] NZ = {0, 0, 0, 0, 1, -1};

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static long piedra() {
        return Voxel.de(PaletaLod.id(Blocks.STONE.defaultBlockState()), 0, 0);
    }

    private static long tierra() {
        return Voxel.de(PaletaLod.id(Blocks.DIRT.defaultBlockState()), 0, 0);
    }

    private static LodSeccion llena(long v) {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    s.poner(x, y, z, v);
                }
            }
        }
        return s;
    }

    /** Cuantos quads de una cara concreta hay en la salida. (o_-) */
    private static int quadsDeCara(int[] out, int n, int cara) {
        int c = 0;
        for (int q = 0; q < n; q++) {
            if (out[q * MesherGreedy.STRIDE + MesherGreedy.IDX_CARA] == cara) {
                c++;
            }
        }
        return c;
    }

    /** Vacia: nada que dibujar. (o_-) */
    @Test
    void laSeccionVaciaNoTieneQuads() {
        assertEquals(0, MesherGreedy.caras(new LodSeccion(0, 0, 0, 0)));
    }

    /** Un voxel suelto no se puede fundir con nada: seis quads, los mismos que el ingenuo. (o_-) */
    @Test
    void unVoxelSueltoTieneSeisQuads() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        s.poner(5, 5, 5, piedra());

        assertEquals(6, MesherGreedy.caras(s));
    }

    /**
     * Un cubo macizo de 2x2x2: cada una de las 6 caras es un rectangulo de 2x2 => 6 quads. El
     * ingenuo da 24. Es la prueba de que el merge de verdad funde y de que no se come ninguna cara.
     * (⌒‿⌒)
     */
    @Test
    void unCuboMacizoSeFundeEnSeisQuads() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        for (int y = 0; y < 2; y++) {
            for (int z = 0; z < 2; z++) {
                for (int x = 0; x < 2; x++) {
                    s.poner(x, y, z, piedra());
                }
            }
        }

        assertEquals(24, MallaVoxel.caras(s), "el ingenuo: 6 caras x 4 quads");
        assertEquals(6, MesherGreedy.caras(s), "el greedy: 6 caras x 1 rectangulo");
    }

    /**
     * LA CUENTA QUE JUSTIFICA TODO EL CAMBIO. Seccion entera de piedra: el ingenuo emite 6.144
     * quads (6 caras de 32x32), el greedy SEIS. Es un factor 1.024 en el caso mas comun del terreno
     * (una capa coplanar), y es lo que hace que el nivel 0 (1 bloque por voxel) quepa en la arena.
     * (o_O)
     */
    @Test
    void laSeccionLlenaSeFundeEnSeisQuads() {
        LodSeccion s = llena(piedra());

        assertEquals(6 * LodSeccion.LADO * LodSeccion.LADO, MallaVoxel.caras(s), "el ingenuo");
        assertEquals(6, MesherGreedy.caras(s), "el greedy");
    }

    /**
     * DOS BLOQUES DISTINTOS NO SE FUNDEN. Si se fundieran, el quad tendria un solo `bloque` y la
     * mitad del terreno saldria del color de la otra mitad. Se comprueban las caras de ARRIBA, que
     * son las que se fundirian: 2 en vez de 1. (x_x)
     */
    @Test
    void dosBloquesDistintosNoSeFunden() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        s.poner(5, 5, 5, piedra());
        s.poner(6, 5, 5, tierra());

        int n = MesherGreedy.caras(s);
        int[] out = new int[n * MesherGreedy.STRIDE];
        assertEquals(n, MesherGreedy.emitir(s, out, 0));

        assertEquals(10, n, "5 caras por voxel: la junta se tapa y no se dibuja");
        assertEquals(2, quadsDeCara(out, n, MallaVoxel.CARA_MAS_Y),
                "las dos tapas NO se funden: distinto bloque");
    }

    /**
     * DOS LUCES DISTINTAS TAMPOCO. La luz va en el quad y el que pinta saca de ella el color: fundir
     * un voxel a cielo 15 con uno a 0 daria media cara iluminada como la otra media. (o_-)
     */
    @Test
    void dosLucesDistintasNoSeFunden() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        int bloque = PaletaLod.id(Blocks.STONE.defaultBlockState());
        s.poner(5, 5, 5, Voxel.deCielo(bloque, 0, true));
        s.poner(6, 5, 5, Voxel.deCielo(bloque, 0, false));

        int n = MesherGreedy.caras(s);
        int[] out = new int[n * MesherGreedy.STRIDE];
        MesherGreedy.emitir(s, out, 0);

        assertEquals(2, quadsDeCara(out, n, MallaVoxel.CARA_MAS_Y),
                "las dos tapas NO se funden: distinta luz");
    }

    /**
     * EL WINDING, LA PRUEBA QUE FALTABA. Para cada quad se calcula la normal real con la regla de la
     * mano derecha, `(B-A) x (C-A)`, y se compara con la que declara su cara. Un quad invertido da
     * el producto ESCALAR NEGATIVO: compila, cuenta bien, y la GPU lo descarta => terreno hueco por
     * dentro. (x_x)
     */
    @Test
    void elWindingApuntaHaciaFuera() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        s.poner(5, 5, 5, piedra());

        int[] out = new int[6 * MesherGreedy.STRIDE];
        int n = MesherGreedy.emitir(s, out, 0);
        assertEquals(6, n);

        for (int q = 0; q < n; q++) {
            int o = q * MesherGreedy.STRIDE;
            int cara = out[o + MesherGreedy.IDX_CARA];

            int ux = out[o + 3] - out[o];
            int uy = out[o + 4] - out[o + 1];
            int uz = out[o + 5] - out[o + 2];
            int vx = out[o + 6] - out[o];
            int vy = out[o + 7] - out[o + 1];
            int vz = out[o + 8] - out[o + 2];

            int nx = uy * vz - uz * vy;
            int ny = uz * vx - ux * vz;
            int nz = ux * vy - uy * vx;

            int escalar = nx * NX[cara] + ny * NY[cara] + nz * NZ[cara];
            assertTrue(escalar > 0, "quad " + q + " (cara " + cara + ") mira al reves: n=("
                    + nx + "," + ny + "," + nz + ")");

            // Y la normal tiene que ser PARALELA a la de la cara, no una mezcla. (o_-)
            assertEquals(0, Math.abs(nx) * (1 - Math.abs(NX[cara]))
                    + Math.abs(ny) * (1 - Math.abs(NY[cara]))
                    + Math.abs(nz) * (1 - Math.abs(NZ[cara])),
                    "quad " + q + " no es coplanar con su cara");
        }
    }

    /**
     * El winding tambien sobrevive al MERGE: un rectangulo de 32x32 tiene los mismos cuatro vertices
     * en el mismo orden, solo que mas lejos. Se comprueba en la seccion llena. (o_-)
     */
    @Test
    void elWindingSobreviveAlMerge() {
        LodSeccion s = llena(piedra());
        int n = MesherGreedy.caras(s);
        int[] out = new int[n * MesherGreedy.STRIDE];
        MesherGreedy.emitir(s, out, 0);

        assertEquals(6, n);
        for (int q = 0; q < n; q++) {
            int o = q * MesherGreedy.STRIDE;
            int cara = out[o + MesherGreedy.IDX_CARA];

            int ux = out[o + 3] - out[o];
            int uy = out[o + 4] - out[o + 1];
            int uz = out[o + 5] - out[o + 2];
            int vx = out[o + 6] - out[o];
            int vy = out[o + 7] - out[o + 1];
            int vz = out[o + 8] - out[o + 2];

            int nx = uy * vz - uz * vy;
            int ny = uz * vx - ux * vz;
            int nz = ux * vy - uy * vx;

            assertTrue(nx * NX[cara] + ny * NY[cara] + nz * NZ[cara] > 0,
                    "quad fundido " + q + " mira al reves");
        }
    }

    /** El quad lleva bloque y luz, que es de donde sale su color. (o_-) */
    @Test
    void elQuadLlevaBloqueYLuz() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        int bloque = PaletaLod.id(Blocks.STONE.defaultBlockState());
        s.poner(5, 5, 5, Voxel.deCielo(bloque, 0, true));

        int[] out = new int[6 * MesherGreedy.STRIDE];
        int n = MesherGreedy.emitir(s, out, 0);

        for (int q = 0; q < n; q++) {
            assertEquals(bloque, out[q * MesherGreedy.STRIDE + MesherGreedy.IDX_BLOQUE]);
            assertEquals(15, out[q * MesherGreedy.STRIDE + MesherGreedy.IDX_LUZ]);
        }
    }

    /** Los vertices caen DENTRO de la seccion, tambien los del rectangulo grande. (x_x) */
    @Test
    void losVerticesEstanDentroDeLaSeccion() {
        LodSeccion s = llena(piedra());
        int n = MesherGreedy.caras(s);
        int[] out = new int[n * MesherGreedy.STRIDE];
        MesherGreedy.emitir(s, out, 0);

        int tope = LodSeccion.LADO * s.bloquesPorVoxel();
        for (int q = 0; q < n; q++) {
            for (int v = 0; v < 4; v++) {
                for (int c = 0; c < 3; c++) {
                    int valor = out[q * MesherGreedy.STRIDE + v * 3 + c];
                    assertTrue(valor >= 0 && valor <= tope,
                            "vertice fuera: " + valor + " (tope " + tope + ")");
                }
            }
        }
    }

    /**
     * NUNCA MAS QUE EL INGENUO. Con una seccion mezclada (varios bloques y luces) el greedy puede
     * empatar, pero si alguna vez emitiera MAS seria un bug del merge y hay que verlo aqui, no en la
     * arena. (o_-)
     */
    @Test
    void nuncaEmiteMasQueElIngenuo() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        int a = PaletaLod.id(Blocks.STONE.defaultBlockState());
        int b = PaletaLod.id(Blocks.DIRT.defaultBlockState());
        int c = PaletaLod.id(Blocks.GRASS_BLOCK.defaultBlockState());

        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    // Un patron determinista y "rugoso": nada de una superficie plana, que es el
                    // caso facil. (o_-)
                    int h = (x * 31 + y * 17 + z * 7) & 7;
                    if (h > 4) {
                        continue;
                    }
                    int bloque = h < 2 ? a : (h < 4 ? b : c);
                    s.poner(x, y, z, Voxel.deCielo(bloque, 0, (h & 1) == 0));
                }
            }
        }

        int ingenuo = MallaVoxel.caras(s);
        int greedy = MesherGreedy.caras(s);

        assertTrue(ingenuo > 0, "la seccion de prueba tiene que tener caras");
        assertTrue(greedy <= ingenuo, "greedy=" + greedy + " > ingenuo=" + ingenuo);
    }

    /** Con roca en todo el exterior, ni una cara: el culling del vecino sigue valiendo. (o_O) */
    @Test
    void unVecinoSolidoSeComeTodo() {
        LodSeccion s = llena(piedra());
        long v = piedra();

        assertEquals(6, MesherGreedy.caras(s));
        assertEquals(0, MesherGreedy.caras(s, (x, y, z) -> v),
                "rodeada de roca: nada que dibujar");
    }

    /** Contar y escribir son el MISMO recorrido, o el buffer se queda corto. (x_x) */
    @Test
    void emitirDevuelveLoQueCuenta() {
        LodSeccion s = llena(piedra());

        int n = MesherGreedy.caras(s);
        int[] out = new int[n * MesherGreedy.STRIDE + 3 * MesherGreedy.STRIDE];

        int escritos = MesherGreedy.emitir(s, out, 3 * MesherGreedy.STRIDE);

        assertEquals(n, escritos);
        for (int i = 0; i < 3 * MesherGreedy.STRIDE; i++) {
            assertEquals(0, out[i], "no escribe antes de 'desde' (i=" + i + ")");
        }
    }

    /**
     * LA PRUEBA DE VERDAD: MISMA COBERTURA. El greedy no puede perder ni inventar una sola cara.
     *
     * <p>Se expande cada quad (del ingenuo y del greedy) a las celdas unitarias que cubre y se
     * comparan los dos conjuntos: `(cara, bloque, luz, x, y, z)`. Si son IGUALES, la geometria es la
     * misma cara a cara, con el mismo color, y la imagen no puede cambiar: el color es plano por quad.
     * Esto es mas fuerte que un `png_diff`, que ademas arrastra el ruido de la escena. (o_O)</p>
     */
    @Test
    void greedyCubreExactamenteLasMismasCaras() {
        for (int lvl = 0; lvl <= 1; lvl++) {
            LodSeccion s = mezclada(lvl);

            int nIngenuo = MallaVoxel.caras(s);
            int[] ingenuo = new int[nIngenuo * MesherGreedy.STRIDE];
            assertEquals(nIngenuo, MallaVoxel.emitir(s, ingenuo, 0));

            int nGreedy = MesherGreedy.caras(s);
            int[] greedy = new int[nGreedy * MesherGreedy.STRIDE];
            assertEquals(nGreedy, MesherGreedy.emitir(s, greedy, 0));

            var a = cobertura(s, ingenuo, nIngenuo);
            var b = cobertura(s, greedy, nGreedy);

            assertTrue(a.size() > 0, "nivel " + lvl + ": la seccion de prueba no tiene caras");
            assertEquals(a, b, "nivel " + lvl + ": la cobertura cambio");
        }
    }

    /**
     * Una seccion "rugosa" y con luces distintas: ni un plano (caso facil) ni un bloque unico. (o_-)
     */
    private static LodSeccion mezclada(int lvl) {
        LodSeccion s = new LodSeccion(lvl, 0, 0, 0);
        int a = PaletaLod.id(Blocks.STONE.defaultBlockState());
        int b = PaletaLod.id(Blocks.DIRT.defaultBlockState());
        int c = PaletaLod.id(Blocks.GRASS_BLOCK.defaultBlockState());

        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    int h = (x * 31 + y * 17 + z * 7) & 7;
                    if (h > 4) {
                        continue;
                    }
                    int bloque = h < 2 ? a : (h < 4 ? b : c);
                    s.poner(x, y, z, Voxel.deCielo(bloque, 0, (h & 1) == 0));
                }
            }
        }
        return s;
    }

    /**
     * Expande los quads a celdas unitarias. Un quad del ingenuo es 1x1; uno del greedy es
     * ancho x alto. En los dos casos la caja de sus esquinas tiene una arista de largo 0 (la normal)
     * y las otras dos de largo `ancho`/`alto`, asi que la misma expansion vale para los dos. (o_-)
     */
    private static java.util.Set<String> cobertura(LodSeccion s, int[] out, int n) {
        int escala = s.bloquesPorVoxel();
        java.util.Set<String> celdas = new java.util.HashSet<>();

        for (int q = 0; q < n; q++) {
            int o = q * MesherGreedy.STRIDE;
            int cara = out[o + MesherGreedy.IDX_CARA];
            int bloque = out[o + MesherGreedy.IDX_BLOQUE];
            int luz = out[o + MesherGreedy.IDX_LUZ];

            int x0 = Integer.MAX_VALUE;
            int y0 = Integer.MAX_VALUE;
            int z0 = Integer.MAX_VALUE;
            int x1 = Integer.MIN_VALUE;
            int y1 = Integer.MIN_VALUE;
            int z1 = Integer.MIN_VALUE;

            for (int k = 0; k < 4; k++) {
                int vx = out[o + k * 3] / escala;
                int vy = out[o + k * 3 + 1] / escala;
                int vz = out[o + k * 3 + 2] / escala;
                x0 = Math.min(x0, vx);
                x1 = Math.max(x1, vx);
                y0 = Math.min(y0, vy);
                y1 = Math.max(y1, vy);
                z0 = Math.min(z0, vz);
                z1 = Math.max(z1, vz);
            }

            for (int x = x0; x < Math.max(x0 + 1, x1); x++) {
                for (int y = y0; y < Math.max(y0 + 1, y1); y++) {
                    for (int z = z0; z < Math.max(z0 + 1, z1); z++) {
                        celdas.add(cara + ":" + bloque + ":" + luz + ":" + x + ":" + y + ":" + z);
                    }
                }
            }
        }
        return celdas;
    }

    /** Dos pasadas, la misma malla. (o_-) */
    @Test
    void esDeterminista() {        LodSeccion s = llena(piedra());
        s.poner(3, 3, 3, tierra());

        int n = MesherGreedy.caras(s);
        int[] a = new int[n * MesherGreedy.STRIDE];
        int[] b = new int[n * MesherGreedy.STRIDE];
        MesherGreedy.emitir(s, a, 0);
        MesherGreedy.emitir(s, b, 0);

        for (int i = 0; i < a.length; i++) {
            assertEquals(a[i], b[i], "difiere en " + i);
        }
    }
}
