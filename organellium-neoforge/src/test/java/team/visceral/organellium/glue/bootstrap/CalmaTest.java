// [DELTA] CALMA (2026-12-19) - LA PUERTA DEL ARRANQUE SUAVE.
//
// QUE VIGILA: que el contrato de `-Dmax.bg.threads` de vanilla mande, que sin perillas el valor
// sea EXACTAMENTE el de vanilla (255), que `organellium.calma.hilos` acote a 1..255, que la
// prioridad se clampee a 0..10 (0 = no tocar), y que el mixin exista en el paquete `core` (la
// regla de MixinConfig que lo habilita) con el redirect del constructor correcto. (o_-)
package team.visceral.organellium.glue.bootstrap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CalmaTest {

    private static final String P_MAX = "max.bg.threads";
    private static final String P_HILOS = "organellium.calma.hilos";
    private static final String P_PRIO = "organellium.calma.prioridad";

    /**
     * `max.bg.threads` del jugador (1..255) manda; fuera de rango o basura = 255 (como vanilla).
     * Si no existe, manda `organellium.calma.hilos` si es > 0; si no, 255. (o_-)
     */
    @ParameterizedTest
    @CsvSource({
            "T, 4, 0, 4",
            "T, 1, 0, 1",
            "T, 255, 0, 255",
            "T, 256, 0, 255",
            "T, 0, 0, 255",
            "T, abc, 0, 255",
            "F, 0, 6, 6",
            "F, 0, 1, 1",
            "F, 0, 300, 255",
            "F, 0, 0, 255",
            "F, 0, -3, 255",
    })
    void elTechoDeHilosRespetaVanillaYLaPerilla(String hayExplicito, String explicito, int perilla, int esperado) {
        String antesMax = System.getProperty(P_MAX);
        String antesHilos = System.getProperty(P_HILOS);
        try {
            if ("T".equals(hayExplicito)) {
                System.setProperty(P_MAX, explicito);
            } else {
                System.clearProperty(P_MAX);
            }
            System.setProperty(P_HILOS, Integer.toString(perilla));
            assertEquals(esperado, Calma.hilosMax(), "explicito=" + hayExplicito + " " + explicito
                    + " perilla=" + perilla);
        } finally {
            restaurar(P_MAX, antesMax);
            restaurar(P_HILOS, antesHilos);
        }
    }

    /** La prioridad: 0 = no tocar (vanilla); se clampa a [1, 10]. (o_-) */
    @ParameterizedTest
    @CsvSource({
            "0, 0",
            "-2, 0",
            "1, 1",
            "3, 3",
            "10, 10",
            "11, 10",
            "99, 10",
    })
    void laPrioridadSeClampeaYElCeroNoTocaNada(int pedido, int esperado) {
        String antes = System.getProperty(P_PRIO);
        try {
            System.setProperty(P_PRIO, Integer.toString(pedido));
            assertEquals(esperado, Calma.prioridad());
        } finally {
            restaurar(P_PRIO, antes);
        }
    }

    /** El enganche esta en `glue/mixin/core` (regla "core" de MixinConfig) y aplica las dos piezas. (o_-) */
    @Test
    void elMixinExisteEnElPaqueteConReglaYConservaElContrato() throws Exception {
        Path mixin = Path.of("src/main/java/team/visceral/organellium/glue/mixin/core/UtilCalmaMixin.java");
        String src = Files.readString(mixin);
        assertTrue(src.contains("@Mixin(Util.class)"));
        assertTrue(src.contains("method = \"getMaxThreads\"") && src.contains("Calma.hilosMax()"));
        assertTrue(src.contains("method = \"makeExecutor\"") && src.contains("value = \"NEW\""));
        assertTrue(src.contains("ForkJoinPool;<init>") || src.contains("Ljava/util/concurrent/ForkJoinPool;"),
                "el redirect tiene que apuntar al constructor de ForkJoinPool");
        assertTrue(src.contains("new ForkJoinPool(paralelismo, fabrica, manejador, asincrono)"),
                "con prioridad 0 se devuelve exactamente el de vanilla");
        String pre = Files.readString(Path.of("src/main/java/team/visceral/organellium/OrganelliumPreLaunch.java"));
        assertTrue(pre.contains("Calma.aplicar()"), "la linea de log de arranque se llama en preLaunch");
        String cfg = Files.readString(Path.of("src/main/java/team/visceral/organellium/mixin/MixinConfig.java"));
        assertTrue(cfg.contains("\"core\"") && cfg.contains("GLUE_RULES"),
                "el paquete core tiene que estar en las reglas de glue");
    }

    private static void restaurar(String clave, String valor) {
        if (valor == null) {
            System.clearProperty(clave);
        } else {
            System.setProperty(clave, valor);
        }
    }
}
