// [DELTA] LUMINA PERF (2026-12-03) - Module: neoforge
//
// LA PUERTA DEL CACHE DE LA REJILLA.
//
// MEDIDO el 03-12: barrer una seccion en frio cuesta ~0,5 ms (4.096 lecturas de paleta + la
// clasificacion de opacidad por estado) y el presupuesto de recuperacion barre 64 por frame => 32 ms
// por frame. El cache de tiles ya evita el horneado, pero no el barrido: la clave del tile se calcula
// CON la rejilla, asi que sin rejilla no hay nada que preguntar. Guardar la rejilla rompe ese circulo.
//
// LO QUE FIJA ESTA PUERTA:
//   1. la COLUMNA va y vuelve INTACTA (varias secciones de la misma columna, 256 palabras cada una);
//   2. una cabecera rota, un tamano raro o un conteo imposible se RECHAZAN (nunca media rejilla:
//      seria una pared que aparece o desaparece);
//   3. la semilla del disco NO se hace dentro del `rebuildCompleto`: MEDIDO, 8.000 ficheros en un
//      frame costaron **1.250 ms** de congelacion;
//   4. la semilla NO llena la cache en RAM, para que la vuelta siguiente relea el mundo: esa
//      relectura ES la verificacion.
//
// ASCII puro. (^_^)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RejillaEnDiscoTest {

    private static final Path BUFFER = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/VoxelOccupancyBuffer.java");

    private static int[] palabras(int semilla) {
        int[] w = new int[VoxelOccupancy.WORDS32_PER_SECTION];
        for (int i = 0; i < w.length; i++) {
            w[i] = i * semilla + (i == 0 ? 0x80000000 : 0);
        }
        return w;
    }

    /** **LA COLUMNA VA Y VUELVE INTACTA**, con varias secciones dentro. */
    @Test
    void laColumnaVaYVuelveIntacta() {
        Map<Integer, int[]> entradas = new HashMap<>();
        entradas.put(4, palabras(7));
        entradas.put(12, palabras(13));
        entradas.put(-3, palabras(29));

        byte[] bytes = GridCache.empacar(entradas, 1234);
        assertNotNull(bytes, "empacar no puede devolver null");
        assertTrue(bytes.length > 3 * VoxelOccupancy.WORDS32_PER_SECTION * Integer.BYTES,
                "el fichero lleva cabecera ademas de las palabras");

        Map<Integer, int[]> leidas = GridCache.desempacar(bytes);
        assertNotNull(leidas, "la columna tiene que volver");
        assertEquals(3, leidas.size(), "las tres secciones de la columna");
        assertArrayEquals(palabras(7), leidas.get(4), "seccion 4 intacta");
        assertArrayEquals(palabras(13), leidas.get(12), "seccion 12 intacta");
        assertArrayEquals(palabras(29), leidas.get(-3), "seccion -3 intacta");
    }

    /** **LO QUE NO CUADRA SE RECHAZA ENTERO.** Nunca media rejilla: seria una pared que parpadea. */
    @Test
    void loQueNoCuadraSeRechaza() {
        Map<Integer, int[]> entradas = new HashMap<>();
        entradas.put(0, palabras(3));
        byte[] bueno = GridCache.empacar(entradas, 7);

        byte[] otraMagia = bueno.clone();
        otraMagia[0] = (byte) 0x00;
        assertNull(GridCache.desempacar(otraMagia), "otra magia => null");

        byte[] otraVersion = bueno.clone();
        otraVersion[4] = (byte) 0x7F;
        assertNull(GridCache.desempacar(otraVersion), "otra version => null");

        byte[] cuento = bueno.clone();
        cuento[12] = (byte) 0x7F;                    // 127 entradas: no cabe en el tamano
        assertNull(GridCache.desempacar(cuento), "un conteo imposible => null");

        byte[] corto = new byte[bueno.length - 1];
        System.arraycopy(bueno, 0, corto, 0, corto.length);
        assertNull(GridCache.desempacar(corto), "fichero truncado => null");

        assertNull(GridCache.desempacar(null), "sin fichero => null");
        assertNull(GridCache.desempacar(new byte[3]), "mas corto que la cabecera => null");
    }

    /**
     * **AL ENTRAR SE BARRE CON TECHO DE TIEMPO Y DESDE EL CENTRO.** La historia medida: 8.000 de
     * golpe = 32,19 ms; por cuenta (1.024/tramo) = 93-279 ms; no barrer = la luz 5-10 s tarde
     * (`sinGrillaHornado=13.715` en la partida del General). Lo que queda: un barrido con techo de
     * `REBUILD_MS` por frame, empezando por la seccion del jugador (centro) y envolviendo con modulo.
     */
    @Test
    void elArranqueBarreConTechoDeTiempoYDesdeElCentro() throws Exception {
        String src = new String(Files.readAllBytes(BUFFER), StandardCharsets.UTF_8).replace("\r", "");
        int rebuild = src.indexOf("if (rebuildCompleto) {");
        assertTrue(rebuild > 0, "no encuentro el bloque del rebuild completo");
        int fin = src.indexOf("\n        }", rebuild);
        assertTrue(fin > rebuild, "no encuentro el cierre del bloque del rebuild");
        String bloque = src.substring(rebuild, fin);
        // 1) SI barre (la version que no barria dejaba la luz 5-10 s tarde).
        assertTrue(bloque.contains("writeSlot(level, pos)"),
                "el rebuild tiene que barrer: sin barrer la rejilla llega tarde y la luz espera");
        // 2) con TECHO DE TIEMPO, no de cuenta.
        assertTrue(bloque.contains("REBUILD_MS"),
                "el barrido del arranque va con techo de TIEMPO (REBUILD_MS), no de cuenta");
        assertTrue(src.contains("\"organellium.light.field.rebuildMs\""),
                "falta la perilla del techo de tiempo del arranque");
        // 3) desde el CENTRO (la seccion del jugador) y envolviendo.
        assertTrue(bloque.contains("% SLOTS"),
                "el barrido del arranque tiene que envolver desde el centro para que el 3x3x3 del "
                        + "jugador quede listo primero");
        // 4) sin sembrar del disco dentro de ese frame (1.250 ms medidos).
        assertFalse(bloque.contains("GridCache.cargar("),
                "no se puede sembrar del disco dentro del barrido del arranque");
        // Y la recuperacion, acotada.
        assertTrue(src.contains("RECUPERACION_POR_FRAME"), "falta el tope de la recuperacion");
    }

    /**
     * **LA SEMILLA NO LLENA LA CACHE EN RAM.** Si la llenara, la vuelta siguiente no releeria el mundo
     * y la rejilla de la sesion anterior no se verificaria NUNCA (un muro borrado dejaria su sombra).
     */
    @Test
    void laSemillaNoLlenaLaCacheEnRam() throws Exception {
        String src = new String(Files.readAllBytes(BUFFER), StandardCharsets.UTF_8).replace("\r", "");
        int siembra = src.indexOf("int[] desdeDisco = GridCache.cargar(wx, wy, wz)");
        int copia = src.indexOf("System.arraycopy(desdeDisco, 0, SCRATCH, 0, SCRATCH.length)");
        assertTrue(siembra > 0 && copia > siembra, "falta la siembra del disco en `refreshSection`");
        String tramo = src.substring(siembra, Math.min(src.length(), copia + 200));
        assertTrue(!tramo.contains("SECTIONS.put"),
                "la siembra no puede llenar la cache en RAM: la proxima vuelta ES la verificacion");
        assertTrue(src.contains("SEMBRADO[rslotSiembra] = sembrada"),
                "falta marcar el slot como sembrado (sin eso el disco se siembra en cada vuelta)");
        assertTrue(src.contains("if (!sembrada && estadoRejilla == VoxelOccupancy.REJILLA_DATO"),
                "solo se guarda la rejilla leida del mundo (no la que ya vino del disco)");
        // Sin mundo no hay carpeta: `cargar` devuelve null y el barrido sigue por su camino.
        assertEquals(0, GridCache.cargar(0, 0, 0) == null ? 0 : 1,
                "sin mundo, `cargar` devuelve null");
    }
}
