// [DELTA] (2026-10-28) C0 DE CAUCE-V, PRIMERA VEZ MEDIDO: la maquina de estados, sin GPU.
//
// POR QUE EXISTE ESTE TEST: el port de Cauce a Vulkan entrego C0 con 15 banderas y CERO
// verificacion de runtime. La puerta C0 pide `[sync] huerfanos=0` y `espera_media_ms < 0,2` en un
// cliente, y eso no se puede hacer aqui; lo que SI se puede -- y es lo que estaba sin probar --
// es la logica: que un semaforo binario no se vuelva a senalar mientras tenga una espera pendiente
// (VUID-vkQueueSubmit-pSignalSemaphores-00067), que el reciclaje sea por ESTADO REAL y no por
// indice de frame, que los fences se apunten POR FRAME, y que al agotarse el presupuesto se cuente
// el huerfano y se espere sin limite.
//
// Lo que este test NO dice: nada sobre el driver. Un `VkSemaphore` de verdad, un submit de verdad
// y un fence de verdad siguen sin ejecutarse (ver docs/plans/cauce-vulkan-port.md). (o_O)
package team.visceral.organellium.render.bridge.cauce.vk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.vulkanmod.vulkan.queue.CommandPool;
import net.vulkanmod.vulkan.util.VUtil;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;

