// [DELTA] Organellium (2026-10-28) - Module: neoforge - POLISOMA: PUERTA DEL CBRNG.
//
// Lo que se afirma, y por que CADA cosa:
//   1. ESTA ES PHILOX4x32-10 DE VERDAD. Se comprueba contra los tres vectores de
//      `kat_vectors` de Random123 (DEShawResearch/random123, tests/kat_vectors), que son la
//      fuente publicada: gen(ctr, key) para el contador y la clave de los apuntes. Si la
//      implementacion fuera "una permutacion que parece ruido", estos tres vectores no saldrian.
//      Es la unica prueba de esta casa que no se puede aprobar siendo coherente consigo misma. (o_O)
//   2. MISMA ENTRADA => MISMOS ENTEROS, siempre: en orden, en desorden y en paralelo. Es el
//      contrato del plan s7.2 (a) mismo seed => mismo mundo y (c) contenido = f(x,z,seed).
//   3. Entradas vecinas dan salidas sin relacion (avalancha) y la salida NO es constante: si
//      `hash` ignorara algun parametro, el test lo ve. (x_x)
//   4. Las derivaciones (float/double/int) caen en su rango y no pierden bits. (o_-)
package team.visceral.organellium.polisoma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class PolisomaCbrngTest {

    /** Palabra hex sin signo, sin trampas de literal (`0xa4093822` es NEGATIVO en Java). (mu_mu) */
    private static int w(String hex) {
        return (int) Long.parseLong(hex, 16);
    }

    private static String h(int v) {
        return String.format("%08x", v);
    }

    /**
     * Comprueba los 4 enteros de una llamada contra el vector publicado.
     *
     * <p>EL ORDEN DE LOS CAMPOS (esto es lo que hace que el vector sea interpretable):
     * Random123 imprime `ctr[0] ctr[1] ctr[2] ctr[3] key[0] key[1]` y luego `out[0..3]`.
     * Aqui `clave` = key[0] en los 32 bits BAJOS y key[1] en los ALTOS. (o_-)
     */
    private static void kat(String ctr0, String ctr1, String ctr2, String ctr3,
                            String key0, String key1,
                            String o0, String o1, String o2, String o3) {
        long clave = ((long) w(key1) << 32) | ((long) w(key0) & 0xFFFFFFFFL);
        int[] out = new int[4];
        PolisomaCbrng.hash4(clave, w(ctr0), w(ctr1), w(ctr2), w(ctr3), out);
        String etiqueta = "ctr=(" + ctr0 + " " + ctr1 + " " + ctr2 + " " + ctr3 + ") key=("
                + key0 + " " + key1 + ")";
        assertEquals(o0, h(out[0]), "palabra 0 del KAT " + etiqueta);
        assertEquals(o1, h(out[1]), "palabra 1 del KAT " + etiqueta);
        assertEquals(o2, h(out[2]), "palabra 2 del KAT " + etiqueta);
        assertEquals(o3, h(out[3]), "palabra 3 del KAT " + etiqueta);
    }

    @Test
    void esPhilox4x32DiezSegunLosVectoresDeRandom123() {
        // Random123 tests/kat_vectors: gen(0,0); gen(ffff..., ffff...); gen(digitos_de_pi). (mu_mu)
        kat("00000000", "00000000", "00000000", "00000000",
                "00000000", "00000000",
                "6627e8d5", "e169c58d", "bc57ac4c", "9b00dbd8");

        kat("ffffffff", "ffffffff", "ffffffff", "ffffffff",
                "ffffffff", "ffffffff",
                "408f276d", "41c83b0e", "a20bc7c6", "6d5451fd");

        kat("243f6a88", "85a308d3", "13198a2e", "03707344",
                "a4093822", "299f31d0",
                "d16cfe09", "94fdcceb", "5001e420", "24126ea1");
    }

    @Test
    void losSesentaYCuatroBitsSonLasDosPrimerasPalabras() {
        // `hash` no puede inventarse una tercera ronda: es literalmente out[0] | out[1]<<32. (o_-)
        long clave = 0x0123456789ABCDEFL;
        int[] out = new int[4];
        PolisomaCbrng.hash4(clave, 7, 11, 13, 17, out);
        long esperado = ((long) out[0] & 0xFFFFFFFFL) | (((long) out[1] & 0xFFFFFFFFL) << 32);
        assertEquals(esperado, PolisomaCbrng.hash(clave, 7, 11, 13, 17));
    }

    @Test
    void mismaEntradaMismosEnterosEnOrdenYEnDesorden() {
        // El plan s7.2: "paralelizable (cada bloque sortea su numero, sin estado compartido)".
        // Esto es lo que hace que la GPU pueda repartir sin ordenar nada. (o_o)
        int n = 4096;
        long clave = 424242L;
        long[] directo = new long[n];
        for (int i = 0; i < n; i++) {
            directo[i] = PolisomaCbrng.hash(clave, i, 7, 11, 13);
        }
        long[] inverso = new long[n];
        for (int i = n - 1; i >= 0; i--) {
            inverso[i] = PolisomaCbrng.hash(clave, i, 7, 11, 13);
        }
        for (int i = 0; i < n; i++) {
            assertEquals(directo[i], inverso[i], "el indice " + i + " depende del orden");
        }
        // Y dos peticiones del mismo indice dan lo mismo (cero estado entre llamadas). (x_x)
        assertEquals(directo[123], PolisomaCbrng.hash(clave, 123, 7, 11, 13));
    }

    @Test
    void mismaEntradaMismosEnterosEnVariosHilos() throws Exception {
        int hilos = 8;
        int n = 2048;
        long[] esperado = new long[n];
        for (int i = 0; i < n; i++) {
            esperado[i] = PolisomaCbrng.hash(99L, i, -1, Integer.MIN_VALUE, Integer.MAX_VALUE);
        }
        ExecutorService pool = Executors.newFixedThreadPool(hilos);
        try {
            List<Future<long[]>> futuros = new ArrayList<>();
            for (int t = 0; t < hilos; t++) {
                final int desde = t * (n / hilos);
                final int hasta = (t + 1) * (n / hilos);
                futuros.add(pool.submit(() -> {
                    long[] trozo = new long[hasta - desde];
                    for (int i = desde; i < hasta; i++) {
                        trozo[i - desde] = PolisomaCbrng.hash(99L, i, -1,
                                Integer.MIN_VALUE, Integer.MAX_VALUE);
                    }
                    return trozo;
                }));
            }
            int i = 0;
            for (Future<long[]> f : futuros) {
                long[] trozo = f.get();
                for (long v : trozo) {
                    assertEquals(esperado[i++], v, "hilo con resultado distinto en " + i);
                }
            }
            assertEquals(n, i);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void cadaParametroDeLaClaveSeNota() {
        // Si algun parametro se ignorara (el error clasico al escribir Philox a mano), dos
        // entradas distintas darian lo mismo y el mundo dejaria de distinguir vecinos. (x_x)
        long base = PolisomaCbrng.hash(1L, 2, 3, 4, 5);
        assertNotEquals(base, PolisomaCbrng.hash(2L, 2, 3, 4, 5), "la clave no se nota");
        assertNotEquals(base, PolisomaCbrng.hash(1L, 9, 3, 4, 5), "c0 no se nota");
        assertNotEquals(base, PolisomaCbrng.hash(1L, 2, 9, 4, 5), "c1 no se nota");
        assertNotEquals(base, PolisomaCbrng.hash(1L, 2, 3, 9, 5), "c2 no se nota");
        assertNotEquals(base, PolisomaCbrng.hash(1L, 2, 3, 4, 9), "c3 no se nota");
        // Y las salidas no son constantes ni se repiten en un barrido corto (avalancha basta:
        // 20000 valores distintos de 20000 pedidos). (o_O)
        Set<Long> vistos = new HashSet<>();
        for (int i = 0; i < 20000; i++) {
            vistos.add(PolisomaCbrng.hash(2024L, i, 0, 0, 0));
        }
        assertEquals(20000, vistos.size(), "hay colisiones en 20000 indices consecutivos");
    }

    @Test
    void lasDerivacionesCaenEnSuRango() {
        long clave = 7L;
        for (int i = 0; i < 20000; i++) {
            long bits = PolisomaCbrng.hash(clave, i, 0, 0, 0);
            float f = PolisomaCbrng.aFloat(bits);
            double d = PolisomaCbrng.aDouble(bits);
            assertTrue(f >= 0.0F && f < 1.0F, "float fuera de [0,1): " + f);
            assertTrue(d >= 0.0 && d < 1.0, "double fuera de [0,1): " + d);
            for (int limite : new int[]{3, 9, 16, 64}) {
                int v = PolisomaCbrng.aInt(bits, limite);
                assertTrue(v >= 0 && v < limite, "aInt(" + limite + ") = " + v);
            }
        }
        // `aFloat` usa 24 bits: el valor maximo observable es (2^24-1)/2^24. (mu_mu)
        float max = 0.0F;
        double maxD = 0.0;
        for (int i = 0; i < 20000; i++) {
            long bits = PolisomaCbrng.hash(11L, i, 0, 0, 0);
            max = Math.max(max, PolisomaCbrng.aFloat(bits));
            maxD = Math.max(maxD, PolisomaCbrng.aDouble(bits));
        }
        assertTrue(max > 0.99F, "float sospechosamente concentrado: max=" + max);
        assertTrue(maxD > 0.99, "double sospechosamente concentrado: max=" + maxD);
    }
}
