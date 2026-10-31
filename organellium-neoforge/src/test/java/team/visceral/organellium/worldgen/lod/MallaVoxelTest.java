// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DE LA MALLA DE VOXELS.
//
// Lo que se fija aqui es el CULLING y la GEOMETRIA, que es donde se falla:
//  - contar caras de mas = sobre-dibujo (feo pero se ve); de menos = AGUJEROS (se ve peor).
//  - una cara girada al reves la descarta la GPU y el terreno aparece hueco por dentro (landmine 31:
//    el quad de arriba con (0,1,2/0,2,3) da normal -Y).
// Por eso los tests comprueban el NUMERO de caras de formas conocidas y que los vertices caen dentro
// de la seccion, no "que salga algo".
package team.visceral.organellium.worldgen.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MallaVoxelTest {

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static long piedra() {
        return Voxel.de(PaletaLod.id(Blocks.STONE.defaultBlockState()), 0, 0);
    }

    /** Una seccion vacia no tiene nada que dibujar. (o_-) */
    @Test
    void laSeccionVaciaTieneCeroCaras() {
        assertEquals(0, MallaVoxel.caras(new LodSeccion(0, 0, 0, 0)));
    }

    /** Un voxel suelto tiene sus SEIS caras. (o_-) */
    @Test
    void unVoxelSueltoTieneSeisCaras() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        s.poner(5, 5, 5, piedra());

        assertEquals(6, MallaVoxel.caras(s));
    }

    /**
     * Un cubo macizo de 2x2x2: las caras interiores se tapan entre si, quedan las 6 del cubo, 4
     * quads cada una. 24. Si el culling no mirase al vecino, saldrian 48. (o_O)
     */
    @Test
    void unCuboMacizoDeDosSoloMuestraSuCorteza() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        for (int y = 0; y < 2; y++) {
            for (int z = 0; z < 2; z++) {
                for (int x = 0; x < 2; x++) {
                    s.poner(x, y, z, piedra());
                }
            }
        }

        assertEquals(24, MallaVoxel.caras(s), "6 caras del cubo x 4 quads");
    }

    /**
     * La seccion ENTERA de piedra: solo se ve la corteza, 6 caras de 32x32 = 6.144. Es el caso que
     * caza el culling invertido (que daria 0) y el que no culea nada (que daria 196.608). (x_x)
     */
    @Test
    void laSeccionLlenaSoloMuestraLaCorteza() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        long v = piedra();
        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    s.poner(x, y, z, v);
                }
            }
        }

        assertEquals(6 * LodSeccion.LADO * LodSeccion.LADO, MallaVoxel.caras(s),
                "6 caras de 32x32");
    }

    /** Un voxel pegado a la esquina tambien muestra sus seis: fuera de la seccion es aire. (o_-) */
    @Test
    void elBordeDeLaSeccionNoSeTapa() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        s.poner(0, 0, 0, piedra());

        assertEquals(6, MallaVoxel.caras(s), "no se supone solido lo de fuera");
    }

    /** Emitir escribe exactamente lo que cuenta, con el stride pactado. (o_-) */
    @Test
    void emitirEscribeLoQueCuenta() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        s.poner(5, 5, 5, piedra());

        int n = MallaVoxel.caras(s);
        int[] out = new int[n * MallaVoxel.STRIDE + 3 * MallaVoxel.STRIDE];

        int escritos = MallaVoxel.emitir(s, out, 3 * MallaVoxel.STRIDE);

        assertEquals(n, escritos, "devuelve el numero de quads");
        // Los tres quads de delante no se tocan.
        for (int i = 0; i < 3 * MallaVoxel.STRIDE; i++) {
            assertEquals(0, out[i], "no escribe antes de 'desde' (i=" + i + ")");
        }
    }

    /** Los vertices caen DENTRO de la seccion: un quad fuera de rango es una cara perdida. (x_x) */
    @Test
    void losVerticesEstanDentroDeLaSeccion() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        s.poner(5, 5, 5, piedra());
        int[] out = new int[6 * MallaVoxel.STRIDE];

        MallaVoxel.emitir(s, out, 0);

        int tope = LodSeccion.LADO * s.bloquesPorVoxel();
        for (int q = 0; q < 6; q++) {
            for (int v = 0; v < 4; v++) {
                for (int c = 0; c < 3; c++) {
                    int valor = out[q * MallaVoxel.STRIDE + v * 3 + c];
                    assertTrue(valor >= 0 && valor <= tope,
                            "vertice fuera de la seccion: " + valor + " (tope " + tope + ")");
                }
            }
            int cara = out[q * MallaVoxel.STRIDE + 12];
            assertTrue(cara >= 0 && cara < 6, "cara fuera de rango: " + cara);
        }
    }

    /** Dos pasadas, la misma malla. (o_-) */
    @Test
    void esDeterminista() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        long v = piedra();
        for (int i = 0; i < 10; i++) {
            s.poner(i, i, i, v);
        }
        int n = MallaVoxel.caras(s);
        int[] a = new int[n * MallaVoxel.STRIDE];
        int[] b = new int[n * MallaVoxel.STRIDE];
        MallaVoxel.emitir(s, a, 0);
        MallaVoxel.emitir(s, b, 0);

        int difs = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) {
                difs++;
            }
        }
        assertEquals(0, difs, "dos pasadas, la misma malla");
    }

    /** El quad lleva la luz del voxel: sin eso el que pinta la cara no sabe iluminarla. (o_-) */
    @Test
    void elQuadLlevaLaLuzDelVoxel() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        int bloque = PaletaLod.id(Blocks.STONE.defaultBlockState());
        s.poner(5, 5, 5, Voxel.deCielo(bloque, 0, true));

        int[] out = new int[6 * MallaVoxel.STRIDE];
        MallaVoxel.emitir(s, out, 0);

        for (int q = 0; q < 6; q++) {
            assertEquals(15, out[q * MallaVoxel.STRIDE + MallaVoxel.IDX_LUZ],
                    "luz de cielo llena (quad " + q + ")");
            assertEquals(bloque, out[q * MallaVoxel.STRIDE + MallaVoxel.IDX_BLOQUE],
                    "y el bloque, que es lo que da el color (quad " + q + ")");
        }
    }

    /**
     * EL VECINO CULEA LA COSTURA. Una seccion LLENA rodeada de roca por todas partes no tiene ni una
     * cara visible: si el vecino no se mira, salen 6.144 caras de corteza que nadie ve. Es el ahorro
     * que hace que una celda quepa en la arena. (o_O)
     */
    @Test
    void unVecinoSolidoSeComeLaCorteza() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        long v = piedra();
        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    s.poner(x, y, z, v);
                }
            }
        }

        assertEquals(6 * LodSeccion.LADO * LodSeccion.LADO, MallaVoxel.caras(s),
                "sin vecino, la corteza entera");
        assertEquals(0, MallaVoxel.caras(s, (x, y, z) -> v),
                "con roca en todo el exterior, ni una cara");
    }
}
