// [DELTA] LUMINA PERF (2026-12-02) LA PUERTA DEL REPARTO DEL HORNEADO.
//
// QUE VIGILA: que el numero de GRUPOS de trabajo viaje en el push Y sea el mismo que se despacha, y
// que el bucle de muestras lo use. Si divergen, unas muestras se hornean dos veces y otras NUNCA
// (tiles negros sin error).
//
// MEDIDO (`build/perfil/fuego-cono-off.log`): una seccion densa costaba 20-45 ms de tarjeta con el
// dispatch en (1,1,1) = 64 hilos para 4.096 muestras, o sea 1 de las 10 unidades de la GPU.
//
// POR QUE ES UNA PUERTA DE TEXTO: el contrato es entre dos archivos (Java manda, GLSL reparte) y
// no hay forma de comprobarlo en JUnit sin GPU. (x_x)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

class BakeWgTest {

    private static final Path CAMPO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
    private static final Path SHADER = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_bake/field_bake.csh");

    @Test
    void elNumeroDeGruposViajaEnElPushYSeDespacha() throws Exception {
        String java = Files.readString(CAMPO);
        assertTrue(java.contains("PUSH.putInt(BAKE_WG);"),
                "el push del horneado tiene que mandar BAKE_WG");
        assertTrue(java.contains("bakePipeline.dispatch(cb, BAKE_WG, 1, 1);"),
                "el dispatch tiene que usar EL MISMO numero que el push");
        assertTrue(java.contains("PUSH_SIZE = 11 * Integer.BYTES;"),
                "el push crecio a 11 uints: si no, el ultimo valor no cabe");
    }

    @Test
    void elShaderReparteLasMuestrasEntreLosGrupos() throws Exception {
        String glsl = Files.readString(SHADER);
        assertTrue(glsl.contains("uint bakeWg;"),
                "el push del shader tiene que declarar bakeWg");
        assertTrue(glsl.contains("gl_WorkGroupID.x * 64u + gl_LocalInvocationID.x"),
                "cada grupo tiene que arrancar en su franja de muestras");
        assertTrue(glsl.contains("s += grupos * 64u"),
                "el salto tiene que ser el de todos los grupos, o se solapan");
    }
}
