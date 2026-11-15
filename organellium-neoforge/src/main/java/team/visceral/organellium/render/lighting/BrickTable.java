// [DELTA] (2026-11-15) - Module: neoforge
//
// LA TABLA DE PAGINAS, VISTA COMO TEXTURA (paso C1-b, la mitad que SI se puede probar sin GPU).
//
// QUE ES: el `BrickPool` decide `clave -> entrada`; esta clase dice **donde vive esa entrada en la
// textura** y **como se empaquetan los bytes de la subida**. Es aritmetica pura a proposito: la parte
// que crea la imagen y la enlaza al descriptor set necesita la GPU y una corrida, pero el MAPEO y el
// BYTE-ORDER no, y son justo donde se rompe en silencio.
//
// POR QUE HAY QUE PROBARLO (landmine 111, "el indice del tile"): si Java escribe la entrada 7 en el
// texel (7,0) y el shader la busca en el texel (0,7), el brick esta escrito, la luz no aparece y no hay
// un solo error en el log. Igual si los bytes van en el orden equivocado: la etiqueta llega invertida y
// NINGUNA clave casa (el sintoma es "el pool esta lleno y no hay luz").
//
// EL FORMATO: 1024 x 512 `R32_UINT` = 524288 texeles = 2 MB = UNA PALABRA POR ENTRADA.
// Descartado `RGBA8_UINT` (el del atlas del campo): ahi `texelFetch` devuelve `uvec4` y hay que
// recomponer la palabra con tres desplazamientos, y el orden de los cuatro canales tendria que casar con
// el del `ByteBuffer` de Java. Dos formas de romperse en silencio en vez de una.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * [DELTA] (2026-11-15) Geometria y empaquetado de la textura que espeja {@link BrickPool}.
 *
 * <p>La consulta del shader (`orgBrickLeer` en {@code organellium_brick.glsl}) es exactamente
 * {@link BrickPool#obtener}: clave -> entrada -> texel -> una palabra -> comparar etiqueta -> slot. La
 * puerta {@code BrickContractTest} exige que las dos rutas digan lo mismo.</p>
 */
public final class BrickTable {

    /** 10 bits de ancho: 1024 texeles por fila. */
    public static final int BITS_ANCHO = 10;
    public static final int ANCHO = 1 << BITS_ANCHO;            // 1024
    public static final int ALTO = BrickPool.ENTRADAS / ANCHO;   // 512
    /** Texeles totales: tiene que ser EXACTAMENTE el numero de entradas, o hay entradas sin sitio. */
    public static final int TEXELES = ANCHO * ALTO;
    /** R32_UINT = 4 bytes por texel. */
    public static final int BYTES_POR_TEXEL = 4;
    public static final int BYTES = TEXELES * BYTES_POR_TEXEL;   // 2 MB

    private BrickTable() {
    }

    /** La columna del texel de una entrada. ESPEJO de `orgBrickTexel` en el shader. (o_-) */
    public static int texelX(int entrada) {
        return entrada & (ANCHO - 1);
    }

    /** La fila del texel de una entrada. ESPEJO de `orgBrickTexel` en el shader. (o_-) */
    public static int texelY(int entrada) {
        return entrada >>> BITS_ANCHO;
    }

    /** La inversa: entrada a partir de (x, y). Es la que usa la puerta para cerrar el circulo. (o_-) */
    public static int entrada(int x, int y) {
        return x + ANCHO * y;
    }

    /**
     * [DELTA] (2026-11-15) EL TEXEL EMPAQUETADO EN UN int (`x | y << 16`), que es lo que viaja en la
     * lista de regiones de la copia dispersa.
     *
     * <p>OJO: `ImageUtil.copyBufferToImageCmdMulti` lo DESEMPAQUETA con `t & 0xFFFF` y `t >>> 16`
     * (los mismos dos 16 bits). Si uno de los dos cambiara, la entrada se escribiria en el texel de
     * OTRA seccion: luz cambiada de sitio, sin error. Por eso la formula vive AQUI, con su puerta, y no
     * suelta en el bucle de la subida.</p>
     */
    public static int texelEmpaquetado(int entrada) {
        return texelX(entrada) | (texelY(entrada) << 16);
    }

    /** La x de un texel empaquetado (espejo del `& 0xFFFF` de `ImageUtil`). (o_-) */
    public static int xEmpaquetada(int texel) {
        return texel & 0xFFFF;
    }

    /** La y de un texel empaquetado (espejo del `>>> 16` de `ImageUtil`). (o_-) */
    public static int yEmpaquetada(int texel) {
        return (texel >>> 16) & 0xFFFF;
    }

    /**
     * [DELTA] (2026-11-15) EMPAQUETA las entradas sucias para la subida.
     *
     * <p>Escribe, en ese orden, la palabra de cada indice con **byte-order LITTLE-ENDIAN explicito**. El
     * orden no es un detalle: Vulkan espera el texel `R32_UINT` en el orden del dispositivo, y un
     * `ByteBuffer` sin `order()` es BIG-endian por defecto en Java. Si se colara, la etiqueta llegaria
     * con los bytes invertidos, ninguna clave casaria y el sintoma seria "el pool tiene bricks y no hay
     * luz" -sin un error. (o_-)</p>
     *
     * @param indices que entradas subir (las de {@link BrickPool#sucios(int[])})
     * @param n       cuantas son
     * @param destino buffer donde escribirlas, desde su posicion actual
     * @return los bytes escritos
     */
    public static int empaquetar(int[] indices, int n, ByteBuffer destino) {
        ByteBuffer ordenado = destino.order(ByteOrder.LITTLE_ENDIAN);
        int escritos = 0;
        for (int k = 0; k < n; k++) {
            ordenado.putInt(BrickPool.entrada(indices[k]));
            escritos += BYTES_POR_TEXEL;
        }
        return escritos;
    }

    /**
     * [DELTA] (2026-11-15) EL VOLCADO COMPLETO (el caso `todoSucio`: arranque o entrar a un mundo con
     * miles de secciones en cache). Escribe la tabla entera, con el mismo byte-order.
     */
    public static int volcarTodo(int[] tabla, ByteBuffer destino) {
        ByteBuffer ordenado = destino.order(ByteOrder.LITTLE_ENDIAN);
        int escritos = 0;
        for (int i = 0; i < Math.min(tabla.length, TEXELES); i++) {
            ordenado.putInt(tabla[i]);
            escritos += BYTES_POR_TEXEL;
        }
        return escritos;
    }
}
