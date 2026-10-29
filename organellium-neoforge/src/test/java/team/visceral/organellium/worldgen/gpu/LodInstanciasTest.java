// [DELTA] (2026-10-29) - Module: neoforge
//
// EL GATE DE L4: EL EMPAQUETADO DE LA INSTANCIA. 16 bytes, 4 uint. Lo que puede estar mal aqui y
// no da error es el SIGNO: el overworld empieza en Y=-64 y los 16 bits del u2 son sin signo, asi
// que sin el bias de 2048 una cueva bajo el mar se leeria como 1984 y el LOD apareceria flotando
// 2000 bloques por encima del mundo. (x_x)
package team.visceral.organellium.worldgen.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

class LodInstanciasTest {

    private static LodProductor.Celda celda(int techo, int suelo, int agua) {
        return new LodProductor.Celda(techo, suelo, agua);
    }

    /** Una celda = 16 bytes, y una rejilla de N celdas con terreno = N instancias. */
    @Test
    void unaCeldaConTerrenoEsUnaInstanciaDeDieciseisBytes() {
        var r = new LodProductor.Rejilla(0, 0, 16, 2, 2, new LodProductor.Celda[]{
                celda(64, 64, -1), LodProductor.Celda.VACIA,
                LodProductor.Celda.VACIA, celda(70, 70, -1),
        });

        assertEquals(2, LodInstancias.contar(r));
        assertEquals(32L, LodInstancias.bytes(r));
        assertEquals(16, LodInstancias.BYTES);
    }

    /**
     * El bias de Y es lo que permite guardar alturas negativas en 16 bits sin signo. Sin el, el
     * techo -64 se leeria como 65472 y el LOD saldria 2000 bloques arriba.
     */
    @Test
    void lasAlturasNegativasSobrevivenAlBias() {
        var buf = LodInstancias.reservar(1);

        LodInstancias.escribirInstancia(buf, 0, 100, 200, -64, -60, 0xFF00FF00);

        assertEquals(-64, LodInstancias.techoDe(buf, 0));
        assertEquals(-60, LodInstancias.sueloDe(buf, 0));
    }

    /** Los dos extremos del overworld caben: -64 abajo y 320 arriba. */
    @Test
    void losExtremosDelOverworldCaben() {
        var buf = LodInstancias.reservar(2);

        LodInstancias.escribirInstancia(buf, 0, 0, 0, -64, -64, 0);
        LodInstancias.escribirInstancia(buf, 1, 0, 0, 320, 320, 0);

        assertEquals(-64, LodInstancias.techoDe(buf, 0));
        assertEquals(320, LodInstancias.techoDe(buf, 1));
        assertEquals(320, LodInstancias.sueloDe(buf, 1));
    }

    /** Techo y suelo NO se pisan: van en la misma palabra (16 + 16 bits). */
    @Test
    void techoYSueloNoSePisan() {
        var buf = LodInstancias.reservar(1);

        LodInstancias.escribirInstancia(buf, 0, 0, 0, 120, 40, 0);

        assertEquals(120, LodInstancias.techoDe(buf, 0));
        assertEquals(40, LodInstancias.sueloDe(buf, 0));
    }

    /** x y z son RELATIVAS al anillo y caben en 0..65535 (el limite del quantize del vendor). */
    @Test
    void lasCoordenadasRelativasCabenEnElRangoDelVendor() {
        var buf = LodInstancias.reservar(1);

        LodInstancias.escribirInstancia(buf, 0, 8192, 8192, 64, 64, 0);

        assertEquals(8192, buf.getInt(0));
        assertEquals(8192, buf.getInt(4));
    }

    /** El color va tal cual en la cuarta palabra: luz en el alfa, como espera `uploadMesh`. */
    @Test
    void elColorVaEnLaCuartaPalabra() {
        var buf = LodInstancias.reservar(1);

        LodInstancias.escribirInstancia(buf, 0, 0, 0, 64, 64, 0xF03F76E4);

        assertEquals(0xF03F76E4, buf.getInt(12));
    }

    /** Escribir una rejilla deja las instancias en orden x + nX*z, sin huecos. */
    @Test
    void laRejillaSeEscribeSinHuecos() {
        var r = new LodProductor.Rejilla(1000, 2000, 16, 2, 1, new LodProductor.Celda[]{
                celda(64, 64, -1), LodProductor.Celda.VACIA,
        });

        var buf = LodInstancias.reservar(LodInstancias.contar(r));
        int n = LodInstancias.escribir(r, buf, 63);

        assertEquals(1, n);
        assertEquals(0, buf.getInt(0), "x relativa de la celda 0");
        assertEquals(0, buf.getInt(4), "z relativa de la celda 0");
    }

    /** La cuenta de bytes es la cifra de la puerta de VRAM: 76.800 celdas = 1,2 MB. */
    @Test
    void laCuentaDeBytesEsLaDeLaPuertaDeVram() {
        var celdas = new LodProductor.Celda[76_800];
        java.util.Arrays.fill(celdas, celda(64, 64, -1));
        var r = new LodProductor.Rejilla(0, 0, 32, 320, 240, celdas);

        assertEquals(1_228_800L, LodInstancias.bytes(r), "76.800 x 16 B");
    }
}
