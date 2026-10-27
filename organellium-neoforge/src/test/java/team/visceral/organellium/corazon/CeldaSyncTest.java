// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.corazon;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.corazon.CeldaSync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-23) LA PUERTA DE LA SINCRONIZACION UNIFICADA.
 *
 * <p>Prueba las invariantes que el estado repartido NO podia garantizar (y que costaron medirlas en
 * vivo): interes idempotente, purga al completar, desperdicio CONTADO cuando la celda se queda sin
 * nadie antes de publicarse, y la alarma del atasco.
 */
class CeldaSyncTest {

    private static final long LEJOS = Long.MAX_VALUE;

    @Test
    void bitDentroDeLaCelda() {
        // La celda son 4x4 chunks: el bit tiene que caer en 0..15 y ser UNO por chunk.
        assertEquals(0, CeldaSync.bit(0, 0));
        assertEquals(1, CeldaSync.bit(1, 0));
        assertEquals(4, CeldaSync.bit(0, 1));
        assertEquals(15, CeldaSync.bit(3, 3));
        // Y dos chunks de columnas distintas no pueden compartir bit.
        assertEquals(CeldaSync.CHUNKS, 16);
    }

    @Test
    void elInteresEsIdempotenteYLaCeldaSePurgaAlCompletar() {
        CeldaSync c = new CeldaSync();
        assertTrue(c.pedir(0, LEJOS), "el primer interes de la celda pide encolarla");
        assertFalse(c.pedir(0, LEJOS), "el mismo chunk no vuelve a pedir la celda");
        assertFalse(c.pedir(1, LEJOS), "un chunk nuevo de una celda ya pedida no la re-encola");
        assertEquals(16, c.faltan());

        for (int i = 0; i < 16; i++) {
            c.servir(i);
        }
        assertEquals(0, c.faltan());
        assertTrue(c.cerrada(), "sin chunks pendientes la celda se CIERRA (antes no se purgaba)");
        assertEquals(16, c.servidos());
        assertEquals(0, c.cedidos());
    }

    @Test
    void servirEsIdempotente() {
        CeldaSync c = new CeldaSync();
        c.pedir(3, LEJOS);
        c.servir(3);
        c.servir(3);
        assertEquals(1, c.servidos(), "servir dos veces el mismo chunk cuenta UNA vez");
        assertEquals(15, c.faltan());
    }

    @Test
    void elDesperdicioSeCuentaSiSeCedeTodoAntesDePublicar() {
        long antes = CeldaSync.celdasCedidas();
        CeldaSync c = new CeldaSync();
        c.pedir(0, LEJOS);
        for (int i = 0; i < 16; i++) {
            c.ceder(i);           // todos se fueron a vanilla
        }
        assertEquals(0, c.faltan());
        assertTrue(c.cerrada());
        assertEquals(CeldaSync.Estado.CEDIDA, c.estado(),
                "sin publicar y sin chunks pendientes => la produccion seria DESPERDICIO");
        assertEquals(antes + 1, CeldaSync.celdasCedidas(), "el desperdicio queda CONTADO");
    }

    @Test
    void publicarNoResucitaUnaCeldaCedida() {
        CeldaSync c = new CeldaSync();
        c.pedir(0, LEJOS);
        for (int i = 0; i < 16; i++) {
            c.ceder(i);
        }
        c.publicar();
        assertEquals(CeldaSync.Estado.CEDIDA, c.estado(), "una celda que ya nadie queria no revive");
    }

    @Test
    void publicarAntesDeServirDejaLaCeldaListaYCierraAlServirTodo() {
        CeldaSync c = new CeldaSync();
        c.pedir(2, LEJOS);
        c.publicar();
        assertEquals(CeldaSync.Estado.LISTA, c.estado());
        for (int i = 0; i < 16; i++) {
            c.servir(i);
        }
        assertEquals(CeldaSync.Estado.CERRADA, c.estado(),
                "publicada y completa => CERRADA (no desperdicio)");
    }

    @Test
    void elPlazoGuardaElMinimoYLaAlarmaDetectaElAtasco() throws InterruptedException {
        CeldaSync c = new CeldaSync();
        long t0 = System.nanoTime();
        c.pedir(0, t0 + 5_000_000_000L);
        c.pedir(1, t0 + 1_000_000_000L);
        assertEquals(t0 + 1_000_000_000L, c.plazoNs(), "el plazo es el MINIMO de los pedidos");
        assertFalse(c.vencida(10_000_000_000L), "con 10 s de limite aun no esta atascada");
        Thread.sleep(5L);
        assertTrue(c.vencida(1L), "con 1 ns de limite SI: es la alarma del fallo silencioso");
    }

    @Test
    void fallarDevuelveLaCeldaAlaCola() {
        CeldaSync c = new CeldaSync();
        assertTrue(c.pedir(0, LEJOS));
        c.fallar();
        assertTrue(c.pedir(0, LEJOS), "tras un fallo la celda se puede volver a pedir");
    }
}
