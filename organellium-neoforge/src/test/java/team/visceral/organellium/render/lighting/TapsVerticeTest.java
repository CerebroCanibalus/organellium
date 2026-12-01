// [DELTA] LUMINA (2026-11-30): EL GATE DE LOS TAPS DEL VERTICE.
//
// QUE VIGILA: el muestreo del campo puede leer 8, 4 o 1 corners por vertice
// (`organellium.light.field.taps`). 8 es la IDENTIDAD bit a bit (el `if` ni se ejecuta) y es el
// default; 4 y 1 colapsan `fr` a 0/1 por eje para que 7 de los 8 corners mueran en el `continue` de
// peso cero, ANTES del `texelFetch`.
//
// POR QUE ES UN GATE: MEDIDO (A/B sin tope de fps, `lagA..lagF`) el campo cuesta +10,00 ms por frame
// y es TODO trabajo por vertice del terreno; el muestreo son 8 `texelFetch` contra un atlas de
// 131 MB por vertice. Tres formas de romperlo sin que se vea un error:
//   (a) que el snap se aplique TAMBIEN con gradiente => el `N.L` de las entidades se queda sin
//       direccion (la derivada vive en los corners de peso cero);
//   (b) que el snap caiga DESPUES del bucle => no ahorra nada y el flag miente;
//   (c) que UNO de los dos vertex del terreno no lo active => la luz cambia segun el camino.
// ASCII puro. (x_x)

package team.visceral.organellium.render.lighting;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TapsVerticeTest {

    private static final Path INCLUDE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_field.glsl");

    private static final Path TERRAIN_VSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh");
    private static final Path TERRAIN_FADE_VSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh");
    private static final Path TERRAIN_FSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.fsh");
    private static final Path TERRAIN_FADE_FSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.fsh");

    private static final Path FIELD = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
    private static final Path UNIFORMS = Path.of(
            "src/main/java/net/vulkanmod/vulkan/shader/Uniforms.java");

    private static String sinComentarios(Path p) throws IOException {
        assertTrue(Files.exists(p), "no existe " + p);
        return Files.readString(p, StandardCharsets.UTF_8)
                .replaceAll("(?m)//.*$", "")
                .replaceAll("(?s)/\\*.*?\\*/", "");
    }

    /**
     * El snap de `fr` existe, va SOLO con `conGradiente == false` y esta ANTES del bucle de lecturas.
     * (o_-)
     */
    @Test
    void elIncludeColapsaLaFraccionAntesDeLeerYRespetaElGradiente() throws IOException {
        String src = sinComentarios(INCLUDE);
        int guarda = src.indexOf("#ifdef ORG_TAPS_VERTICE");
        assertTrue(guarda >= 0, "falta el bloque guardado por ORG_TAPS_VERTICE");
        int snap = src.indexOf("u_OrgTaps.x < 7.5", guarda);
        assertTrue(snap > guarda, "el snap tiene que estar dentro del bloque del define");
        assertTrue(src.contains("!conGradiente && u_OrgTaps.x < 7.5"),
                "el snap NO puede aplicarse con gradiente: la derivada necesita los 8 corners");
        assertTrue(src.contains("fr.y = step(0.5, fr.y)"), "falta el nearest de Y (modo 4)");
        assertTrue(src.contains("fr.x = step(0.5, fr.x)") && src.contains("fr.z = step(0.5, fr.z)"),
                "falta el nearest de X/Z (modo 1)");
        int primerFetch = src.indexOf("fieldSample(originSec + boxSec, ls)");
        assertTrue(primerFetch > snap,
                "el snap tiene que ir ANTES de la lectura, o el flag no ahorra ni un texel");
    }

    /**
     * Los DOS vertex del terreno lo activan y declaran `u_OrgTaps`; los fragment NO lo activan (su
     * UBO de binding 1 no declara el float => un define copiado alli no compila). (x_x)
     */
    @Test
    void losDosVertexDelTerrenoActivanLosTaps() throws IOException {
        for (Path p : new Path[] {TERRAIN_VSH, TERRAIN_FADE_VSH}) {
            String src = sinComentarios(p);
            int define = src.indexOf("#define ORG_TAPS_VERTICE");
            int include = src.indexOf("#include \"organellium_field.glsl\"");
            assertTrue(define >= 0, p.getFileName() + ": no activa ORG_TAPS_VERTICE");
            assertTrue(define < include, p.getFileName() + ": el define va ANTES del include");
            assertTrue(src.contains("vec4 u_OrgTaps;"), p.getFileName() + ": no declara u_OrgTaps");
        }
        for (Path p : new Path[] {TERRAIN_FSH, TERRAIN_FADE_FSH}) {
            String src = sinComentarios(p);
            assertFalse(src.contains("ORG_TAPS_VERTICE"),
                    p.getFileName() + ": el fragment no declara u_OrgTaps, no puede activar los taps");
        }
    }

    /**
     * El default es 8 (identidad) y el flag se lee del archivo del motor, con los tres valores
     * normalizados. Si alguien cambia el default sin medirlo, esto lo dice. (o_-)
     */
    @Test
    void elDefaultEsLaIdentidadYSeLeeDelArchivo() throws IOException {
        String field = sinComentarios(FIELD);
        assertTrue(field.contains("getInt(\"organellium.light.field.taps\", 8)"),
                "el default tiene que ser 8 (trilineal): otro valor cambia el mundo sin pedirlo");
        assertTrue(field.contains("normalizaTaps("),
                "el valor del archivo se normaliza a 8/4/1");
        assertTrue(field.contains("public static MappedBuffer tapsBuf()"),
                "falta el getter que resuelve el uniforme");
        String uniforms = sinComentarios(UNIFORMS);
        assertTrue(uniforms.contains("u_OrgTaps"),
                "el uniforme no esta en vec4f_uniformMap: el shader leeria 0 (modo 1 sin pedirlo)");
    }
}
