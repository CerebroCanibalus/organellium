// [DELTA] (2026-10-28) ADR-0024: BANCO del resolutor (coste del ORACULO, no del sistema).
//
// POR QUE: el resolutor solo paga si su propio coste es despreciable frente a lo que sustituye.
// Si `resolver()` cuesta ~5 ms por chunk, la deuda de carvers NO se paga aunque el kernel vuele.
// Esto mide MECANICA (L8: el aislado ACUSA, no absuelve). El veredicto es del sistema completo.
//
// Numeros que publica (por seccion de 4096 celdas):
//   ofrecer    - ns por celda ofertada (atomic_min/max en Java puro).
//   resolver   - ns por seccion completa (paleta + indices + celdas vacias).
//   sparse     - lo mismo con el 10 % de celdas tocadas (el caso real de carvers/luz).
//
// Sin GPU y sin vanilla: no arranca el juego. (o_o)
package team.visceral.organellium.worldgen.celdas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

class ResolutorCeldasBenchTest {

    private static final int CELDAS = 4096; // 16x16x16
    private static final int SECCIONES = 200; // muestra suficiente para una media estable

    @Test
    void costeDelResolutorDensa() {
        medir("densa", 1.0);
    }

    @Test
    void costeDelResolutorDispersa() {
        medir("10 %", 0.10);
    }

    private static void medir(String etiqueta, double fraccion) {
        Random rnd = new Random(1234L);
        int[] celda = new int[CELDAS];
        int[] estado = new int[CELDAS];
        int muchas = (int) (CELDAS * fraccion);
        for (int i = 0; i < CELDAS; i++) {
            celda[i] = rnd.nextInt(CELDAS);
            estado[i] = 1 + rnd.nextInt(24);
        }

        // calentamiento (JIT): el primer pase no se mide nunca
        for (int s = 0; s < 20; s++) {
            unaSeccion(celda, estado, muchas, fraccion > 0.5);
        }

        long totalOfrecer = 0L;
        long totalResolver = 0L;
        long tocadas = 0L;
        for (int s = 0; s < SECCIONES; s++) {
            ResolutorCeldas.Seccion sec = new ResolutorCeldas.Seccion(CELDAS);
            long t0 = System.nanoTime();
            for (int i = 0; i < muchas; i++) {
                if (fraccion > 0.5) {
                    sec.ofrecerUltimo(celda[i], i, estado[i]);
                } else {
                    sec.ofrecerPrimero(celda[i], i, estado[i]);
                }
            }
            long t1 = System.nanoTime();
            ResolutorCeldas.Resuelta r = sec.resolver();
            long t2 = System.nanoTime();
            totalOfrecer += t1 - t0;
            totalResolver += t2 - t1;
            tocadas += r.celdasTocadas();
            assertTrue(r.paleta().length > 0, "una seccion con ofertas no puede quedar vacia");
            assertEquals(r.celdasTocadas(), contarTocadas(r), "indices y contador deben cuadrar");
        }
        double porSeccionUs = (totalOfrecer + totalResolver) / 1_000.0 / SECCIONES;
        double ofrecerNs = (double) totalOfrecer / (SECCIONES * muchas);
        double resolverUs = (double) totalResolver / 1_000.0 / SECCIONES;
        System.out.printf("[resolutor %s] ofrecer=%.1f ns/celda resolver=%.1f us/seccion total=%.1f us/seccion (tocadas=%d)%n",
                etiqueta, ofrecerNs, resolverUs, porSeccionUs, tocadas / SECCIONES);
        // Tope de cordura: si el resolutor costara como el camino que sustituye, no tendria sentido.
        assertTrue(porSeccionUs < 5_000.0, "resolver una seccion no puede costar 5 ms: " + porSeccionUs);
    }

    private static int contarTocadas(ResolutorCeldas.Resuelta r) {
        int n = 0;
        for (short i : r.indices()) {
            if (i >= 0) {
                n++;
            }
        }
        return n;
    }

    private static void unaSeccion(int[] celda, int[] estado, int muchas, boolean ultimo) {
        ResolutorCeldas.Seccion sec = new ResolutorCeldas.Seccion(CELDAS);
        for (int i = 0; i < muchas; i++) {
            if (ultimo) {
                sec.ofrecerUltimo(celda[i], i, estado[i]);
            } else {
                sec.ofrecerPrimero(celda[i], i, estado[i]);
            }
        }
        sec.resolver();
    }
}