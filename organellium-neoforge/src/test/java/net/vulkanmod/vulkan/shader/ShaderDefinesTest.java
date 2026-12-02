// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// LA PUERTA DEL ORDEN DE LOS DEFINES DEL MOTOR.
//
// POR QUE EXISTE: en GLSL `#version` tiene que ser la PRIMERA directiva. Si los defines se anteponen,
// shaderc falla con "'#version' must occur before anything else" (un error que no menciona el define)
// y el sintoma es "el shader esta roto" cuando el fallo es de orden. Y al reves: si `#version` se
// quedara en medio del bloque, el shader compilaria con la version por defecto del compilador.
//
// Esta clase NO toca `SPIRVUtils` a proposito: esa tiene un bloque estatico con shaderc (natives) y
// cargarla en un test revienta con UnsatisfiedLinkError. La aritmetica de texto vive en
// `ShaderDefines`, que es puro Java.
//
// ASCII puro. (^_^)
package net.vulkanmod.vulkan.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ShaderDefinesTest {

    private static final String DEFINES = "#define ORG_BOX_X 20\n#define ORG_BOX_Y 20\n#define ORG_BOX_Z 20";

    /** **EL BLOQUE VA DESPUES DE `#version`, NO ANTES.** */
    @Test
    void elBloqueVaDespuesDeLaVersion() {
        String src = "#version 450\nlayout (local_size_x = 64) in;\nvoid main() {}\n";
        String out = ShaderDefines.insertar(src, DEFINES);

        assertEquals("#version 450\n" + DEFINES + "\nlayout (local_size_x = 64) in;\nvoid main() {}\n", out,
                "los defines tienen que quedar entre #version y el resto: si van ANTES, GLSL no compila");
        assertTrue(out.startsWith("#version"), "la primera directiva sigue siendo #version");
    }

    /** Con espacios delante y version 460 (el terreno). */
    @Test
    void aceptaEspaciosYLaVersion460() {
        String src = "  #version 460\nvoid main() {}\n";
        String out = ShaderDefines.insertar(src, DEFINES);
        assertTrue(out.startsWith("  #version 460\n" + DEFINES), "salida: " + out);
    }

    /** Sin `#version` (los compute de esta casa) se antepone: shaderc lo acepta como cabecera. */
    @Test
    void sinVersionSeAntepone() {
        String src = "layout (local_size_x = 64) in;\nvoid main() {}\n";
        String out = ShaderDefines.insertar(src, DEFINES);
        assertTrue(out.startsWith(DEFINES + "\n"), "salida: " + out);
    }

    /** Sin defines no se toca el fuente (ni un byte). */
    @Test
    void sinDefinesElFuenteNoCambia() {
        String src = "#version 450\nvoid main() {}\n";
        assertEquals(src, ShaderDefines.insertar(src, ""));
        assertEquals(src, ShaderDefines.insertar(src, "   "));
        assertEquals(src, ShaderDefines.insertar(src, null));
    }

    /**
     * **SOLO CUENTA LA DIRECTIVA `#version`, NO UNA PALABRA EN UN COMENTARIO.**
     *
     * <p>Un comentario que diga "// #version 450" no puede capturar la insercion: quedaria el bloque
     * dentro de un comentario y los defines no existirian (o peor, a medias). (o_-)</p>
     */
    @Test
    void unComentarioNoEsLaDirectiva() {
        String src = "// #version 450 en un comentario\n#version 450\nvoid main() {}\n";
        String out = ShaderDefines.insertar(src, DEFINES);
        assertEquals("// #version 450 en un comentario\n#version 450\n" + DEFINES + "\nvoid main() {}\n", out);
    }
}
