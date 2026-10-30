// [DELTA] (2026-10-30) - Module: neoforge
//
// GATE DEL MODELO DE LA NIEBLA (docs/plans/niebla-gpu.md).
//
// QUE MIDE: los NUMEROS del perfil, no su aspecto. El "aspecto" lo decide el General mirando una
// captura; los numeros los decide este test. Y los numeros son la puerta de cada fase.
//
// LAS PROPIEDADES QUE IMPORTAN (y por que cada una):
//   1. MONOTONO en la distancia: la niebla nunca se "deshace" al alejarse.
//   2. CERO antes de `inicio`: el campo de juego (la mitad de la vista) tiene que estar LIMPIO.
//   3. DENSA en el borde de la vista: el terreno se disuelve (el muro de Minecraft 1.6).
//   4. NO SATURA: el perfil sigue creciendo mas alla del fin del mundo => el LOD (que llega mas
//      alla) se ve, hundido en la bruma, en vez de tapado. ESTA es la propiedad que el smoothstep
//      de vanilla no tiene (satura en 1) y por la que el LOD se tapaba entero.
//   5. EL HORIZONTE != EL CENIT: el aire es denso a ras de suelo y limpio arriba. Es el aspecto
//      clasico y sale del INTEGRAL (no de la distancia).
package team.visceral.organellium.render.fog;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NieblaPerfilTest {

    /** Vista de 32 chunks (512 bloques), como el banco de paisaje. */
    private static final float VISTA = 512.0f;
    /** La extension real del LOD (96 chunks). */
    private static final float FIN_LOD = 1536.0f;

    @BeforeEach
    void fijarDiales() {
        System.setProperty("organellium.fog.inicio", "0.55");
        System.setProperty("organellium.fog.altura", "16");
        System.setProperty("organellium.fog.ominoso", "0.35");
    }

    @AfterEach
    void limpiarDiales() {
        System.clearProperty("organellium.fog.inicio");
        System.clearProperty("organellium.fog.altura");
        System.clearProperty("organellium.fog.ominoso");
    }

    private static void actualizar() {
        // El aire es blanco (el color da igual: el perfil no depende del color).
        Niebla.actualizar(64.0, VISTA, VISTA, FIN_LOD, 1.0f, 1.0f, 1.0f);
    }

    @Test
    void elPerfilEsMonotonoEnLaDistancia() {
        actualizar();
        float anterior = -1.0f;
        for (float d = 0.0f; d <= FIN_LOD + 400.0f; d += 16.0f) {
            float p = Niebla.perfil(d, 0.0f);
            assertTrue(p >= anterior - 1.0e-6f,
                    "el perfil baja en d=" + d + " (" + anterior + " -> " + p + ")");
            anterior = p;
        }
    }

    @Test
    void elCampoDeJuegoQuedaLimpio() {
        actualizar();
        // La mitad de la vista esta por debajo del inicio de la niebla => nada de niebla.
        assertEquals(0.0f, Niebla.perfil(VISTA * 0.5f, 0.0f), 1.0e-6f);
        assertEquals(0.0f, Niebla.perfil(Niebla.inicio(), 0.0f), 1.0e-6f);
    }

    @Test
    void elTerrenoSeDisuelveEnElBordeDeLaVista() {
        actualizar();
        float p = Niebla.perfil(VISTA, 0.0f);
        assertTrue(p >= 0.50f, "el borde de la vista esta demasiado claro: " + p);
        assertTrue(p < 0.95f, "el borde de la vista esta demasiado tapado: " + p);
    }

    @Test
    void elPerfilNoSaturaAlFinalDelMundo() {
        actualizar();
        float enElFin = Niebla.perfil(Niebla.fin(), 0.0f);
        float despues = Niebla.perfil(Niebla.fin() + 400.0f, 0.0f);
        assertTrue(enElFin >= 0.95f, "no hay muro al final del mundo: " + enElFin);
        assertTrue(despues > enElFin,
                "el perfil satura: el LOD (que llega mas alla) quedaria TAPADO ("
                        + enElFin + " -> " + despues + ")");
    }

    @Test
    void elHorizonteEsDensoYElCenitLimpio() {
        actualizar();
        float lejos = FIN_LOD * 2.0f;
        float horizonte = Niebla.perfil(lejos, 0.0f);
        float cenit = Niebla.perfil(lejos, 1.0f);
        assertTrue(horizonte > 0.90f, "el horizonte no es un muro: " + horizonte);
        assertTrue(cenit < 0.20f, "el cenit esta tapado de niebla: " + cenit);
    }

    @Test
    void laCaidaPorAlturaAprietaLosValles() {
        actualizar();
        // Dos rayos de la misma longitud: uno horizontal y otro que BAJA 30 bloques (un valle).
        // El que baja atraviesa mas niebla (la capa es mas densa abajo).
        float horizontal = Niebla.perfil(400.0f, 0.0f);
        float valle = Niebla.perfil(400.0f, -30.0f / 400.0f);
        assertTrue(valle > horizontal,
                "el valle no aprieta la niebla: " + valle + " <= " + horizontal);
    }
}
