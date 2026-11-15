// [DELTA] (2026-11-15) - Module: neoforge
//
// LA PUERTA DE LA PERSISTENCIA DE LA LUZ LEJANA (`LadderCache`).
//
// POR QUE EXISTE: el fichero se escribe y se lee en DOS SESIONES distintas, asi que un error de
// formato no se ve en la corrida que lo escribe: se ve en la siguiente, como "la luz lejana esta
// corrida" o "el horizonte salio negro", y para entonces el que lo escribio ya no esta. Es el peor
// perfil de bug posible (diferido y silencioso), y por eso lleva puerta.
//
// QUE FIJA:
//  1. Ida y vuelta exacta (emisores Y alturas, incluidos los ceros de "sin dato").
//  2. Un fichero de OTRA version o de otro layout se DESCARTA (devuelve -1) sin tocar los datos del
//     llamador: nunca se mezcla un layout viejo con uno nuevo.
//  3. Un fichero truncado (el cliente del banco termina con `Runtime.halt`) tampoco se acepta.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LadderCacheTest {

    private static IntBuffer emisores(int n) {
        IntBuffer b = ByteBuffer.allocateDirect(LadderEmitters.MAX * LadderEmitters.INTS
                * Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        for (int i = 0; i < n * LadderEmitters.INTS; i++) {
            b.put(i, 1000 + i * 7);
        }
        return b;
    }

    /**
     * [DELTA] (2026-11-15) EL VOLCADO LLEVA DOS COSAS: las alturas Y la rejilla de secciones (el dato
     * de las cuevas), una detras de otra. Se rellena con patrones distintos para que una ida y vuelta
     * que se confunda de offset se vea.
     */
    private static int[] alturas() {
        int[] h = new int[LadderHeights.TEXELES + LadderHeights.SEC_INTS];
        for (int i = 0; i < LadderHeights.TEXELES; i++) {
            // Mezcla de "sin dato" (0), alturas con BIAS y negativas: el caso real.
            h[i] = (i % 5 == 0) ? 0 : (LadderHeights.BIAS + (i % 200) - 64);
        }
        for (int i = LadderHeights.TEXELES; i < h.length; i++) {
            // 2 bits por seccion: se llenan los cuatro valores posibles.
            h[i] = 0x55555555 * (i % 3);
        }
        return h;
    }

    @Test
    void laIdaYVueltaEsExacta(@TempDir Path dir) {
        int[] alturas = alturas();
        IntBuffer src = emisores(17);
        assertTrue(LadderCache.guardar(dir, 17, src, alturas), "tiene que escribir");

        int[] leidas = new int[LadderHeights.TEXELES + LadderHeights.SEC_INTS];
        // [DELTA] (2026-11-15) la carga escribe en un int[] (es el espejo de CPU que usa la GPU como
        // staging): el fichero NUNCA toca un buffer directo, para que la puerta corra sin LWJGL.
        int[] dst = new int[LadderEmitters.MAX * LadderEmitters.INTS];
        int n = LadderCache.cargar(dir, dst, leidas);

        assertEquals(17, n, "el numero de emisores viaja en la cabecera");
        for (int i = 0; i < 17 * LadderEmitters.INTS; i++) {
            assertEquals(src.get(i), dst[i], "emisor int " + i);
        }
        assertTrue(java.util.Arrays.equals(alturas, leidas), "alturas Y rejilla de secciones vuelven iguales (0 = sin dato)");
    }

    @Test
    void unFicheroDeOtraVersionSeDescarta(@TempDir Path dir) throws Exception {
        int[] alturas = alturas();
        assertTrue(LadderCache.guardar(dir, 3, emisores(3), alturas));

        // Se corrompe la VERSION del fichero (offset 4) como haria una build anterior.
        Path f = dir.resolve(LadderCache.FICHERO);
        byte[] crudo = Files.readAllBytes(f);
        crudo[4] = 99;
        Files.write(f, crudo);

        int[] leidas = new int[LadderHeights.TEXELES + LadderHeights.SEC_INTS];
        java.util.Arrays.fill(leidas, -1);
        int n = LadderCache.cargar(dir, new int[LadderEmitters.MAX * LadderEmitters.INTS], leidas);
        assertEquals(-1, n, "otra version se rechaza");
        assertTrue(leidas[0] == -1, "y NO toca los datos del llamador");
    }

    @Test
    void unFicheroTruncadoSeDescarta(@TempDir Path dir) throws Exception {
        assertTrue(LadderCache.guardar(dir, 9, emisores(9), alturas()));
        Path f = dir.resolve(LadderCache.FICHERO);
        byte[] crudo = Files.readAllBytes(f);
        Files.write(f, java.util.Arrays.copyOf(crudo, crudo.length / 2));

        assertEquals(-1, LadderCache.cargar(dir, new int[LadderEmitters.MAX * LadderEmitters.INTS], new int[LadderHeights.TEXELES + LadderHeights.SEC_INTS]),
                "un fichero a medias (halt a mitad de escritura) no se acepta");
    }

    @Test
    void sinFicheroNoSeInventaNada(@TempDir Path dir) {
        int[] leidas = new int[LadderHeights.TEXELES + LadderHeights.SEC_INTS];
        java.util.Arrays.fill(leidas, 7);
        assertEquals(-1, LadderCache.cargar(dir, new int[LadderEmitters.MAX * LadderEmitters.INTS], leidas));
        assertEquals(7, leidas[0], "tampoco toca nada");
        assertFalse(Files.exists(dir.resolve(LadderCache.FICHERO)));
    }
}
