// [DELTA] LUMINA 2.0 (2026-11-17) - lib: EL FORMATO DE LA TABLA DE EMISORES.
//
// La tabla es la MISMA en Java (recoleccion) y en la GPU (SSBO): 256 entradas. El texel del nucleo guarda
// un INDICE a esta tabla, no un color, y eso hace dos cosas a la vez: ahorra memoria y hace el parpadeo
// GRATIS (la llama cambia un escalar de su entrada; el volumen no se toca). Ver `lumina-2.0.md` 3.3 y 4.7.
//
// Los indices 254 y 255 estan RESERVADOS: no son emisores.
//   254 = NINGUNO  -> no hay emisor que alcance: manda el lightmap de vanilla tal cual.
//   255 = AGREGADO -> el resto de la celda (top-K + resto): conserva tono y energia, no posicion.
package team.visceral.organellium.render.lighting.lib;

public final class TablaEmisores {

    /** Entradas de la tabla (cabe en un byte, que es lo que ocupa el indice en el texel). (o_-) */
    public static final int CAPACIDAD = 256;

    /** El resto de la celda cuando hay mas emisores que `K`. (o_-) */
    public static final int INDICE_AGREGADO = 255;

    /** No hay emisor que alcance: es el valor que deja mandar a vanilla. (o_-) */
    public static final int INDICE_NINGUNO = 254;

    /** Emisores reales por celda (top-K). El resto se agrega en `INDICE_AGREGADO`. (o_-) */
    public static final int K_POR_CELDA = 16;

    /** x(4) + y(4) + z(4) + nivelYFlags(4) + tono(4) + fase(4). (o_-) */
    public static final int BYTES_POR_EMISOR = 24;

    /** Bits del nivel dentro de `nivelYFlags`. (o_-) */
    public static final int MASCARA_NIVEL = 0x0F;
    public static final int BIT_DINAMICO = 0x10;
    public static final int MASCARA_PARPADEO = 0xE0;

    private TablaEmisores() {
    }

    /**
     * Empaqueta el nivel (0..15), si el emisor es dinamico y su grupo de parpadeo (0..7, 0 = no parpadea).
     * Lanza si algo no cabe: un valor truncado en silencio es la clase de bug que se ve a los tres dias.
     * (o_-)
     */
    public static int empaquetarNivel(int nivel, boolean dinamico, int parpadeo) {
        if (nivel < 0 || nivel > Ley.NIVEL_MAX) {
            throw new IllegalArgumentException("nivel fuera de 0..15: " + nivel);
        }
        if (parpadeo < 0 || parpadeo > 7) {
            throw new IllegalArgumentException("parpadeo fuera de 0..7: " + parpadeo);
        }
        return (nivel & MASCARA_NIVEL) | (dinamico ? BIT_DINAMICO : 0) | ((parpadeo << 5) & MASCARA_PARPADEO);
    }

    public static int nivelDe(int empaquetado) {
        return empaquetado & MASCARA_NIVEL;
    }

    public static boolean esDinamico(int empaquetado) {
        return (empaquetado & BIT_DINAMICO) != 0;
    }

    public static int parpadeoDe(int empaquetado) {
        return (empaquetado & MASCARA_PARPADEO) >>> 5;
    }

    /** Tono de 8 bits por canal, sin premultiplicar: el tono es cromaticidad, no energia. (o_-) */
    public static int empaquetarTono(int r, int g, int b) {
        return (canal(r) << 16) | (canal(g) << 8) | canal(b);
    }

    public static int rojoDe(int tono) {
        return (tono >>> 16) & 0xFF;
    }

    public static int verdeDe(int tono) {
        return (tono >>> 8) & 0xFF;
    }

    public static int azulDe(int tono) {
        return tono & 0xFF;
    }

    /** Fase (0..255) y amplitud (0..255) del parpadeo: el escalar de 4.7, sin rehornear. (o_-) */
    public static int empaquetarFase(int fase, int amplitud) {
        return (canal(amplitud) << 8) | canal(fase);
    }

    public static int faseDe(int empaquetado) {
        return empaquetado & 0xFF;
    }

    public static int amplitudDe(int empaquetado) {
        return (empaquetado >>> 8) & 0xFF;
    }

    /** Un indice de esta tabla tiene que ser un byte, o el texel del nucleo no lo puede guardar. (o_-) */
    public static boolean indiceValido(int indice) {
        return indice >= 0 && indice < CAPACIDAD;
    }

    /**
     * El color del emisor normalizado **al canal maximo**, no a la luma.
     *
     * <p>POR QUE NO A LA LUMA (esto costo dos tests el 17-11): normalizar a luma 1 empuja el canal dominante
     * por encima de 1 en cualquier fuente saturada, y recortarlo MUEVE EL MATIZ (la antorcha dejaba de ser
     * naranja). Dividir por el canal maximo conserva las proporciones canal a canal -que es el color- y
     * deja el pico en 1. Que una fuente saturada sea menos luminosa a igual nivel es fisicamente correcto,
     * y el color es lo que el General pidio no perder. (o_-)</p>
     */
    public static void tonoNormalizado(int tono, float[] salida) {
        float r = rojoDe(tono) / 255.0f;
        float g = verdeDe(tono) / 255.0f;
        float b = azulDe(tono) / 255.0f;
        float max = Math.max(r, Math.max(g, b));
        if (max <= 1.0e-4f) {
            salida[0] = 1.0f;
            salida[1] = 1.0f;
            salida[2] = 1.0f;
            return;
        }
        float k = 1.0f / max;
        salida[0] = r * k;
        salida[1] = g * k;
        salida[2] = b * k;
    }

    private static int canal(int v) {
        if (v < 0 || v > 255) {
            throw new IllegalArgumentException("canal fuera de 0..255: " + v);
        }
        return v;
    }
}
