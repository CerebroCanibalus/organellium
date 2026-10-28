// [DELTA] (2026-10-27) ADR-0020 / pastoreo-total P1. Gate del ESTADO por chunk: un unico ganador
// por clave con 8 hilos, orden ascendente determinista en los dos snapshots, completado
// idempotente y monotono, caido sin tocar status, tope exacto y limpiar sin resurreccion.
// Sin sleeps: CountDownLatch para el arranque simultaneo y para el join. (o_O)
package team.visceral.organellium.worldgen.pastor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.junit.jupiter.api.Test;

class EstadoTest {

    /** Claves sinteticas: el estado es un mapa opaco, no interpreta la posicion. (-_-) */
    private static long clave(int i) {
        return (i % 2 == 0) ? i : -i;
    }

    // === (a) CONCURRENCIA: exactamente un ganador por clave. (⌒‿⌒)

    @Test
    void ochoHilosProducenExactamenteUnGanadorPorClave() throws Exception {
        final int nClaves = 1000;
        final int nHilos = 8;
        PastorEstado estado = new PastorEstado(nClaves);
        for (int i = 0; i < nClaves; i++) {
            assertTrue(estado.registrar(i, 0), "alta " + i);
        }

        AtomicIntegerArray ganados = new AtomicIntegerArray(nClaves);
        CountDownLatch salida = new CountDownLatch(1);
        CountDownLatch fin = new CountDownLatch(nHilos);
        for (int t = 0; t < nHilos; t++) {
            Thread hilo = new Thread(() -> {
                try {
                    // Todos salen a la vez: maximiza el solape real del CAS. (o_O)
                    salida.await();
                    for (int i = 0; i < nClaves; i++) {
                        if (estado.reclamar(i, 5)) {
                            ganados.incrementAndGet(i);
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    fin.countDown();
                }
            }, "estado-test-" + t);
            hilo.setDaemon(true);
            hilo.start();
        }
        salida.countDown();
        assertTrue(fin.await(60, TimeUnit.SECONDS), "hilos colgados: deadlock en reclamar");

        for (int i = 0; i < nClaves; i++) {
            assertEquals(1, ganados.get(i),
                    "la clave " + i + " tuvo " + ganados.get(i) + " ganadores (debe haber 1)");
        }
        // Los 1000 vuelos quedaron vivos y reclamables: el estado no perdio ninguna clave. (^_^)
        assertEquals(nClaves, estado.clavesEnVuelo().length);
        assertEquals(nClaves, estado.tamano());
    }

    @Test
    void reclamarSobreClaveNoRegistradaEsFalso() {
        PastorEstado estado = new PastorEstado(4);
        assertFalse(estado.reclamar(77, 3));
        assertEquals(-1, estado.enVuelo(77));
        assertEquals(-1, estado.status(77));
        assertEquals(0, estado.tamano());
    }

    // === (b) DETERMINISMO: los dos snapshots van SIEMPRE ascendentes. (μ_μ)

    @Test
    void clavesYClavesEnVueloSiempreAscendentes() {
        final int n = 200;
        PastorEstado estado = new PastorEstado(n);
        long[] esperadas = new long[n];
        for (int i = 0; i < n; i++) {
            esperadas[i] = clave(i * 7 - 300);
        }
        // Alta en orden pseudoaleatorio con semilla fija: el mapa no hereda el orden. (o_O)
        int[] orden = new int[n];
        for (int i = 0; i < n; i++) {
            orden[i] = i;
        }
        Random azar = new Random(20261027L);
        for (int i = n - 1; i > 0; i--) {
            int j = azar.nextInt(i + 1);
            int tmp = orden[i];
            orden[i] = orden[j];
            orden[j] = tmp;
        }
        for (int i = 0; i < n; i++) {
            assertTrue(estado.registrar(esperadas[orden[i]], i), "alta " + i);
        }

        long[] ordenadas = esperadas.clone();
        java.util.Arrays.sort(ordenadas);
        for (int repeticion = 0; repeticion < 25; repeticion++) {
            assertArrayEquals(ordenadas, estado.claves(), "claves() fuera de orden en la rep " + repeticion);
        }

        // Vuelos en un subconjunto tambien desordenado: el snapshot filtra y ORDENA. (^o^)
        long[] enVuelo = {esperadas[3], esperadas[101], esperadas[7], esperadas[199], esperadas[0]};
        for (long k : enVuelo) {
            assertTrue(estado.reclamar(k, 4), "vuelo de " + k);
        }
        long[] enVueloOrdenadas = enVuelo.clone();
        java.util.Arrays.sort(enVueloOrdenadas);
        for (int repeticion = 0; repeticion < 25; repeticion++) {
            assertArrayEquals(enVueloOrdenadas, estado.clavesEnVuelo(),
                    "clavesEnVuelo() fuera de orden en la rep " + repeticion);
        }
    }

    @Test
    void losSnapshotsSonCopiasYNoVistas() {
        PastorEstado estado = new PastorEstado(8);
        estado.registrar(5, 1);
        long[] antes = estado.claves();
        antes[0] = 123456789L;
        assertFalse(estado.contiene(123456789L), "mutar el snapshot no toca el estado");
        estado.registrar(6, 1);
        assertEquals(1, antes.length, "el snapshot viejo no crece con el estado");
        assertArrayEquals(new long[] {5, 6}, estado.claves());
    }

    // === (c) COMPLETADO: idempotente y sin retroceso. (o_O)

    @Test
    void completadoEsIdempotenteYNoRetrocede() {
        PastorEstado estado = new PastorEstado(8);
        estado.registrar(1, 0);
        assertTrue(estado.reclamar(1, 5));
        estado.completado(1, 5);
        assertEquals(5, estado.status(1));
        assertEquals(-1, estado.enVuelo(1));

        estado.completado(1, 5);
        assertEquals(5, estado.status(1), "completado repetido no cambia nada");

        estado.completado(1, 3);
        assertEquals(5, estado.status(1), "un objetivo viejo NUNCA rebaja el status");

        // Tras completar, el chunk admite un vuelo nuevo. (⌒‿⌒)
        assertTrue(estado.reclamar(1, 6));
        estado.completado(1, 6);
        assertEquals(6, estado.status(1));
    }

    @Test
    void completadoSinVueloPrevioAvanzaStatus() {
        PastorEstado estado = new PastorEstado(8);
        estado.registrar(2, 2);
        estado.completado(2, 4);
        assertEquals(4, estado.status(2));
        assertEquals(-1, estado.enVuelo(2));
    }

    @Test
    void completadoSobreClaveAusenteNoResucita() {
        PastorEstado estado = new PastorEstado(8);
        estado.registrar(3, 1);
        assertTrue(estado.eliminar(3));
        estado.completado(3, 9);
        assertEquals(-1, estado.status(3));
        assertEquals(0, estado.tamano(), "completado no re-crea la celda eliminada");
    }

    // === (d) CAIDO: limpia el vuelo y NO toca status. (T_T)

    @Test
    void caidoLimpiaVueloSinTocarStatus() {
        PastorEstado estado = new PastorEstado(8);
        estado.registrar(4, 7);
        assertTrue(estado.reclamar(4, 8));
        assertEquals(8, estado.enVuelo(4));

        estado.caido(4, 8);
        assertEquals(-1, estado.enVuelo(4), "caido suelta el vuelo");
        assertEquals(7, estado.status(4), "caido NO toca status");
        assertTrue(estado.reclamar(4, 8), "tras caer se puede volver a reclamar el chunk");
    }

    @Test
    void caidoSobreClaveAusenteEsInocuo() {
        PastorEstado estado = new PastorEstado(8);
        estado.caido(404, 3);
        assertEquals(0, estado.tamano());
        assertEquals(-1, estado.enVuelo(404));
    }

    // === (e) TOPE. (o_o)

    @Test
    void topeExactoYDuplicadoNoReregistra() {
        PastorEstado estado = new PastorEstado(3);
        assertTrue(estado.registrar(1, 0));
        assertTrue(estado.registrar(2, 0));
        assertTrue(estado.registrar(3, 0));
        assertFalse(estado.registrar(4, 0), "tope lleno");
        assertEquals(3, estado.tamano());

        estado.completado(1, 2);
        assertFalse(estado.registrar(1, 9), "duplicado: no se re-registra");
        assertEquals(2, estado.status(1), "el duplicado no toca el status vivo");

        assertTrue(estado.eliminar(2));
        assertFalse(estado.eliminar(2), "eliminar dos veces devuelve false la segunda");
        assertTrue(estado.registrar(4, 0), "tras eliminar hay hueco en el tope");
        assertEquals(3, estado.tamano());
    }

    @Test
    void topeCeroNoRegistraNada() {
        PastorEstado estado = new PastorEstado(0);
        assertFalse(estado.registrar(1, 0));
        assertEquals(0, estado.tamano());
    }

    // === limpiar. (u_u)

    @Test
    void limpiarBorraTodoYNoDejaVuelosVivos() {
        PastorEstado estado = new PastorEstado(16);
        estado.registrar(1, 0);
        estado.registrar(2, 0);
        assertTrue(estado.reclamar(1, 5));
        estado.limpiar();
        assertEquals(0, estado.tamano());
        assertEquals(0, estado.claves().length);
        assertEquals(0, estado.clavesEnVuelo().length);
        assertEquals(-1, estado.status(1));
        // Un completado tardio de un hilo que aun corre no puede meter basura. (o_O)
        estado.completado(1, 5);
        assertEquals(0, estado.tamano());
    }
}