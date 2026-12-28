// [DELTA] GRANO (2026-12-19) - LA PUERTA DEL DITHER DE CUANTIZACION.
//
// QUE VIGILA: que el dither NO sesgue la media (el ojo promedia, pero un brillo corrido se veria),
// que ROMPA las bandas (el motivo del pase), que el ruido cubra [0,1) sin sesgo y que los TRES
// lugares del uniform (Java + mapa de Uniforms + GLSL) y el shader existan en su ruta. (o_-)
package team.visceral.organellium.render.post;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GranoTest {

    private static final Path SHADER = Path.of("src/main/resources/assets/vulkanmod/shaders/basic/grano/grano.fsh");
    private static final Path VERTEX = Path.of("src/main/resources/assets/vulkanmod/shaders/basic/grano/grano.vsh");
    private static final Path UNIFORMS = Path.of("src/main/java/net/vulkanmod/vulkan/shader/Uniforms.java");

    /**
     * El dither agrega VARIANZA, nunca SESGO: la media de los bytes a lo largo de una superficie
     * plana tiene que ser el valor real (v * 255) con tolerancia de redondeo. (o_-)
     */
    @ParameterizedTest
    @CsvSource({
            "0.0, 0.00",
            "0.10, 25.50",
            "0.25, 63.75",
            "0.37, 94.35",
            "0.50, 127.50",
            "0.73, 186.15",
            "1.0, 255.00",
    })
    void elGranoConservaLaMedia(double v, double esperado) {
        double suma = 0;
        int n = 0;
        for (int y = 0; y < 128; y++) {
            for (int x = 0; x < 128; x++) {
                suma += Grano.byte8((float) v, x, y, 1.0f);
                n++;
            }
        }
        assertEquals(esperado, suma / n, 0.02, "media sesgada en v=" + v);
    }

    /**
     * La razon de ser: sobre una rampa lenta (muchos pixeles por cada paso de 1 LSB) sin dither hay
     * bandas largas de un mismo byte; con dither los pixeles alternan entre los dos bytes vecinos.
     * Se compara la racha constante mas larga de la rampa SIN y CON grano. (^o^)
     */
    @Test
    void elGranoRompeLasBandas() {
        int ancho = 1024;
        float v0 = 0.5000f;
        float v1 = 0.5100f; // 2,55 LSB en 1024 px => racha sin dither > 300 px
        int rachaSin = 0;
        int rachaCon = 0;
        int actualSin = 1;
        int actualCon = 1;
        int prevSin = -1;
        int prevCon = -1;
        for (int x = 0; x < ancho; x++) {
            float v = v0 + (v1 - v0) * x / (ancho - 1);
            int sin = Math.round(v * 255.0f);
            int con = Grano.byte8(v, x, 7, 1.0f);
            actualSin = (sin == prevSin) ? actualSin + 1 : 1;
            actualCon = (con == prevCon) ? actualCon + 1 : 1;
            rachaSin = Math.max(rachaSin, actualSin);
            rachaCon = Math.max(rachaCon, actualCon);
            prevSin = sin;
            prevCon = con;
        }
        assertTrue(rachaSin > 100, "la rampa de prueba tiene que tener bandas sin dither (racha=" + rachaSin + ")");
        assertTrue(rachaCon < rachaSin / 4, "el grano tiene que acortar las bandas: sin=" + rachaSin
                + " con=" + rachaCon);
    }

    /** El IGN tiene que cubrir [0,1) y centrarse en 0,5 (si no, el dither se va a un lado). (o_-) */
    @Test
    void elRuidoCubreElRangoSinSesgo() {
        double suma = 0;
        float min = 1.0f;
        float max = 0.0f;
        int n = 0;
        for (int y = 0; y < 256; y++) {
            for (int x = 0; x < 256; x++) {
                float r = Grano.ruido(x, y);
                suma += r;
                min = Math.min(min, r);
                max = Math.max(max, r);
                n++;
            }
        }
        assertTrue(min < 0.02f, "min=" + min);
        assertTrue(max > 0.98f, "max=" + max);
        assertEquals(0.5, suma / n, 0.02, "media del ruido");
    }

    /** Los TRES lugares del uniform (Java + mapa + GLSL) y los shaders en su ruta. (o_-) */
    @Test
    void espejoDelShaderYDelPipeline() throws Exception {
        String fsh = Files.readString(SHADER);
        String vsh = Files.readString(VERTEX);
        String uniforms = Files.readString(UNIFORMS);
        assertTrue(fsh.contains("vec4 GranoParams"), "webgl: falta el miembro GranoParams en grano.fsh");
        assertTrue(fsh.contains("organelliumGrano") && fsh.contains("52.9829189"), "falta la formula IGN");
        assertTrue(fsh.contains("sampler2D Sampler0"), "falta el sampler de la escena");
        assertTrue(vsh.contains("gl_VertexIndex"), "el vertex tiene que ser el triangulo de pantalla completa");
        assertTrue(uniforms.contains("\"GranoParams\"") && uniforms.contains("render.post.Grano::uniform"),
                "GranoParams tiene que estar registrado en Uniforms.vec4f_uniformMap");
        var gfx = GranoPipeline.class.getAnnotation(net.vulkanmod.vulkan.shader.pipeline.GfxPipeline.class);
        assertNotNull(gfx, "GranoPipeline tiene que ser un @GfxPipeline");
        assertEquals("grano", gfx.basePath(), "la ruta del shader es assets/vulkanmod/shaders/basic/grano/");
        assertTrue(Files.exists(Path.of("src/main/java/team/visceral/organellium/render/post/GranoChain.java")));
    }
}
