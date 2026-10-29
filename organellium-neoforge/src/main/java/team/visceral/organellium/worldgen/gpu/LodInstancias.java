// [DELTA] (2026-10-29) - Module: neoforge
//
// L4: EL BUFFER DE INSTANCIAS. Una celda de LOD = UNA instancia de 16 bytes.
//
// POR QUE L4 Y NO LA ARENA DE MALLA (medido, no opinion): la arena opaca de `CalderaBridge` son
// 4 MB y el vertice interno de `EXTERNAL_LOD` son 20 B => 209.715 vertices para TODO el pase. El
// plan de 256 chunks pide 76.800 celdas; con faldon en las 4 caras son 20 vertices por celda
// (10.485 celdas, 7,3x de mas) y solo con techo son 4 vertices (52.428, 1,46x de mas). NO CABE.
// Instanciado, las 76.800 celdas son 76.800 x 16 B = 1,2 MB en un SSBO y la geometria es UN quad.
//
// EL FORMATO (16 B, 4 x uint):
//   u0 = x RELATIVA a la base del anillo (0..65535, el limite del quantize del vendor)
//   u1 = z RELATIVA a la base del anillo
//   u2 = (techo + 2048) en los 16 bajos | (suelo + 2048) en los 16 altos
//   u3 = color ARGB (luz en el alfa)
//
// EL AGUA NO SE GUARDA: se deriva de `techo < nivelMar`, que es EXACTAMENTE la regla de
// `LodProductor.aguaDe`. Guardarla seria un segundo sitio donde la regla puede divergir.
//
// EL +2048 DEL u2 es el MISMO bias que usa `CalderaBridge.quantizeY`: el overworld empieza en
// Y=-64, y sin bias los 16 bits sin signo no representan negativos.
package team.visceral.organellium.worldgen.gpu;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Buffer de instancias del LOD (una celda = 16 B). Ver la cabecera del fichero.
 */
public final class LodInstancias {

    /** Bytes por instancia. */
    public static final int BYTES = 16;
    /** Bias de Y, el mismo que `CalderaBridge.quantizeY`. */
    public static final int Y_BIAS = 2048;

    private LodInstancias() {
    }

    /**
     * Cuenta las instancias que necesita una rejilla: una por celda con terreno.
     *
     * <p>La lamina de agua NO es una instancia aparte: el shader la dibuja cuando
     * {@code techo < nivelMar}, asi que una celda inundada sigue siendo UNA instancia. (o_-)</p>
     */
    public static int contar(LodProductor.Rejilla r) {
        int n = 0;

        for (int i = 0; i < r.celdas().length; i++) {
            if (!r.celdas()[i].vacia()) {
                n++;
            }
        }

        return n;
    }

    /** Bytes que ocuparia el buffer de una rejilla. Es la cifra de la puerta de VRAM. */
    public static long bytes(LodProductor.Rejilla r) {
        return (long) contar(r) * BYTES;
    }

    /**
     * Escribe el buffer de instancias de una rejilla.
     *
     * @param nivelMar nivel del mar del generador (para el color provisional del agua)
     * @return el numero de instancias escritas
     */
    public static int escribir(LodProductor.Rejilla r, ByteBuffer destino, int nivelMar) {
        int n = 0;

        for (int iz = 0; iz < r.nZ(); iz++) {
            for (int ix = 0; ix < r.nX(); ix++) {
                LodProductor.Celda c = r.en(ix, iz);

                if (c.vacia()) {
                    continue;
                }

                escribirInstancia(destino, n, ix * r.paso(), iz * r.paso(),
                        c.techo(), c.suelo(),
                        LodMalla.colorDe(c.techo(), c.agua(), nivelMar));
                n++;
            }
        }

        return n;
    }

    /**
     * Escribe UNA instancia. Publica aparte para poder probar el empaquetado sin construir una
     * rejilla: el bias y los 16 bits son justo donde un signo mal puesto no da error.
     */
    public static void escribirInstancia(ByteBuffer destino, int indice,
                                         int x, int z, int techo, int suelo, int color) {
        int base = indice * BYTES;
        destino.putInt(base, x);
        destino.putInt(base + 4, z);
        destino.putInt(base + 8, ((techo + Y_BIAS) & 0xFFFF) | (((suelo + Y_BIAS) & 0xFFFF) << 16));
        destino.putInt(base + 12, color);
    }

    /** Lee el techo de una instancia escrita. Espejo de {@link #escribirInstancia}, para el test. */
    public static int techoDe(ByteBuffer destino, int indice) {
        int u2 = destino.getInt(indice * BYTES + 8);
        return (u2 & 0xFFFF) - Y_BIAS;
    }

    /** Lee el suelo de una instancia escrita. */
    public static int sueloDe(ByteBuffer destino, int indice) {
        int u2 = destino.getInt(indice * BYTES + 8);
        return ((u2 >>> 16) & 0xFFFF) - Y_BIAS;
    }

    /** Reserva el buffer directo que espera el SSBO (little endian). */
    public static ByteBuffer reservar(int instancias) {
        return ByteBuffer.allocateDirect(Math.max(BYTES, instancias * BYTES))
                .order(ByteOrder.LITTLE_ENDIAN);
    }
}
