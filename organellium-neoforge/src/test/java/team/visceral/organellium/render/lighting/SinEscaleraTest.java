// [DELTA] S3/S4 (2026-11-20) - Module: neoforge
//
// LA PUERTA DEL BORRADO: la escalera no puede volver y la caja no puede volver a ser un literal.
//
// POR QUE EXISTE: subir la caja de 8x4x8 a 16x4x16 costo CINCO corridas porque el tamano de la caja
// estaba escrito a mano en cuatro sitios y NINGUNO daba error: el campo se apagaba entero (SLOTS del
// shader), una cuarta parte no se recomponia (mascaras de 8 ints) o el atlas de sombra se escribia
// fuera. Es la familia "un numero que vive en N sitios" (landmine 175) con el sintoma de "no cambia
// nada". Esta puerta es de TEXTO y es barata: si alguien vuelve a cablear la caja, se entera aqui y no
// en una foto.
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SinEscaleraTest {

    private static final Path SHADERS = Path.of(
            "src/main/resources/assets/vulkanmod/shaders");
    private static final Path JAVA = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting");

    private static String leer(Path p) throws Exception {
        return Files.readString(p).replace("\r", "");
    }

    /**
     * **LOS FICHEROS DE LA ESCALERA NO EXISTEN.**
     *
     * <p>S3 no la apago: la borro. Un `field_ladder.csh` que vuelve a aparecer con su registro de
     * emisores seria la cuarta capa otra vez, y el compuesto ya tiene dos escritores (el near y el far).
     * (o_-)</p>
     */
    @Test
    void losFicherosDeLaEscaleraNoExisten() {
        for (String f : new String[]{
                "basic/field_ladder/field_ladder.csh",
                "../lighting/LadderEmitters.java",
                "../lighting/LadderHeights.java",
                "../lighting/LadderCache.java",
                "../lighting/ArbolLuz.java",
                "../lighting/CascadeGather.java"}) {
            if (f.endsWith(".csh")) {
                assertFalse(Files.exists(SHADERS.resolve(f)), "la escalera se borro en S3: " + f);
            } else {
                assertFalse(Files.exists(JAVA.resolve(f)), "la escalera se borro en S3: " + f);
            }
        }
    }

    /**
     * **LA CAJA SE DERIVA EN LOS SHADERS.** `SLOTS` es el numero de secciones del anillo y lo usan el
     * horneado, el splat, el blur y el far tier. Escrito a mano, una caja nueva lo deja mintiendo.
     */
    @Test
    void slotsSeDerivaDeLaCajaEnElShader() throws Exception {
        String atlas = leer(SHADERS.resolve("include/organellium_atlas.glsl"));
        assertTrue(atlas.contains("const uint SLOTS = uint(BOX_X * BOX_Y * BOX_Z);"),
                "SLOTS tiene que derivarse de BOX_* (medido: con `256u` el horneado se cayo entero)");
        assertFalse(atlas.contains("const uint SLOTS = 256u"),
                "quedo el literal de la caja vieja");
    }

    /**
     * **EL ATLAS DE SOMBRA CUBRE EL ANILLO ENTERO**: `SHADOW_TILES_ROW = ceil(sqrt(SLOTS))` y el mismo
     * numero en Java y en los dos shaders (`tileX = slot % SHADOW_TILES_ROW`).
     */
    @Test
    void elAtlasDeSombraCubreTodasLasSecciones() throws Exception {
        int slots = VoxelOccupancyBuffer.SLOTS;
        int esperado = (int) Math.ceil(Math.sqrt(slots));
        assertEquals(OrganelliumField.SHADOW_TILES_ROW, esperado,
                "SHADOW_TILES_ROW tiene que ser ceil(sqrt(SLOTS)): con 16 tiles y 1.024 secciones,"
                        + " `slot / 16` llega a 63 y el atlas solo tiene 16 filas");
        String atlas = leer(SHADERS.resolve("include/organellium_atlas.glsl"));
        assertTrue(atlas.contains("const int SHADOW_TILES_ROW = " + esperado + ";"),
                "el include tiene que declarar SHADOW_TILES_ROW = " + esperado);
        for (String f : new String[]{"include/organellium_shadow.glsl",
                "basic/field_shadow/field_shadow.csh"}) {
            String src = leer(SHADERS.resolve(f));
            assertFalse(src.contains("slot % 16") || src.contains("slot / 16"),
                    f + ": el tile de la sombra sale de 16 constantes, no de SHADOW_TILES_ROW");
        }
    }

    /**
     * **EL RADIO DE BUSQUEDA DEL FAR TIER VIAJA EN EL PUSH.** Landmine 175 medida el 21-11: el Java
     * tenia `BUSQUEDA` (y el log imprimia `busqueda=6`) mientras `field_far.csh` recorria
     * `const int FAR_BUSQUEDA = 4`: +-64 bloques. La lava a 94 bloques no se miraba NUNCA y el
     * sintoma era "el far tier no llega a 100 bloques" con el log mintiendo.
     */
    @Test
    void elRadioDeBusquedaDelFarViajaEnElPush() throws Exception {
        String kernel = leer(SHADERS.resolve("basic/field_far/field_far.csh"));
        assertFalse(kernel.contains("const int FAR_BUSQUEDA"),
                "el radio de busqueda volvio a estar cableado en el kernel: tiene que leerse de pc.busqueda");
        assertTrue(kernel.contains("pc.busqueda"),
                "el kernel tiene que usar pc.busqueda (el valor de OrganelliumFarField.BUSQUEDA)");
        assertTrue(kernel.contains("uint busqueda;"),
                "el bloque del push constant tiene que declarar `busqueda`");
        String java = leer(JAVA.resolve("OrganelliumFarField.java"));
        assertTrue(java.contains("PUSH.putInt(BUSQUEDA)"),
                "el gather no manda BUSQUEDA al kernel: el log diria un valor y el bucle usaria otro");
        assertTrue(java.contains("PUSH_SIZE = 10 * Integer.BYTES"),
                "el push del gather es de 10 palabras (8 + busqueda + alfaFP); el rebote sigue mandando 8");
        assertTrue(kernel.contains("uint alfaFP;"),
                "el bloque del push constant tiene que declarar `alfaFP` (el exponente de la cola)");
        assertTrue(java.contains("PUSH.putInt(Math.round(ALFA * 100.0f))"),
                "el gather no manda ALFA al kernel: el log diria un valor y la ley usaria otro");
    }

    /**
     * **EL ALCANCE DEL FAR TIER ES EL DOBLE DEL NIVEL DEL EMISOR.** MEDIDO el 21-11 jugando: la antorcha
     * de redstone (7) y la de alma (10) dejaban un halo grande y plano; la cola se normaliza por el nivel
     * y por eso un emisor debil tiene cola relativamente mas larga. El numero vive en el kernel
     * (`FAR_ALCANCE_FACTOR`) y en Java (`ALCANCE_FACTOR`): esta puerta los compara.
     */
    @Test
    void elAlcanceDelFarEsElDobleDelNivel() throws Exception {
        String kernel = leer(SHADERS.resolve("basic/field_far/field_far.csh"));
        assertTrue(kernel.contains("const float FAR_ALCANCE_FACTOR = 2.0;"),
                "el kernel tiene que declarar FAR_ALCANCE_FACTOR = 2.0");
        assertTrue(kernel.contains("float(dist) > float(level) * FAR_ALCANCE_FACTOR"),
                "el bucle tiene que filtrar por el nivel del emisor, no solo por `reach`");
        String java = leer(JAVA.resolve("OrganelliumFarField.java"));
        assertTrue(java.contains("ALCANCE_FACTOR = 2.0f"),
                "el espejo Java tiene que valer lo mismo que el kernel");
    }

    /**
     * **LA COLA DEL FAR TIER CUELGA DEL ULTIMO BLOQUE DEL POZO, EN LAS UNIDADES DEL CAMPO.**
     *
     * <p>MEDIDO el 21-11 jugando (antorcha de redstone nivel 7 y de alma nivel 10): "iluminan poco pero
     * tienen un area alrededor que ilumina demasiado". La rama 1 de `orgEmitterWeight` devolvia
     * `nivel/level` -una rampa LINEAL en nivel- mientras el horneado escribe `curva(nivel/15) =
     * nivel/(60-3*nivel)`; en el ultimo bloque del pozo la diferencia es 3,9x (nivel 15) a 8,3x (nivel
     * 7), y la COLA estaba normalizada contra esa escala, asi que en el borde del pozo la luz SUBIA.
     * La puerta comprueba (a) la forma canonica en el kernel compartido y (b) que la ley es MONOTONA
     * (el defecto era un salto hacia arriba en la costura). (x_x)</p>
     */
    @Test
    void laColaDelFarCuelgaDelUltimoBloqueDelPozoYEsMonotona() throws Exception {
        String inc = leer(SHADERS.resolve("include/organellium_atlas.glsl"));
        assertTrue(inc.contains("return w / (60.0 - 3.0 * w);"),
                "la rama 1 tiene que ser curva(nivel/15) = w/(60-3w), la MISMA que escribe el horneado");
        assertTrue(inc.contains("COLA_ANCLA = 1.0 / 57.0"),
                "la cola tiene que colgar de curva(1/15) = 1/57 (el ultimo bloque del pozo)");
        assertFalse(inc.contains("float(level - dist) / float(level)"),
                "la rampa lineal en nivel es el defecto: 4-8x el valor del campo en el borde del pozo");
        // (b) la ley, con la MISMA forma que el kernel: si una de las dos cambia, esto se pone rojo.
        for (int level : new int[]{7, 10, 14, 15}) {
            double prev = Double.MAX_VALUE;
            for (int d = 0; d <= level * 2; d++) {
                double v = leyDelFar(level, d);
                assertTrue(v <= prev + 1e-9,
                        "nivel " + level + " a " + d + " bloques: la ley SUBE en la costura");
                prev = v;
            }
            // y el borde del pozo vale exactamente curva(1/15) en las dos ramas
            assertEquals(1.0 / 57.0, leyDelFar(level, level - 1), 1e-9,
                    "el ultimo bloque del pozo tiene que valer curva(1/15)");
        }
    }

    /** La ley del far tier, como la escribe el kernel (rama 1 = curva, rama 2 = cola anclada). (?_?) */
    private static double leyDelFar(int level, int dist) {
        int n = level - dist;
        if (n >= 1) {
            return n / (60.0 - 3.0 * n);
        }
        double d = Math.max(dist, 1);
        double n1 = Math.max(level - 1, 1);
        return (1.0 / 57.0) * ((n1 / d) * (n1 / d));
    }

    /**
     * **LAS MASCARAS SON DE `SLOTS` BITS.** Con 8 ints (256 bits) las secciones 256..1023 no se
     * recomponian nunca: la luz se quedaba vieja en pantalla sin un solo error.
     */
    @Test
    void lasMascarasSonDeSlotsBits() throws Exception {
        String campo = leer(JAVA.resolve("OrganelliumField.java"));
        assertTrue(campo.contains("MASK_INTS = (VoxelOccupancyBuffer.SLOTS + 31) / 32"),
                "MASK_INTS tiene que derivarse de SLOTS");
        assertFalse(campo.contains("new int[8]"),
                "quedan mascaras de 8 ints (256 bits) con una caja de 1.024 secciones");
        assertFalse(campo.contains("slot < 256"),
                "`slot < 256` deja las secciones 256..1023 sin marcar para recomponer");
    }

    /**
     * **LOS CUATRO ESPEJOS DE LA CAJA, COMPARADOS DE VERDAD.** (2026-11-22)
     *
     * <p>La landmine 186 dice que el tamano de la caja vivia escrito a mano en cuatro sitios y que
     * ninguno daba error: el campo se apagaba EN SILENCIO. Esta puerta no comprueba que exista una
     * constante, comprueba que los numeros de TODO el sistema son el MISMO: el atlas de sombra de Java,
     * el del shader, el del bloom y el de la sonda de ocupacion. Sin esto, subir `BOX_Y` (el arreglo del
     * "pierde detalle a poca altura") es una ruleta. (⌒‿⌒)</p>
     */
    @Test
    void losCuatroEspejosDeLaCajaDicenElMismoNumero() throws Exception {
        int slots = VoxelOccupancyBuffer.SLOTS;
        int filas = (int) Math.ceil(Math.sqrt(slots));

        assertEquals(filas, OrganelliumField.SHADOW_TILES_ROW,
                "SHADOW_TILES_ROW tiene que ser ceil(sqrt(SLOTS))");

        String atlas = leer(SHADERS.resolve("include/organellium_atlas.glsl"));
        // [DELTA] LUMINA PERF (2026-12-02): las filas del atlas de sombra ya no son un literal: el
        // shader deriva de `ORG_SOMBRA_FILAS` (lo inyecta Java) y la reserva tiene que decir lo mismo
        // que `SHADOW_TILES_ROW`. Con la caja a 24 son 118: si el shader se quedara en 90, cada seccion
        // leeria la sombra de otra.
        assertTrue(atlas.contains("const int SHADOW_TILES_ROW = ORG_SOMBRA_FILAS;"),
                "SHADOW_TILES_ROW tiene que derivar del define (no un 90 cableado)");
        assertTrue(atlas.contains("#define ORG_SOMBRA_FILAS " + filas),
                "la reserva de ORG_SOMBRA_FILAS tiene que ser ceil(sqrt(SLOTS)) = " + filas);
        assertTrue(VoxelOccupancyBuffer.definesDeCaja().contains("#define ORG_SOMBRA_FILAS " + filas),
                "los defines que publica Java tienen que traer las filas de sombra");

        String bloom = leer(JAVA.resolve("OrganelliumBloom.java"));
        assertTrue(bloom.contains("SLOTS = VoxelOccupancyBuffer.SLOTS"),
                "el bloom tiene que derivar SLOTS de la caja (no un 1024 literal)");
        assertFalse(bloom.contains("SLOTS = 1024"),
                "el bloom volvio al literal 1024: con la caja grande, las secciones de mas no tienen halo");

        // [DELTA] S5-L128 (2026-11-23): **EL SEXTO ESPEJO, EL QUE SE OLVIDO.** `BOX_*` (atlas) y
        // `ORG_BOX_*` (terreno/entidades) son DOS copias del mismo numero. Al subir `BOX_Y` 4->16 se
        // cambio solo el del atlas: el `ext` del terreno siguio en 4 secciones y el anillo paso a
        // `sy & 3`, que COLISIONA con 16 (luz de otra seccion, R=0 en el instrumento por encima de
        // y=64). Medido hoy. Esta comparacion es lo que lo habria cazado en el build. (x_x)
        //
        // [DELTA] LUMINA PERF (2026-12-02): ya NO hay dos numeros que comparar. Los dos ficheros
        // derivan de `ORG_CAJA_*` (el define que inyecta Java), asi que la puerta exige el ALIAS y la
        // reserva se comprueba en `CajaInyectadaTest` (que la compara con VoxelOccupancyBuffer).
        String campo = leer(SHADERS.resolve("include/organellium_field.glsl"));
        String atlasSrc = leer(SHADERS.resolve("include/organellium_atlas.glsl"));
        for (String eje : new String[]{"X", "Y", "Z"}) {
            String alias = "const int ORG_BOX_" + eje + " = ORG_CAJA_" + eje + ";";
            assertTrue(campo.contains(alias),
                    "organellium_field.glsl tiene que derivar de ORG_CAJA_" + eje + " (buscaba `"
                            + alias + "`): con un numero propio volveria a haber dos verdades");
            String delAtlas = "const int BOX_" + eje + " = ORG_CAJA_" + eje + ";";
            assertTrue(atlasSrc.contains(delAtlas),
                    "organellium_atlas.glsl tiene que derivar del mismo define (buscaba `"
                            + delAtlas + "`)");
        }
    }
}
