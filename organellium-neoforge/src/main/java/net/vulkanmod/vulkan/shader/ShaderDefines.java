// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// LA INSERCION DE LOS DEFINES DEL MOTOR EN EL FUENTE DE UN SHADER.
//
// POR QUE UNA CLASE APARTE: `SPIRVUtils` tiene un bloque estatico que inicializa shaderc (natives).
// Cualquier test que tocara esa clase cargaria las natives y reventaria con UnsatisfiedLinkError, asi
// que la aritmetica de texto (que es donde estan los fallos posibles) vive aqui, sola, y se prueba sin
// GPU ni natives. `SPIRVUtils` solo guarda el prefijo y delega. (o_-)
//
// EL DETALLE QUE IMPORTA: en GLSL `#version` tiene que ser la PRIMERA directiva. Un `#define`
// antepuesto da un error de compilacion que no menciona el define ("'#version' must occur before
// anything else"), y se diagnostica como "el shader esta roto" cuando el fallo es de orden.
//
// ASCII puro. (^_^)
package net.vulkanmod.vulkan.shader;

public final class ShaderDefines {

    private ShaderDefines() {
    }

    /**
     * Mete {@code defines} inmediatamente DESPUES de la linea {@code #version}.
     *
     * <p>Sin {@code #version} se antepone: shaderc acepta entonces el bloque como cabecera (los
     * computes de esta casa no siempre llevan version explicita).</p>
     */
    public static String insertar(String source, String defines) {
        if (source == null || defines == null || defines.trim().isEmpty()) {
            return source;
        }
        String bloque = defines.trim();
        int ini = lineaDeVersion(source);
        if (ini < 0) {
            return bloque + "\n" + source;
        }
        int fin = source.indexOf('\n', ini);
        if (fin < 0) {
            return source + "\n" + bloque;
        }
        return source.substring(0, fin + 1) + bloque + "\n" + source.substring(fin + 1);
    }

    /** La posicion del inicio de la linea cuyo primer token es la directiva {@code #version}. */
    static int lineaDeVersion(String source) {
        int i = 0;
        int n = source.length();
        while (i < n) {
            int j = i;
            while (j < n && (source.charAt(j) == ' ' || source.charAt(j) == '\t')) {
                j++;
            }
            if (j < n && source.charAt(j) == '#') {
                int k = j + 1;
                while (k < n && (source.charAt(k) == ' ' || source.charAt(k) == '\t')) {
                    k++;
                }
                if (source.startsWith("version", k)) {
                    return i;
                }
            }
            int nl = source.indexOf('\n', i);
            if (nl < 0) {
                return -1;
            }
            i = nl + 1;
        }
        return -1;
    }
}
