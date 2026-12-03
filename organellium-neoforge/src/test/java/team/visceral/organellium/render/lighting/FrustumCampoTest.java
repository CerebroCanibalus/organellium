// [DELTA] LUMINA PERF (2026-12-03) - Module: neoforge
//
// LA PUERTA DEL VOLUMEN DE VISION.
//
// POR QUE EXISTE: el General pregunto "por que carajos bakeamos todas las luces de las cuevas
// cuando el jugador todavia ni puede verlas". La respuesta era que la puerta NO EXISTIA: un grep
// daba NINGUNA llamada a `FrustumCampo.actualizar`, asi que `activo` valia false siempre y
// `visible` devolvia true siempre. Aqui se fija:
//
//   1. La aritmetica del frustum con una camara conocida (delante si, detras no, a un lado no).
//   2. Que el feed PUBLICA la matriz (si no, la puerta vuelve a estar muerta y el gate de arriba
//      probaria una clase que nadie usa).
//   3. Que el horneado la consulta (`valeHornearAhora`) y que hay un radio de cortesia para lo que
//      esta bajo los pies.
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class FrustumCampoTest {

    @AfterEach
    void limpiar() {
        FrustumCampo.limpiar();       // el estado es estatico: no puede filtrarse entre tests
    }

    /**
     * Camara en el origen mirando a -Z (el convenio de este motor: la vista es la del terreno, en
     * espacio RELATIVO A LA CAMARA, y el AABB se resta de la camara igual).
     */
    private static void camaraMirandoAZ() {
        Matrix4f proj = new Matrix4f().perspective((float) Math.toRadians(70.0),
                16.0f / 9.0f, 0.05f, 512.0f);
        Matrix4f vista = new Matrix4f().lookAt(0f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f);
        FrustumCampo.actualizar(new Matrix4f(proj).mul(vista), 0.0, 0.0, 0.0);
    }

    /** Delante SI, detras NO. Es la prueba de que la matriz no esta al reves. (o_-) */
    @Test
    void delanteSiDetrasNo() {
        camaraMirandoAZ();
        assertTrue(FrustumCampo.visible(0, 0, -3), "una seccion enfrente (z=-48..-32) se ve");
        assertTrue(FrustumCampo.visible(0, 0, -1), "y la de delante mismo, tambien");
        assertFalse(FrustumCampo.visible(0, 0, 3), "una seccion a la espalda (z=48..64) NO se ve");
        assertFalse(FrustumCampo.visible(0, 0, 10), "ni la de mucho mas atras");
    }

    /** Fuera del cono lateral (muy a la derecha) tampoco. (x_x) */
    @Test
    void aUnLadoFueraDelConoNo() {
        camaraMirandoAZ();
        assertFalse(FrustumCampo.visible(40, 0, -2), "a 640 bloques a la derecha, fuera del FOV");
    }

    /** Sin publicar matriz no se omite NADA: el defecto seguro es "se ve". (o_-) */
    @Test
    void sinMatrizSeVeTodo() {
        FrustumCampo.limpiar();
        assertTrue(FrustumCampo.visible(0, 0, 9999));
        assertTrue(FrustumCampo.visible(-9999, 0, 0));
    }

    /** **EL FEED PUBLICA LA MATRIZ.** Sin esto la puerta esta muerta (el defecto medido). (x_x) */
    @Test
    void elFeedPublicaLaMatrizCadaFrame() throws Exception {
        String feed = leer("src/main/java/team/visceral/organellium/render/lighting/"
                + "VulkanDynLightFeed.java");
        assertTrue(feed.contains("FrustumCampo.actualizar("),
                "el feed (AFTER_SKY, una vez por frame) tiene que publicar la MVP del frame");
        assertTrue(feed.contains("VRenderSystem.projectionMatrix"),
                "la proyeccion es la del MOTOR: con la del evento el FOV sale de 5 grados (landmine 206)");
    }

    /** **EL HORNEADO LA CONSULTA, Y HAY CORTESIA CERCA.** (o_-) */
    @Test
    void elHorneadoConsultaLaVistaYRespetaLoQueEstaCerca() throws Exception {
        String campo = leer("src/main/java/team/visceral/organellium/render/lighting/"
                + "OrganelliumField.java");
        assertTrue(campo.contains("private static boolean valeHornearAhora("),
                "tiene que existir el predicado unico del horneado por vista");
        assertTrue(campo.contains("FrustumCampo.visible(sx, sy, sz);"),
                "y delegar en el frustum cuando hay matriz");
        assertTrue(campo.contains("CERCA_VISTA2"),
                "y un radio de cortesia: el suelo bajo los pies esta detras de la mirada");
        assertTrue(campo.contains("if (!valeHornearAhora(wx, wy, wz)) {\n"
                        + "                    omitidasVista++;"),
                "la capa que ENTRA al mover la caja tiene que pasar por el mismo predicado");
    }

    private static String leer(String ruta) throws Exception {
        return Files.readString(Path.of(ruta));
    }
}
