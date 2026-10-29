// [DELTA] (2026-10-29) - Module: neoforge
//
// EL GATE DEL GOBERNADOR DEL PREGEN, PROBADO SIN ARRANCAR UN SERVIDOR.
//
// Lo que se fija aqui es el contrato que el General pidio: por defecto PASIVO, y el live gana
// SIEMPRE. Si alguien "optimiza" el gobernador y deja de ceder, estos tests lo dicen antes que un
// jugador notando tirones mientras camina.
//
// Los tests ejercitan `desdePropiedades()`, o sea el camino REAL (parseo incluido), no un
// constructor de conveniencia: un gate que solo se prueba por una puerta que produccion no usa es
// un gate que puede estar roto.
package team.visceral.organellium.worldgen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class PregenPaceTest {

    private static final String[] CLAVES = {
            "organellium.pregen.perfil",
            "organellium.pregen.pace",
            "organellium.pregen.duty",
            "organellium.pregen.window",
            "organellium.pregen.yield",
            "organellium.pregen.yield.mspt",
    };

    @AfterEach
    void limpiar() {
        for (String k : CLAVES) {
            System.clearProperty(k);
        }
    }

    private static PregenPace con(String perfil, String pace, String duty, String ventana) {
        if (perfil != null) {
            System.setProperty("organellium.pregen.perfil", perfil);
        }
        if (pace != null) {
            System.setProperty("organellium.pregen.pace", pace);
        }
        if (duty != null) {
            System.setProperty("organellium.pregen.duty", duty);
        }
        if (ventana != null) {
            System.setProperty("organellium.pregen.window", ventana);
        }
        return PregenPace.desdePropiedades();
    }

    /** Sin nada configurado, el pregen es PASIVO: es el default que pidio el General. */
    @Test
    void sinConfigurar_elDefaultEsPasivo() {
        PregenPace g = PregenPace.desdePropiedades();

        assertEquals("pasivo", g.nombre);
        assertEquals(8, g.pace);
        assertEquals(0.25d, g.duty, 1e-9);
        assertEquals(32, g.ventana);
        assertTrue(g.cederAlLive);
    }

    /** `normal` reproduce el comportamiento calibrado de siempre (ventana 128, sin frenos). */
    @Test
    void perfilNormal_reproduceElComportamientoDeSiempre() {
        PregenPace g = con("normal", null, null, null);

        assertEquals("normal", g.nombre);
        assertEquals(0, g.pace);
        assertEquals(1.0d, g.duty, 1e-9);
        assertEquals(128, g.ventana);
    }

    /** Una bandera suelta manda sobre el perfil (asi se afina sin cambiar de perfil entero). */
    @Test
    void lasBanderasSueltasMandansobreElPerfil() {
        PregenPace g = con("pasivo", "20", "0.5", "64");

        assertEquals(20, g.pace);
        assertEquals(0.5d, g.duty, 1e-9);
        assertEquals(64, g.ventana);
    }

    /**
     * EL CONTRATO PRINCIPAL: si el tick del servidor se alarga, el pregen NO admite. Es lo que
     * significa "el live tiene prioridad en todo momento".
     */
    @Test
    void siElTickSeAlarga_cedeAlLive() {
        PregenPace g = con("normal", null, null, null);   // sin duty ni pace: solo el freno live
        long tickLento = 60_000_000L;                      // 60 ms = 16,6 TPS: el live sufre

        for (int i = 1; i <= 10; i++) {
            assertFalse(g.permite(i * 60_000_000L, tickLento, 0),
                    "con el servidor a 16 TPS el pregen no debe admitir");
        }
    }

    /** Con el servidor sano (50 ms) y sin duty, admite. */
    @Test
    void conElServidorSano_admite() {
        PregenPace g = con("normal", null, null, null);
        long tickSano = 50_000_000L;

        assertTrue(g.permite(50_000_000L, tickSano, 0));
    }

    /** El duty convierte la ventana llena en goteo: 1 de cada 4 ticks. */
    @Test
    void elDutyAdmiteUnoDeCadaCuatro() {
        PregenPace g = con("pasivo", "0", null, null);   // pace 0 = sin techo, queda el duty
        long sano = 50_000_000L;
        int admisiones = 0;

        for (int i = 1; i <= 8; i++) {
            if (g.permite(i * 50_000_000L, sano, 0)) {
                admisiones++;
            }
        }

        assertEquals(2, admisiones, "duty 0,25 en 8 ticks = 2 admisiones");
    }

    /** El techo de chunks/s cierra el caso de rafagas que el duty solo no frena. */
    @Test
    void elTechoDePaceFrenaLaRafaga() {
        PregenPace g = con("normal", "2", null, null);   // 2 chunks/s, duty 1
        long sano = 50_000_000L;

        assertTrue(g.permite(0L, sano, 0), "primera ventana: admite");
        assertTrue(g.permite(100_000_000L, sano, 1), "1 completado de 2: admite");
        assertFalse(g.permite(200_000_000L, sano, 2), "2 completados: el techo cierra la ventana");
        assertTrue(g.permite(1_200_000_000L, sano, 3), "ventana nueva al pasar 1 s: admite");
    }

    /** Ceder NO acumula credito: cuando el servidor se recupera, admite lo que toque, no un tiron. */
    @Test
    void cederNoAcumulaCredito() {
        PregenPace g = con("normal", "1", null, null);
        long sano = 50_000_000L;
        long lento = 80_000_000L;

        // Se cede durante medio segundo.
        for (int i = 0; i < 5; i++) {
            assertFalse(g.permite(i * 100_000_000L, lento, 0));
        }

        // Al recuperarse, la ventana de 1 s sigue contando desde el inicio: solo cabe 1.
        assertTrue(g.permite(500_000_000L, sano, 0));
        assertFalse(g.permite(600_000_000L, sano, 1));
    }
}
