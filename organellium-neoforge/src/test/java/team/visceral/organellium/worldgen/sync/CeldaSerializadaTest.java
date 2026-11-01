// [DELTA] (2026-10-31) - Module: neoforge
//
// EL CONTRATO DEL FORMATO DE LA CELDA POR LA RED.
//
// QUE SE FIJA:
//   1. La celda vuelve IGUAL: la geometria, la paleta (mismos indices, mismo orden) y los bits.
//   2. La paleta NO se corrompe con dos aires: el aire y el aire de cueva son el mismo id de LOD
//      (0), asi que si la paleta se mandara con ids de LOD los indices se correrian. Por eso va
//      el id del REGISTRO, que es inyectivo.
//   3. El tamano REAL de una celda cabe de sobra en el tope de 4 MB (y el dato se publica: sin
//      numero, el "cabia" es una opinion).
//
// POR QUE ESTOS TESTS IMPORTAN: un error aqui no da error visible, da TERRENO MAL. Si la paleta
// se corre una posicion, los bloques salen cambiados y el LOD dibuja una montana donde habia un
// lago: nada falla, nada dice nada. (x_x)
package team.visceral.organellium.worldgen.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;

import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura.Cuadro;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura.Empaquetado;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura.Paleta;

class CeldaSerializadaTest {

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    // ------------------------------------------------------------------ LA CELDA DE PRUEBA

    /** Cuantas secciones tiene la celda de prueba: 4x4 chunks por 24 franjas de 16. (o_-) */
    private static final int SEC_X = 4;
    private static final int SEC_Y = 24;
    private static final int SEC_Z = 4;
    private static final int SECCIONES = SEC_X * SEC_Y * SEC_Z;
    private static final int BITS = 4;
    private static final int LONGS_POR_SECCION = 4096 * BITS / 64;

    /**
     * Una celda como la del kombinat: 64x64x384 bloques, con terreno en las {@code capas} franjas de
     * abajo y aire arriba. Las secciones de arriba son UNIFORMES (el aire), que es lo que la
     * serializacion comprime. (o_-)
     */
    private static Cuadro celda(int startX, int startZ, int capas) {
        Paleta paleta = new Paleta();
        int aire = paleta.id(Blocks.AIR.defaultBlockState());
        int piedra = paleta.id(Blocks.STONE.defaultBlockState());
        int tierra = paleta.id(Blocks.DIRT.defaultBlockState());

        long[] longs = new long[SECCIONES * LONGS_POR_SECCION];
        int[] uniforme = new int[SECCIONES];
        int[] noAire = new int[SECCIONES];
        int[] ticking = new int[SECCIONES];
        int[] tickingFluido = new int[SECCIONES];
        int[] fluidoCuenta = new int[SECCIONES];
        Arrays.fill(uniforme, aire);

        int franjas = Math.max(0, Math.min(SEC_Y, capas / 16));
        for (int sy = 0; sy < franjas; sy++) {
            for (int cx = 0; cx < SEC_X; cx++) {
                for (int cz = 0; cz < SEC_Z; cz++) {
                    int sec = ((cz * SEC_X + cx) * SEC_Y + sy);
                    uniforme[sec] = -1;
                    for (int i = 0; i < 4096; i++) {
                        int valor = i < 256 ? tierra : piedra;
                        poner(longs, sec, i, valor);
                    }
                    noAire[sec] = 4096;
                    ticking[sec] = 4096;
                }
            }
        }

        Empaquetado e = new Empaquetado(SEC_X, SEC_Y, SEC_Z, BITS, LONGS_POR_SECCION, longs,
                uniforme, noAire, ticking, tickingFluido, fluidoCuenta);
        return new Cuadro(startX, -64, startZ, SEC_X * 16, SEC_Y * 16, SEC_Z * 16, paleta, null, e);
    }

    /** Escribe un bloque dentro de la seccion, con la aritmetica de `SimpleBitStorage`. (o_-) */
    private static void poner(long[] longs, int sec, int i, int valor) {
        int vpl = 64 / BITS;
        long mascara = (1L << BITS) - 1L;
        int base = sec * LONGS_POR_SECCION;
        longs[base + i / vpl] |= ((long) valor & mascara) << ((i % vpl) * BITS);
    }

    // ------------------------------------------------------------------ LOS TESTS

