// [DELTA] LUMINA 2.0 (2026-11-18) - lib: EL LAYOUT DE UN UBO, LEIDO DEL PROPIO SHADER.
//
// POR QUE EXISTE: el bloque `UBO` de `terrain.fsh` y su espejo Java (`TerrainPipelineBase.FragmentUbo`)
// tienen que coincidir MIEMBRO A MIEMBRO, y hoy la unica garantia es un comentario que dice "los DOS o
// ninguno". Eso ya nos costo una noche (F-SUN) y la volvera a costar: un `float` de mas o de menos son
// 4 bytes de corrimiento y ningun error de compilacion.
//
// Esta clase LEE el shader y calcula los offsets con las reglas de std140, que es el layout que declara
// el `layout(binding = 1) uniform UBO`. `LayoutUboTest` la corre contra el shader de verdad y compara con
// los offsets que el comentario documenta: si el shader cambia, el test lo dice.
//
// Reglas std140 que se aplican (las que importan aqui):
//   escalar 4/4 · vec2 8/8 · vec3 12 con alineacion 16 · vec4 16/16 · mat4 64 con alineacion 16
//   array: la STRIDE es el tamano alineado a 16 (un `vec4[8]` ocupa 128, no 8*16... que es lo mismo, pero
//   un `float[8]` ocuparia 128 y no 32). El total se redondea a 16. (o_-)
package team.visceral.organellium.render.lighting.lib;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** El layout std140 de un bloque `uniform` leido de un shader. (o_-) */
public final class LayoutUbo {

    /** Tamano y alineacion de cada tipo, en bytes, segun std140. (o_-) */
    public enum Tipo {
        FLOTANTE(4, 4), ENTERO(4, 4), SIN_SIGNO(4, 4), BOOLEANO(4, 4),
        VEC2(8, 8), VEC3(12, 16), VEC4(16, 16), MAT3(48, 16), MAT4(64, 16);

        final int bytes;
        final int alineacion;

        Tipo(int bytes, int alineacion) {
            this.bytes = bytes;
            this.alineacion = alineacion;
        }

        static Tipo de(String texto) {
            switch (texto) {
                case "float":
                    return FLOTANTE;
                case "int":
                    return ENTERO;
                case "uint":
                    return SIN_SIGNO;
                case "bool":
                    return BOOLEANO;
                case "vec2":
                    return VEC2;
                case "vec3":
                    return VEC3;
                case "vec4":
                    return VEC4;
                case "mat3":
                    return MAT3;
                case "mat4":
                    return MAT4;
                default:
                    return null;
            }
        }
    }

    /** Un miembro del bloque, ya colocado. (o_-) */
    public record Campo(String nombre, String tipo, int elementos, int offset, int bytes) {
    }

    private final String bloque;
    private final List<Campo> campos;
    private final int bytes;

    private LayoutUbo(String bloque, List<Campo> campos, int bytes) {
        this.bloque = bloque;
        this.campos = Collections.unmodifiableList(campos);
        this.bytes = bytes;
    }

    public String bloque() {
        return bloque;
    }

    public int bytes() {
        return bytes;
    }

    public List<Campo> campos() {
        return campos;
    }

    /** El offset del miembro, o -1 si no existe (un -1 en una puerta es un fallo claro). (o_-) */
    public int offsetDe(String nombre) {
        for (Campo c : campos) {
            if (c.nombre().equals(nombre)) {
                return c.offset();
            }
        }
        return -1;
    }

    /** El layout en texto, una linea por miembro: esto es lo que se mira cuando algo no cuadra. (o_-) */
    public String informe() {
        StringBuilder sb = new StringBuilder();
        sb.append("bloque ").append(bloque).append(" = ").append(bytes).append(" B\n");
        for (Campo c : campos) {
            sb.append(String.format(java.util.Locale.ROOT, "  %-26s %-6s x%-3d offset=%4d (%6.1f floats)  B=%d%n",
                    c.nombre(), c.tipo(), c.elementos(), c.offset(), c.offset() / 4.0, c.bytes()));
        }
        return sb.toString();
    }

    /**
     * Lee el PRIMER bloque `uniform` del texto y calcula sus offsets. Lanza si encuentra un tipo que no
     * conoce: es mejor un fallo ruidoso que un offset inventado. (o_-)
     */
    public static LayoutUbo desdeGlsl(String texto) {
        int ini = texto.indexOf("uniform");
        while (ini >= 0) {
            int llave = texto.indexOf('{', ini);
            if (llave < 0) {
                break;
            }
            int fin = texto.indexOf("};", llave);
            if (fin < 0) {
                break;
            }
            String cabecera = sinComentarios(texto.substring(ini, llave)).trim();
            int sp = cabecera.lastIndexOf(' ');
            String bloque = sp >= 0 ? cabecera.substring(sp + 1).trim() : cabecera;
            if (!bloque.isEmpty()) {
                return parsear(bloque, texto.substring(llave + 1, fin));
            }
            ini = texto.indexOf("uniform", fin);
        }
        throw new IllegalArgumentException("no hay bloque `uniform` en el texto");
    }

    private static LayoutUbo parsear(String bloque, String cuerpo) {
        List<Campo> campos = new ArrayList<>();
        int cursor = 0;
        int maxAlineacion = 16;
        for (String crudo : sinComentarios(cuerpo).split(";")) {
            String t = crudo.trim();
            if (t.isEmpty()) {
                continue;
            }
            int elementos = 1;
            int corchete = t.indexOf('[');
            if (corchete >= 0) {
                int cierre = t.indexOf(']', corchete);
                String n = t.substring(corchete + 1, cierre).trim();
                try {
                    elementos = Integer.parseInt(n);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("array sin tamano literal: " + t);
                }
                t = (t.substring(0, corchete) + t.substring(cierre + 1)).trim();
            }
            int sp = t.indexOf(' ');
            if (sp < 0) {
                throw new IllegalArgumentException("miembro sin tipo: " + t);
            }
            String tipoTxt = t.substring(0, sp).trim();
            String nombre = t.substring(sp + 1).trim();
            Tipo tipo = Tipo.de(tipoTxt);
            if (tipo == null) {
                throw new IllegalArgumentException("tipo no soportado en std140: " + tipoTxt);
            }
            cursor = alinear(cursor, tipo.alineacion);
            int paso = alinear(tipo.bytes, 16);
            int tam = elementos == 1 ? tipo.bytes : paso * elementos;
            campos.add(new Campo(nombre, tipoTxt, elementos, cursor, tam));
            cursor += tam;
            maxAlineacion = Math.max(maxAlineacion, tipo.alineacion);
        }
        int total = alinear(cursor, maxAlineacion);
        return new LayoutUbo(bloque, campos, total);
    }

    /** Quita `//...` y los `#include`/`#define`: el layout no depende de ellos. (o_-) */
    private static String sinComentarios(String s) {
        StringBuilder sb = new StringBuilder();
        for (String linea : s.split("\n")) {
            String l = linea;
            int barra = l.indexOf("//");
            if (barra >= 0) {
                l = l.substring(0, barra);
            }
            if (l.trim().startsWith("#")) {
                continue;
            }
            sb.append(l).append('\n');
        }
        return sb.toString();
    }

    private static int alinear(int valor, int alineacion) {
        int resto = valor % alineacion;
        return resto == 0 ? valor : valor + (alineacion - resto);
    }
}
