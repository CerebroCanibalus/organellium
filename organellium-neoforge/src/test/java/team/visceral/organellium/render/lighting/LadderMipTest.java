// [DELTA] (2026-11-16) - Module: neoforge
//
// LA PUERTA DE LA FASE 1 DE LUMINA POR CASCADAS: el MAX-MIP DE ALTURAS (atajo de oclusion).
//
// POR QUE EXISTE: la marcha de oclusion lejana recorre hasta ~60 pasos de 8 bloques por rayo. El atajo
// (max-mip) devuelve "claro" en O(1) cuando todo el terreno de la caja del rayo esta por debajo del
// rayo. Lo que hay que DEMOSTRAR no es que sea rapido (eso es un A/B), sino que NO CAMBIA EL RESULTADO:
// un atajo que aclara un rayo que la marcha exacta taparia seria una fuga de luz nueva.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;

import org.junit.jupiter.api.Test;

class LadderMipTest {

    /** Monta un terreno sintetico por chunk (con huecos sin dato). */
    private static void terreno(Random r, int base) {
        LadderHeights.limpiar();
        for (int cz = -20; cz <= 20; cz += 3) {
            for (int cx = -20; cx <= 20; cx += 3) {
                if (r.nextInt(5) == 0) {
                    continue;                       // hueco sin dato
                }
                LadderHeights.fijarAltura(cx, cz, base + r.nextInt(80) - 40);
            }
        }
    }

    /** El maximo CRUDO (altura + BIAS, 0 = sin dato) de una caja de texeles, a pelo. */
    private static int bruteCrudo(int t0x, int t0z, int t1x, int t1z) {
        int m = 0;
        for (int tz = t0z; tz <= t1z; tz++) {
            for (int tx = t0x; tx <= t1x; tx++) {
                int h = LadderHeights.altura(LadderHeights.texel(tx, tz));
                int crudo = (h == LadderHeights.SIN_DATO) ? 0 : h + LadderHeights.BIAS;
                if (crudo > m) {
                    m = crudo;
                }
            }
        }
        return m;
    }

    @Test
    void elNivelMasGruesoEsElMaximoGlobal() {
        Random r = new Random(12345);
        terreno(r, 70);
        int whole = LadderHeights.mipMaxEnTexeles(0, 0, LadderHeights.LADO - 1, LadderHeights.LADO - 1);
        int brute = bruteCrudo(0, 0, LadderHeights.LADO - 1, LadderHeights.LADO - 1);
        assertEquals(brute, whole, "el max-mip global (L7) tiene que ser el maximo de todas las alturas");
        assertTrue(whole > 0, "el terreno sintetico tiene datos");
    }

    @Test
    void elMipNuncaEsMenorQueLaCajaExacta() {
        Random r = new Random(7);
        terreno(r, 60);
        for (int k = 0; k < 300; k++) {
            int tx0 = r.nextInt(LadderHeights.LADO);
            int tz0 = r.nextInt(LadderHeights.LADO);
            int tx1 = Math.min(LadderHeights.LADO - 1, tx0 + r.nextInt(10));
            int tz1 = Math.min(LadderHeights.LADO - 1, tz0 + r.nextInt(10));
            int mip = LadderHeights.mipMaxEnTexeles(tx0, tz0, tx1, tz1);
            int brute = bruteCrudo(tx0, tz0, tx1, tz1);
            // El mip sobre-cubre (celda >= span), asi que puede ser MAYOR, nunca menor: es conservador.
            assertTrue(mip >= brute,
                    "el max-mip (" + mip + ") no puede ser menor que el maximo exacto de la caja (" + brute + ")");
        }
    }

    @Test
    void elAtajoNoCambiaElVeredictoDeLaMarcha() {
        Random r = new Random(99);
        for (int iter = 0; iter < 6; iter++) {
            terreno(r, 70);
            for (int k = 0; k < 3000; k++) {
                int ax = r.nextInt(2000) - 1000;
                int az = r.nextInt(2000) - 1000;
                int ay = r.nextInt(160) + 20;
                int bx = ax + r.nextInt(400) - 200;
                int bz = az + r.nextInt(400) - 200;
                int by = r.nextInt(160) + 20;
                boolean conAtajo = LadderHeights.bloquea(ax, ay, az, bx, by, bz);
                boolean exacto = LadderHeights.marchaExacta(ax, ay, az, bx, by, bz);
                assertEquals(exacto, conAtajo,
                        "EL ATAJO NO PUEDE CAMBIAR EL VEREDICTO: (" + ax + "," + ay + "," + az + ") -> ("
                                + bx + "," + by + "," + bz + ")");
            }
        }
    }

    @Test
    void unRayoMuyPorEncimaSiempreEstaClaro() {
        // Un rayo a Y=300 sobre un terreno de montanas de <=120: el atajo lo aclara seguro.
        Random r = new Random(3);
        terreno(r, 80);
        for (int k = 0; k < 500; k++) {
            int ax = r.nextInt(600) - 300;
            int az = r.nextInt(600) - 300;
            int bx = ax + r.nextInt(120) - 60;
            int bz = az + r.nextInt(120) - 60;
            assertTrue(!LadderHeights.bloquea(ax, 300, az, bx, 300, bz),
                    "un rayo a Y=300 sobre montanas de <=120 no puede estar tapado");
        }
    }

    @Test
    void lasConstantesDelMaxMipCoincidenConElShader() throws Exception {
        String kernel;
        try (java.io.InputStream in = getClass()
                .getResourceAsStream("/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh")) {
            assertTrue(in != null, "no se encuentra el kernel de la escalera");
            kernel = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
        }
        assertTrue(kernel.contains("const int MIP_BASE = " + LadderHeights.MIP_BASE + ";"),
                "MIP_BASE de Java y del shader tienen que ser el mismo");
        assertTrue(kernel.contains("const int MIP_LEVELS = " + LadderHeights.MIP_LEVELS + ";"),
                "MIP_LEVELS de Java y del shader tienen que ser el mismo");
        StringBuilder dims = new StringBuilder();
        StringBuilder offs = new StringBuilder();
        int total = 0;
        for (int l = 1; l <= LadderHeights.MIP_LEVELS; l++) {
            int dim = (LadderHeights.LADO + (1 << l) - 1) >> l;
            dims.append(l == 1 ? "" : ", ").append(dim);
            offs.append(l == 1 ? "" : ", ").append(total);
            total += dim * dim;
        }
        assertTrue(kernel.contains("int[" + LadderHeights.MIP_LEVELS + "](" + dims + ")"),
                "MIP_DIM del shader != Java: esperado (" + dims + ")");
        assertTrue(kernel.contains("int[" + LadderHeights.MIP_LEVELS + "](" + offs + ")"),
                "MIP_OFF del shader != Java: esperado (" + offs + ")");
    }
}
