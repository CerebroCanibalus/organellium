// [DELTA] MEMORIA (2026-12-10) - Module: neoforge
//
// LA PUERTA DEL MAPA DE UN SOLO ESCRITOR: que publique parejas ENTERAS, que crezca sin perder
// claves y que la puerta de escritor unico cuente lo que pasa.
//
// POR QUE EXISTE: es la pieza que sustituye al clon del motor de luz. Un mapa concurrente mal hecho
// no revienta: devuelve un valor de OTRA clave, y eso seria peor que el problema que arregla. La
// prueba que importa es la de lectores concurrentes con la invariante "valor == clave".
//
// ASCII puro. (o_-)
package team.visceral.organellium.memoria;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

class MapaGuiaTest {

    /** Poner, reemplazar, quitar y reponer (el hueco de la tumba se reusa). (o_-) */
    @Test
    void poneQuitaYRepone() {
        MapaGuia<String> m = new MapaGuia<>();
        assertNull(m.get(1L));
        assertNull(m.poner(1L, "uno"));
        assertEquals("uno", m.get(1L));
        assertEquals("uno", m.poner(1L, "otro"));
        assertEquals("otro", m.get(1L));
        assertEquals("otro", m.quitar(1L));
        assertNull(m.get(1L));
        assertNull(m.poner(1L, "vuelve"));
        assertEquals("vuelve", m.get(1L));
        assertTrue(m.tiene(1L));
        assertEquals(1, m.tamano());
    }

    /** Crecer (varios rehash) no pierde ni una clave. (o_-) */
    @Test
    void creceYConservaTodasLasClaves() {
        MapaGuia<Integer> m = new MapaGuia<>();
        for (int i = 0; i < 100_000; i++) {
            m.poner(i, i);
        }
        assertEquals(100_000, m.tamano());
        for (int i = 0; i < 100_000; i++) {
            assertEquals(i, m.get(i), "clave perdida en el rehash: " + i);
        }
    }

    /**
     * **UN LECTOR NUNCA VE UNA PAREJA QUE NO EXISTE.** Los valores son la propia clave, asi que
     * cualquier lectura no nula con valor distinto de la clave demuestra que la entrada se publico
     * a medias. Se fuerza el caso duro: el escritor mete y saca (rehashes y tumbas) mientras tres
     * hilos leen. (x_x)
     */
    @Test
    void unLectorNuncaVeUnaParejaQueNoExiste() throws InterruptedException {
        MapaGuia<Long> m = new MapaGuia<>(64);
        int n = 4096;
        for (int i = 0; i < n; i++) {
            m.poner(i, (long) i);
        }
        AtomicBoolean fallo = new AtomicBoolean();
        Thread[] lectores = new Thread[3];
        for (int t = 0; t < lectores.length; t++) {
            lectores[t] = new Thread(() -> {
                for (int r = 0; r < 300_000 && !fallo.get(); r++) {
                    long k = r % n;
                    Long v = m.get(k);
                    if (v != null && v != k) {
                        fallo.set(true);
                    }
                }
            });
            lectores[t].start();
        }
        for (int r = 0; r < 300_000; r++) {
            long k = r % n;
            if ((r & 1) == 0) {
                m.quitar(k);
            } else {
                m.poner(k, k);
            }
        }
        for (Thread t : lectores) {
            t.join();
        }
        assertFalse(fallo.get(), "un lector vio el valor de otra clave: la entrada no es atomica");
    }

    /** La puerta: el primer hilo no cuenta, el segundo distinto si. Y con dos escritores no se pierde nada. (o_-) */
    @Test
    void detectaUnSegundoEscritor() throws InterruptedException {
        MapaGuia<Integer> m = new MapaGuia<>();
        m.poner(1L, 1);
        assertEquals(0, m.conflictosDeEscritor(), "un solo hilo escribio: no hay conflicto");
        Thread t = new Thread(() -> m.poner(2L, 2));
        t.start();
        t.join();
        assertEquals(1, m.conflictosDeEscritor(), "el segundo hilo tiene que contarse");

        // Dos escritores a la vez: con el candado no se pierde ninguna clave. (x_x)
        MapaGuia<Integer> c = new MapaGuia<>();
        Thread a = new Thread(() -> {
            for (int i = 0; i < 20_000; i++) {
                c.poner(i, i);
            }
        });
        Thread b = new Thread(() -> {
            for (int i = 20_000; i < 40_000; i++) {
                c.poner(i, i);
            }
        });
        a.start();
        b.start();
        a.join();
        b.join();
        assertEquals(40_000, c.tamano(), "dos escritores concurrentes no pueden perder entradas");
        for (int i = 0; i < 40_000; i++) {
            assertEquals(i, c.get(i), "clave perdida con dos escritores: " + i);
        }
    }
}
