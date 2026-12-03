// [DELTA] LUMINA PERF (2026-12-03) - Module: neoforge
//
// LA PUERTA DEL RESCATE DE HUERFANAS.
//
// EL DEFECTO (medido en la partida del General, 14:10):
//
//     estado: listo=6653 sinGrilla=400 sinHornear=947 de 8000
//     apagados=957 huerfanos=957   pendientes=0
//
// 947 secciones con rejilla y emisores, sin hornear, y la cola VACIA. El composito entrega vanilla
// donde el tile no vale: ~12 % de la caja era vanilla y las luces "aparecian en una cola lentisima".
// El javadoc de `huerfanos()` ya decia que DEBE ser 0; el contador demostro que no lo era.
//
// La puerta se fija en el TEXTO del codigo porque el barrido real necesita caja, GPU y mundo; lo que
// hay que blindar es el CONTRATO: solo se rescata `SIN_HORNEAR` (las `sinGrilla` se caerian otra vez
// en el mismo frame), se respeta el diferido, y el rescate corre ANTES del early-return de la cola
// vacia (si no, con `pendientes=0` no se ejecutaria nunca: que es exactamente el caso medido).
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class RescateHuerfanosTest {

    private static String fuente() throws Exception {
        return Files.readString(Path.of(
                "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java"));
    }

    /** El rescate existe y corre ANTES del `if (pending() == 0) return;`. (x_x) */
    @Test
    void elRescateCorreAntesDeLaSalidaPorColaVacia() throws Exception {
        String src = fuente();
        int llamada = src.indexOf("rescatarHuerfanos();");
        int salida = src.indexOf("if (pending() == 0)");
        assertTrue(llamada > 0, "falta la llamada al rescate en el tick del horneado");
        assertTrue(salida > 0, "no encuentro la salida por cola vacia");
        assertTrue(llamada < salida,
                "el rescate tiene que ir ANTES del early-return: el caso medido era justo"
                        + " `pendientes=0` con 947 huerfanas, asi que despues no correria nunca");
    }

    /** **SOLO SE RESCATA `SIN_HORNEAR`.** Una `sinGrilla` se caeria otra vez en el mismo frame. (o_-) */
    @Test
    void soloSeRescataLaSeccionQueTieneTodoMenosElHorneado() throws Exception {
        String src = fuente();
        assertTrue(src.contains("if (EstadoSeccion.estado(s, wx, wy, wz) != EstadoSeccion.SIN_HORNEAR) {"),
                "el unico estado que se devuelve a la cola es SIN_HORNEAR (grilla + emisores + sin"
                        + " hornear). Rescatar `sinGrilla` seria un bucle que se come el presupuesto");
        assertFalse(src.contains("!= EstadoSeccion.SIN_GRILLA) {"),
                "rescatar las sin grilla es el bucle que no hay que escribir");
    }

    /** El barrido respeta las diferidas y no duplica lo que ya esta en la cola. (o_-) */
    @Test
    void respetaElDiferidoYNoDuplica() throws Exception {
        String src = fuente();
        assertTrue(src.contains("if (BAKED[s] || DIRTY[s]) {"), "no puede encolar lo ya horneado ni lo ya encolado");
        assertTrue(src.contains("if (DEFERRED_MARCA[s]) {"),
                "detras de la camara se respeta el diferido (S5-D2): si no, la cola se llena de lo"
                        + " que no aporta a ningun pixel");
    }
}