    /** LA CELDA VUELVE IGUAL. (o_-) */
    @Test
    void laCeldaVuelveIgual() {
        Cuadro original = celda(0, 0, 192);
        byte[] datos = CeldaSerializada.escribir(original);
        Cuadro vuelta = CeldaSerializada.leer(datos);

        assertEquals(original.startX(), vuelta.startX());
        assertEquals(original.startY(), vuelta.startY());
        assertEquals(original.startZ(), vuelta.startZ());
        assertEquals(original.blocksX(), vuelta.blocksX());
        assertEquals(original.blocksY(), vuelta.blocksY());
        assertEquals(original.blocksZ(), vuelta.blocksZ());

        assertEquals(original.paleta().tamano(), vuelta.paleta().tamano(), "la paleta no cambia de tamano");
        for (int i = 0; i < original.paleta().tamano(); i++) {
            assertEquals(original.paleta().estado(i), vuelta.paleta().estado(i),
                    "la paleta no puede cambiar de orden ni de estado");
        }

        Empaquetado a = original.secciones();
        Empaquetado b = vuelta.secciones();
        assertEquals(a.secX(), b.secX());
        assertEquals(a.secY(), b.secY());
        assertEquals(a.secZ(), b.secZ());
        assertEquals(a.bits(), b.bits());
        assertEquals(a.longsPorSeccion(), b.longsPorSeccion());
        assertArrayEquals(a.uniforme(), b.uniforme(), "las secciones uniformes se conservan");
        assertArrayEquals(a.noAire(), b.noAire());
        assertArrayEquals(a.ticking(), b.ticking());
        assertArrayEquals(a.tickingFluido(), b.tickingFluido());
        assertArrayEquals(a.fluidoCuenta(), b.fluidoCuenta());
        assertArrayEquals(a.longs(), b.longs(), "los bits de la celda se conservan");
    }

    /**
     * LA PALETA CON DOS AIRES: el aire y el aire de cueva son EL MISMO id de LOD (0), asi que si
     * la paleta viajara con ids de LOD se fundirian y los indices se correrian. Con el id del
     * REGISTRO cada estado tiene su sitio y la vuelta es exacta. (x_x)
     */
    @Test
    void laPaletaConDosAiresNoSeCorrompe() {
        Paleta paleta = new Paleta();
        int aire = paleta.id(Blocks.AIR.defaultBlockState());
        int cueva = paleta.id(Blocks.CAVE_AIR.defaultBlockState());
        int piedra = paleta.id(Blocks.STONE.defaultBlockState());
        assertEquals(3, paleta.tamano());

        int secX = 1;
        int secY = 1;
        int secZ = 1;
        int longsPorSeccion = 4096 * BITS / 64;
        long[] longs = new long[longsPorSeccion];
        int[] uniforme = new int[]{-1};
        int[] cero = new int[1];
        poner(longs, 0, 0, aire);
        poner(longs, 0, 1, cueva);
        poner(longs, 0, 2, piedra);

        Empaquetado e = new Empaquetado(secX, secY, secZ, BITS, longsPorSeccion, longs,
                uniforme, new int[]{3}, new int[]{3}, new int[]{0}, new int[]{0});
        Cuadro cuadro = new Cuadro(0, 0, 0, 16, 16, 16, paleta, null, e);

        Cuadro vuelta = CeldaSerializada.leer(CeldaSerializada.escribir(cuadro));

        assertEquals(3, vuelta.paleta().tamano(), "los tres estados siguen siendo tres");
        assertEquals(Blocks.AIR.defaultBlockState(), vuelta.paleta().estado(0));
        assertEquals(Blocks.CAVE_AIR.defaultBlockState(), vuelta.paleta().estado(1));
        assertEquals(Blocks.STONE.defaultBlockState(), vuelta.paleta().estado(2));
    }

    /**
     * EL TAMANO REAL. Se publica en el log porque sin el numero "cabe" es una opinion: el tope son
     * 4 MB y una celda de verdad son ~800 KB (la compresion de las secciones uniformes quita el
     * aire, que es la mayor parte del volumen). (o_-)
     */
    @Test
    void elTamanoRealDeUnaCeldaCabe() {
        Cuadro cuadro = celda(0, 0, 192);
        byte[] datos = CeldaSerializada.escribir(cuadro);
        long sinComprimir = (long) SECCIONES * LONGS_POR_SECCION * Long.BYTES;

        System.out.println("[sync-test] celda serializada=" + datos.length + " bytes (sin comprimir: "
                + sinComprimir + ") piezas=" + CeldaSerializada.piezasDe(datos.length));

        assertTrue(datos.length < CeldaSerializada.MAX_BYTES_CELDA,
                "una celda tiene que caber en el tope de " + CeldaSerializada.MAX_BYTES_CELDA);
        assertTrue(datos.length < sinComprimir,
                "la compresion de las secciones uniformes tiene que reducir el tamano");
    }

    /** La celda VACIA (todo aire) es diminuta: es el caso de una celda sobre el vacio. (o_-) */
    @Test
    void unaCeldaDeAireEsPequena() {
        Cuadro cuadro = celda(0, 0, 0);
        byte[] datos = CeldaSerializada.escribir(cuadro);

        System.out.println("[sync-test] celda de aire=" + datos.length + " bytes");

        assertTrue(datos.length < 64 * 1024, "una celda de aire son solo las cabeceras");
    }

    /** El camino por bloque NO tiene formato de red: tiene que decir que no. (o_-) */
    @Test
    void elCaminoPorBloqueNoTieneRed() {
        Paleta paleta = new Paleta();
        paleta.id(Blocks.AIR.defaultBlockState());
        Cuadro porBloque = new Cuadro(0, 0, 0, 16, 16, 16, paleta, new byte[16 * 16 * 16]);

        assertNotNull(porBloque.ids(), "es el camino por bloque");
        try {
            CeldaSerializada.escribir(porBloque);
            throw new AssertionError("el camino por bloque no se puede serializar (o_O)");
        } catch (IllegalArgumentException esperada) {
            assertTrue(esperada.getMessage().contains("empaquetada"));
        }
    }
}
