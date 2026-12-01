// [DELTA] P1 LUMINA-P (2026-11-17, noche 12): LA PUERTA DE QUE EL PASE ESTE CONECTADO.
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * **UN PASE ESCRITO NO ES UN PASE QUE CORRE.**
 *
 * <p>PASO DE VERDAD (medido a golpes, 2026-11-17): se escribio el kernel de la reduccion, la imagen,
 * el pipeline y el metodo... y <b>no se anadio la llamada en `splat`</b>. El A/B de P1 salio con
 * `p50=6,88` en los DOS brazos y se leyo como "la piramide cuesta 0 %". Lo que media era el ruido de
 * dos corridas identicas: ninguno de los dos construia nada. Lo unico que lo delato fue que el log
 * <b>no tenia ni una linea `[piramide]`</b>.</p>
 *
 * <p>Esta puerta es de TEXTO a proposito: no puede comprobar que el dispatch sea correcto, pero si que
 * el camino exista y que el kernel y su push constant no se separen. Es la misma clase de puerta que
 * `FieldTileIndexTest` (formula duplicada) y que `elPushConstantDelSplatSonDieciseisUints`: barata y
 * contra el defecto que se acaba de cometer. (o_-)</p>
 */
class PiramideConectadaTest {

    private static final Path CAMPO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
    private static final Path KERNEL = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_reduce/field_reduce.csh");

    /** El metodo existe Y se llama desde el camino del frame. */
    @Test
    void elPaseDeReduccionEstaLlamadoYNoSoloEscrito() {
        String src = leer(CAMPO);
        assertTrue(src.contains("private static void reducirPiramide(VkCommandBuffer cb)"),
                "el metodo de la reduccion tiene que existir");
        assertTrue(src.contains("reducirPiramide(cb);"),
                "y tiene que estar LLAMADO en `splat`: un pase escrito y no llamado se mide como si"
                        + " costara cero (paso el 2026-11-17)");
        assertTrue(src.contains("trazaPiramideUnaVez();"),
                "y su telemetria tambien: la linea `[piramide]` del log es la prueba de que corre");
        assertTrue(src.contains("reducePipeline.dispatch(cb, SLOTS, 1, 1)"),
                "un workgroup por seccion del anillo (256), no por muestra");
    }

    /** El kernel y su push constant no pueden separarse: 4 uints en los dos lados. */
    @Test
    void elKernelYElPushConstantDicenLoMismo() {
        String csh = leer(KERNEL);
        assertTrue(csh.contains("layout (binding = 0, rgba8ui) readonly uniform uimage2D src"),
                "el nivel N se lee");
        assertTrue(csh.contains("layout (binding = 1, rgba8ui) writeonly uniform uimage2D dst"),
                "el nivel N+1 se escribe");
        assertTrue(csh.contains("uint srcDim;") && csh.contains("uint dstDim;")
                        && csh.contains("uint tilesPerRow;"),
                "el nivel viaja en el push: un kernel para los cuatro niveles");
        assertTrue(csh.contains("amax = max(amax, v.a);"),
                "el ALFA se hereda en MAXIMO (la cobertura no se promedia: abriria el candado del far tier)");
        String java = leer(CAMPO);
        assertTrue(java.contains("REDUCE_PUSH_SIZE = 4 * Integer.BYTES"),
                "el push de la reduccion son 16 B: los 4 uints del GLSL");
    }

    /** Construirla NO puede cambiar lo que se ve mientras nadie la lea. */
    @Test
    void laPiramideNaceApagada() {
        String cfg = leer(Path.of(
                "src/main/java/team/visceral/organellium/glue/config/LuminaConfig.java"));
        assertTrue(cfg.contains("piramide = bool(new String[] { KEY_PIRAMIDE }, false);"),
                "en P1 la piramide se construye pero NO se usa: su default tiene que ser false, o"
                        + " el frame cambia sin que nadie haya validado el resultado");
    }

    private static String leer(Path p) {
        try {
            return Files.readString(p);
        } catch (java.io.IOException e) {
            throw new AssertionError("no se pudo leer " + p + ": " + e.getMessage(), e);
        }
    }
}