class CauceFrameSyncTest {

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
    }

    private static final long SIN_LIMITE = VUtil.UINT64_MAX;

    /** Enlace falso: los semaforos son numeros, los fences son numeros, nada toca Vulkan. (o_-) */
    private static final class EnlaceFalso implements CauceFrameSync.Enlace {
        private long proximoSem = 1000L;
        private long proximoFence = 5000L;
        private final Set<Long> senalados = new HashSet<>();
        final List<Long> destruidos = new ArrayList<>();
        final List<Long> esperas = new ArrayList<>();
        int creados;
        int reinicios;
        int esperasConTope;
        boolean vencePresupuesto;

        @Override
        public long crearSemaforo() {
            this.creados++;
            return this.proximoSem++;
        }

        @Override
        public void destruirSemaforo(long handle) {
            this.destruidos.add(handle);
        }

        @Override
        public boolean fenceSenalado(long fence) {
            return fence == 0L || this.senalados.contains(fence);
        }

        @Override
        public boolean esperarFences(long[] fences, int n, long timeoutNanos) {
            this.esperas.add(timeoutNanos);
            if (timeoutNanos != SIN_LIMITE) {
                this.esperasConTope++;
                if (this.vencePresupuesto) {
                    return false;
                }
            }
            for (int i = 0; i < n; i++) {
                this.senalados.add(fences[i]);
            }
            return true;
        }

        @Override
        public long fenceDe(CommandPool.CommandBuffer commandBuffer) {
            return this.proximoFence++;
        }

        @Override
        public void reiniciar(CommandPool.CommandBuffer commandBuffer) {
            this.reinicios++;
        }
    }

    // ------------------------------------------------------------------ pool de semaforos

    @Test
    void elSemaforoNoSeReutilizaHastaQueSuConsumidorSenala() {
        EnlaceFalso enlace = new EnlaceFalso();
        CauceFrameSync sync = new CauceFrameSync(2, enlace);

        long s1 = sync.reserveSemaphore(0);
        assertEquals(1000L, s1, "el primer semaforo sale del pool");
        assertEquals(1, sync.pendingSemaphoreCount(0));
        assertEquals(s1, sync.pendingSemaphore(0, 0),
                "el submit de graphics tiene que esperar exactamente ese semaforo");

        // El submit de graphics ya lo espera: CONSUMED con el fence 777 (que aun NO senalo). (o_-)
        sync.clearPendingSemaphores(0, 777L);
        assertEquals(0, sync.pendingSemaphoreCount(0));

        long s2 = sync.reserveSemaphore(0);
        assertNotEquals(s1, s2, "senalar un semaforo con una espera pendiente es UB (VUID 00067)");
        assertEquals(2, enlace.creados, "el pool crece: no habia ningun slot libre de verdad");
    }

    @Test
    void elEventoDelFenceLiberaElSemaforoYElPoolNoCrece() {
        EnlaceFalso enlace = new EnlaceFalso();
        CauceFrameSync sync = new CauceFrameSync(2, enlace);

        long s1 = sync.reserveSemaphore(0);
        sync.clearPendingSemaphores(0, 777L);

        // `onFrameWaited` es el evento exacto: el fence del submit que lo esperaba senalo. (^-^)
        sync.releaseConsumedBy(777L);
        long s3 = sync.reserveSemaphore(0);

        assertEquals(s1, s3, "el slot tiene que volver a usarse: se recicla por estado real");
        assertEquals(1, enlace.creados, "con el reciclaje correcto el pool se queda en 1");
        assertEquals(1, sync.pendingSemaphoreCount(0));

        // Y un fence DISTINTO no libera nada. (x_x)
        sync.clearPendingSemaphores(0, 888L);
        long s4 = sync.reserveSemaphore(0);
        assertNotEquals(s3, s4, "el fence 888 no es el consumidor de s3");
        assertEquals(2, enlace.creados);
    }

    @Test
    void elFenceYaSenaladoLiberaElSlotSinEsperarElEvento() {
        EnlaceFalso enlace = new EnlaceFalso();
        CauceFrameSync sync = new CauceFrameSync(2, enlace);

        long s1 = sync.reserveSemaphore(0);
        sync.clearPendingSemaphores(0, 888L);
        enlace.senalados.add(888L); // el fence del consumidor YA senalo (o_-)

        long s2 = sync.reserveSemaphore(0);
        assertEquals(s1, s2, "CONSUMED + fence senalado = FREE sin pasar por el evento");
        assertEquals(1, enlace.creados);
    }

    @Test
    void elTechoPorFrameCaeAlCaminoLegacyYSeConsume() {
        EnlaceFalso enlace = new EnlaceFalso();
        CauceFrameSync sync = new CauceFrameSync(2, enlace);

        for (int i = 0; i < 32; i++) {
            assertNotEquals(0L, sync.reserveSemaphore(0), "el semaforo " + i + " no cabe");
        }

        assertEquals(0L, sync.reserveSemaphore(0),
                "pasado el techo de 32 hay que caer al pool legacy, no crecer sin freno");
        assertTrue(sync.takeLegacyWaitFor(0), "ese frame tiene que esperar tambien el pool legacy");
        assertFalse(sync.takeLegacyWaitFor(0), "el flag se consume: no queda pegado");
        assertFalse(sync.takeLegacyWaitFor(1), "el frame vecino no se contagia");
    }

    @Test
    void unFrameNoEsperaALosFencesDeOtro() {
        EnlaceFalso enlace = new EnlaceFalso();
        CauceFrameSync sync = new CauceFrameSync(2, enlace);

        sync.track(0, null, sync.reserveSemaphore(0));
        sync.track(0, null, sync.reserveSemaphore(0));

        assertTrue(sync.waitFrame(1, 1_000_000L), "el frame 1 no tiene fences: vuelve en el acto");
        assertEquals(0, enlace.esperas.size(), "no puede haber esperado nada");
        assertEquals(0, enlace.reinicios);

        assertTrue(sync.waitFrame(0, 1_000_000L));
        assertEquals(1, enlace.esperasConTope, "una sola espera acotada por frame");
        assertEquals(2, enlace.reinicios, "se reciclan los DOS command buffers del frame");

        // Idempotente: sin fences no hay espera ni reciclaje. (mu_mu)
        assertTrue(sync.waitFrame(0, 1_000_000L));
        assertEquals(1, enlace.esperasConTope);
        assertEquals(2, enlace.reinicios);
    }

    @Test
    void elPresupuestoAgotadoCuentaHuerfanoYEsperaSinLimite() {
        EnlaceFalso enlace = new EnlaceFalso();
        CauceFrameSync sync = new CauceFrameSync(2, enlace);

        sync.track(0, null, sync.reserveSemaphore(0));
        enlace.vencePresupuesto = true;

        assertFalse(sync.waitFrame(0, 1_000_000L),
                "waitFrame devuelve false cuando el presupuesto se agota");
        assertEquals(2, enlace.esperas.size(), "y DESPUES espera sin limite: no se recicla lo que "
                + "la GPU sigue leyendo");
        assertEquals(SIN_LIMITE, (long) enlace.esperas.get(1));
        assertEquals(1, enlace.reinicios);

        String linea = sync.statsAndReset();
        assertTrue(linea.contains("huerfanos=1"), "la linea [sync] tiene que contarlo: " + linea);
        assertTrue(linea.contains("esperas=1"), linea);
        assertTrue(linea.contains("fences=1"), linea);
        // La espera del fence de graphics se publica APARTE: no es la espera de C0 y sumarlas
        // esconderia un frame atascado. Aqui no se uso => 0. (x_x)
        assertTrue(linea.contains("graficos_esperas=0"), linea);
        assertTrue(linea.contains("graficos_huerfanos=0"), linea);

        // Los contadores de ventana se reinician: dos lineas seguidas no suman dos veces. (o_-)
        String segunda = sync.statsAndReset();
        assertTrue(segunda.contains("huerfanos=0"), segunda);
    }

    @Test
    void destroyLiberaTodosLosSemaforosYVaciaLosFrames() {
        EnlaceFalso enlace = new EnlaceFalso();
        CauceFrameSync sync = new CauceFrameSync(2, enlace);

        long a = sync.reserveSemaphore(0);
        long b = sync.reserveSemaphore(0);
        long c = sync.reserveSemaphore(1);

        sync.destroy();

        assertEquals(3, enlace.destruidos.size(), "se destruyen los 3 del pool");
        assertTrue(enlace.destruidos.contains(a));
        assertTrue(enlace.destruidos.contains(b));
        assertTrue(enlace.destruidos.contains(c));
        assertEquals(0, sync.pendingSemaphoreCount(0));
        assertEquals(0, sync.pendingSemaphoreCount(1));

        // Y el pool vuelve a empezar: el primer semaforo es un handle NUEVO. (o_-)
        long d = sync.reserveSemaphore(0);
        assertNotEquals(a, d);
        assertEquals(4, enlace.creados);
    }

    @Test
    void laEsperaDelFenceDeGraficosSeCuentaAparte() {
        EnlaceFalso enlace = new EnlaceFalso();
        CauceFrameSync sync = new CauceFrameSync(2, enlace);

        // Es la espera que cierra la carrera de `preInitFrame` (subidas ANTES de esperar el fence
        // de graphics de la ranura). No puede mezclarse con `espera_media_ms`, que es la de C0.
        // (o_-)
        sync.waitGraphicsFence(0L, false);
        sync.waitGraphicsFence(4_000_000L, false);
        sync.waitGraphicsFence(8_000_000L, true);

        String linea = sync.statsAndReset();
        assertTrue(linea.contains("graficos_esperas=3"), linea);
        assertTrue(linea.contains("graficos_media_ms=4.000"), linea);
        assertTrue(linea.contains("graficos_max_ms=8.000"), linea);
        assertTrue(linea.contains("graficos_huerfanos=1"), linea);
        // Y no contamina los contadores de transferencia. (mu_mu)
        assertTrue(linea.contains("esperas=0"), linea);
        assertTrue(linea.contains("espera_media_ms=0.000"), linea);
    }

    // ------------------------------------------------------------------ kill switch

    @Test
    void conLaBanderaApagadaTodoDelegaEnElCaminoDeSiempre() {
        Assumptions.assumeFalse(CauceVkConfig.SYNC, "esta corrida tiene vk.sync encendido");
        // Los dos puntos de entrada que no necesitan device: sin bandera NO reservan semaforo y
        // el submit de graphics espera el pool legacy (que es lo que hacia antes de C0). (o_O)
        assertEquals(0L, CauceFrameSync.acquireSemaphore());
        assertTrue(CauceFrameSync.takeLegacyWait(0));
    }
}