package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.corazon.OrganelliumPoolUnico;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] I0 PUERTA: <b>UN SOLO DUENO DEL FILL</b>.
 *
 * <p>TRES INVARIANTES (las que evitan la sobre-suscripcion que el proyecto ya midio):
 * <ol>
 *   <li>el pool comun tiene <b>como mucho</b> el tope acordado (6) y nunca mas que los cores;</li>
 *   <li>pedirlo dos veces da <b>la misma instancia</b> (un dueno, no dos);</li>
 *   <li>con el motor coral el offloader de fases queda <b>apagado</b> (el fill es de la GPU:
 *       encenderlo seria el segundo dueno).</li>
 * </ol>
 * (o_O)
 */
class PoolUnicoTest {

    @Test
    void elPoolRespetaElTopeYLosCores() {
        int cores = Runtime.getRuntime().availableProcessors();
        int hilos = OrganelliumPoolUnico.hilos();
        assertTrue(hilos >= 1, "el pool tiene que tener al menos un hilo");
        assertTrue(hilos <= OrganelliumPoolUnico.TOPE,
                "el pool no puede pasar del tope acordado (" + OrganelliumPoolUnico.TOPE + "): "
                        + hilos);
        assertTrue(hilos <= cores,
                "un pool con mas hilos que cores no acelera: " + hilos + " > " + cores);
    }

    @Test
    void pedirElPoolDosVecesDaLaMismaInstancia() {
        ExecutorService a = OrganelliumPoolUnico.ejecutor();
        ExecutorService b = OrganelliumPoolUnico.ejecutor();
        assertNotNull(a, "el pool tiene que existir");
        assertSame(a, b, "el pool es UNO: dos duenos del mismo trabajo es lo que I0 elimina");
    }

    @Test
    void conElMotorCoralElOffloaderSeApaga() {
        assertTrue(OrganelliumPoolUnico.offloaderApagado(true),
                "con el coral encendido, el offloader de fases (el segundo pool) NO puede correr");
        assertTrue(!OrganelliumPoolUnico.offloaderApagado(false),
                "con el motor de CPU el offloader sigue disponible (es el comportamiento viejo)");
    }

    @Test
    void elFlagDecideSiElOffloaderUsaElPoolComun() {
        ExecutorService propio = Executors.newSingleThreadExecutor();
        try {
            ExecutorService usado = OrganelliumPoolUnico.ejecutorDelOffloader(propio);
            if (OrganelliumPoolUnico.UN_POOL) {
                assertSame(OrganelliumPoolUnico.ejecutor(), usado,
                        "con el flag encendido, el offloader y el fill comparten UN pool");
            } else {
                assertSame(propio, usado,
                        "sin el flag (default), el offloader conserva su pool (lo viejo)");
            }
        } finally {
            propio.shutdownNow();
        }
    }
}
