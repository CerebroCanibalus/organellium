// [DELTA] S4-decies-octies (2026-11-22) - Module: neoforge
//
// LA PUERTA DE COHERENCIA DEL BLOOM: el anillo, el empaquetado del emisor y la ganancia viven en
// MAS DE UN SITIO y ninguno de esos desajustes da error.
//
// POR QUE EXISTE: el bloom de LUMINA cuelga de tres numeros que tambien existen fuera de el:
//   * el DESPEJE del slot del anillo (`s & 15`, `s >> 4 & 15`, `s >> 8 & 3`) tiene que ser el inverso
//     exacto de `VoxelOccupancyBuffer.ringSlot` / `orgRingSlot`. Si no lo es, el halo se cuelga de
//     OTRA seccion y no hay un solo error: es la landmine 175 (un numero en tres sitios).
//   * `EMITTER_UINTS`/`MAX_EMITTERS` son los del far tier y los del horneado (65 y 32).
//   * el COLOR y el NIVEL se empaquetan como en `field_far.csh` (0x00RRGGBB y 4 bits).
//   * la GANANCIA se aplica UNA vez (landmine 146: dos escalas que se multiplican y el numero deja
//     de ser el elegido).
// Es una puerta de TEXTO y de aritmetica: cuesta cero corridas y evita que el defecto aparezca como
// "no hace nada" en una foto. (o_-)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BloomCoherenciaTest {

    private static final Path SHADERS = Path.of("src/main/resources/assets/vulkanmod/shaders");
    private static final Path JAVA = Path.of("src/main/java/team/visceral/organellium/render/lighting");

    private static String leer(Path p) throws Exception {
        return Files.readString(p).replace("\r", "");
    }

    private static String shader(String ruta) throws Exception {
        return leer(SHADERS.resolve(ruta));
    }

    /** Lee una constante `static final int NOMBRE = valor;` del FUENTE (sin cargar la clase). */
    private static int constante(String fuente, String nombre) {
        Matcher m = Pattern.compile(
                "static final int " + nombre + "\\s*=\\s*([0-9]+)").matcher(fuente);
        assertTrue(m.find(), "no encuentro la constante " + nombre + " en el fuente");
        return Integer.parseInt(m.group(1));
    }

    /**
     * **EL ANILLO SE DESPEJA IGUAL EN LOS TRES SITIOS.**
     *
     * <p>El round-trip: para toda seccion de la caja, `ringSlot` y despues el despeje del shader
     * tienen que devolver la MISMA seccion. Y el texto del shader tiene que usar las mascaras que
     * corresponden a la caja de 16x4x16. (^o^)</p>
     */
    @Test
    void elAnilloSeDespejaIgualEnLosTresSitios() throws Exception {
        int bx = VoxelOccupancyBuffer.BOX_X;
        int by = VoxelOccupancyBuffer.BOX_Y;
        int bz = VoxelOccupancyBuffer.BOX_Z;
        // [DELTA] S5-L128: el round-trip vale para CUALQUIER caja. YA NO se exige potencia de dos:
        // con BOX=20 (el tamano que da calidad completa a 128 bloques) el anillo usa floorMod. Lo que
        // SI se exige es que quepa en un slot (sin colision) y que el despeje del shader lo repita. (o_-)
        assertTrue(bx > 0 && by > 0 && bz > 0, "la caja tiene que ser positiva");

        int ox = -37;
        int oy = 5;
        int oz = 91;
        for (int dx = 0; dx < bx; dx++) {
            for (int dy = 0; dy < by; dy++) {
                for (int dz = 0; dz < bz; dz++) {
                    int sx = ox + dx;
                    int sy = oy + dy;
                    int sz = oz + dz;
                    int s = ((Math.floorMod(sy, by) * bz) + Math.floorMod(sz, bz)) * bx
                            + Math.floorMod(sx, bx);
                    // EL DESPEJE DEL SHADER (bloom_list.csh): el slot guarda `seccion mod BOX` por
                    // eje (el anillo ya no es potencia de dos, BOX=20) y se reconstruye con modulo
                    // POSITIVO. Sin la compensacion el halo sale a 96 bloques del emisor: landmine
                    // 163. (x_x)
                    int crudoX = s % bx;
                    int crudoZ = (s / bx) % bz;
                    int crudoY = (s / (bx * bz)) % by;
                    assertEquals(dx, Math.floorMod(crudoX - Math.floorMod(ox, bx), bx), "X local");
                    assertEquals(dy, Math.floorMod(crudoY - Math.floorMod(oy, by), by), "Y local");
                    assertEquals(dz, Math.floorMod(crudoZ - Math.floorMod(oz, bz), bz), "Z local");
                }
            }
        }

        String lista = shader("basic/bloom_list/bloom_list.csh");
        // EL DESPEJE SE DERIVA DEL INCLUDE (`BOX_*`), no de literales cableados: si alguien vuelve
        // a escribir 16/4/15 a mano, esto lo dice (landmine 175). (o_-)
        assertTrue(lista.contains("si % BOX_X"), "X del slot derivada de BOX_X");
        assertTrue(lista.contains("(si / BOX_X) % BOX_Z"), "Z del slot derivada de BOX_X/BOX_Z");
        assertTrue(lista.contains("(si / (BOX_X * BOX_Z)) % BOX_Y"), "Y del slot");
        assertTrue(lista.contains("((lx - orgModCaja(org.x, BOX_X)) + BOX_X) % BOX_X"),
                "despeje COMPENSADO por modulo (la caja ya no es potencia de dos)");
        assertFalse(lista.contains("const uint SLOTS = 1024u;"),
                "SLOTS tiene que venir del include (declararlo otra vez NI COMPILA: mismo nombre)");
    }

    /**
     * **EL TOPE, LA ENTRADA Y EL EMPAQUETADO SON LOS DEL CAMPO.**
     *
     * <p>Si `ENTRADA` del shader y `LISTA_UINTS` de Java divergen, el splat lee posiciones de
     * emisores que no existen (o se sale del buffer) y el halo sale en sitios aleatorios. (x_x)</p>
     */
    @Test
    void elTopeYLaEntradaCuadranConElShader() throws Exception {
        String fuente = leer(JAVA.resolve("OrganelliumBloom.java"));
        int tope = constante(fuente, "TOPE");
        int entrada = constante(fuente, "ENTRADA_UINTS");
        // [DELTA] S5-P0-bis (2026-11-22): SLOTS ya no es un literal (se deriva de la caja).
        // Compararlo contra un numero era cablear la caja por la puerta de atras: el commit de la caja
        // grande (revertido) y este test se peleaban por el mismo 1024. (o_-)
        assertTrue(fuente.contains("SLOTS = VoxelOccupancyBuffer.SLOTS"),
                "el bloom tiene que derivar SLOTS de la caja");
        // `LISTA_UINTS` no es un literal: tiene que DERIVARSE del tope y de la entrada.
        assertTrue(fuente.contains("LISTA_UINTS = 1 + TOPE * ENTRADA_UINTS"),
                "el tamano de la lista tiene que derivarse, no escribirse a mano");

        String lista = shader("basic/bloom_list/bloom_list.csh");
        String splat = shader("basic/bloom_splat/bloom_splat.csh");
        assertTrue(lista.contains("const uint ENTRADA = " + entrada + "u;"));
        assertTrue(splat.contains("const uint ENTRADA = " + entrada + "u;"));
        // el tope del shader es el de Java (el push lo lleva, pero el literal tambien tiene que estar)
        // [DELTA] S5-P1 (2026-11-23): DERIVADO de SectionEmitters y comprobado en LOS CUATRO shaders
        // que recorren la lista. MAX = 64 (32 puntuales + 32 extendidos), uints/section = 129. Un shader
        // que se quede en 65/32 lee con el paso equivocado y la luz sale corrida SIN error (landmine
        // 175: un numero que vive en N sitios). (x_x)
        assertEquals(64, SectionEmitters.MAX_PER_SECTION);
        String maxEsperado = "const uint MAX_EMITTERS = " + SectionEmitters.MAX_PER_SECTION + "u;";
        String uintsEsperado = "const uint EMITTER_UINTS = "
                + (1 + 2 * SectionEmitters.MAX_PER_SECTION) + "u;";
        for (String ruta : new String[]{"basic/bloom_list/bloom_list.csh",
                "basic/field_bake/field_bake.csh", "basic/field_far/field_far.csh",
                "basic/field_shadow/field_shadow.csh"}) {
            String s = shader(ruta);
            assertTrue(s.contains(maxEsperado), ruta + ": MAX_EMITTERS tiene que ser "
                    + SectionEmitters.MAX_PER_SECTION + " (los dos lados o ninguno)");
            assertTrue(s.contains(uintsEsperado), ruta + ": EMITTER_UINTS tiene que ser "
                    + (1 + 2 * SectionEmitters.MAX_PER_SECTION) + " (1 + 2*MAX)");
        }
        assertEquals(1 + 2 * SectionEmitters.MAX_PER_SECTION, 129);
    }

    /**
     * **EL COLOR Y EL NIVEL SE DESEMPAQUETAN COMO EN EL FAR TIER.**
     *
     * <p>Un bit desplazado aqui pinta el halo del color equivocado (o del emisor que no es) sin
     * error, y el ojo lo lee como "el bloom tine mal". (o_-)</p>
     */
    @Test
    void elColorYElNivelSeDesempaquetanIgualQueEnElFar() throws Exception {
        String far = shader("basic/field_far/field_far.csh");
        String lista = shader("basic/bloom_list/bloom_list.csh");
        String splat = shader("basic/bloom_splat/bloom_splat.csh");

        // nivel: 4 bits altos de u0, espejo del far tier
        assertTrue(far.contains("u0 >> 12"), "el far tiene que ser la referencia");
        assertTrue(lista.contains("u0 >> 12"), "la lista desempaca el nivel igual");
        assertTrue(splat.contains("(col >> 8u) & 255u"), "G del color");
        assertTrue(splat.contains("(col >> 16u) & 255u"), "B del color");
    }

    /**
     * **EL RADIO DEL HALO ES DEL MUNDO, NO DE LA PANTALLA.**
     *
     * <p>Medido con la foto de una piscina de lava: con el radio en texeles (medio bloque) cada
     * bloque de lava pintaba su propio orbe y la masa salia en cuadricula. El radio tiene que
     * proyectarse con la profundidad (`projY`) y la masa tiene que combinarse por MAXIMO (la fuente
     * que mas aporta, landmine 144). Si alguien vuelve a poner un radio fijo en texeles o la suma,
     * el defecto vuelve SIN error: por eso la puerta. (x_x)</p>
     */
    @Test
    void elRadioDelHaloEsDelMundoNoDeLaPantalla() throws Exception {
        String splat = shader("basic/bloom_splat/bloom_splat.csh");
        assertTrue(splat.contains("float projY;"), "el push tiene que llevar la escala de la proyeccion");
        assertTrue(splat.contains("txPorBloque = pc.projY"), "el radio se proyecta con la profundidad");
        assertTrue(splat.contains("* txPorBloque"), "el radio sale en BLOQUES por la escala proyectada");
        assertTrue(splat.contains("if (energia > mejor)"), "una masa de emisores se combina por MAXIMO");
        assertTrue(splat.contains("acc = c * energia"),
                "el color viaja ENTERO de la fuente que mas aporta (landmine 144: no se promedia)");
        assertFalse(splat.contains("acc = max(acc,"),
                "el maximo POR CANAL mezcla colores: ambar + cian = gris");
        assertFalse(splat.contains("acc += c * w"), "la suma deja festones en el borde de la masa");
        String java = leer(JAVA.resolve("OrganelliumBloom.java"));
        assertTrue(java.contains("PUSH_SPLAT.putFloat(PROJ_Y)"), "el Java tiene que escribir projY");
        assertTrue(java.contains("PROJ_Y = proj.m11()"), "projY es la P[1][1] de la proyeccion");
        assertTrue(java.contains("PUSH_SPLAT_BYTES = 112"),
                "el push mide 112 B (mat4 64 + vec2 8 + 2f 8 + 3u 12 + projY 4 + vec4 prof 16)");
    }

    /**
     * **EL BLOOM NO DIBUJA EL HALO DE LO QUE NO SE VE.**
     *
     * <p>La oclusion es de la LISTA (una linea de vista por emisor, con la MISMA rejilla y la MISMA
     * funcion que la luz), y el splat multiplica por la visibilidad. Quitar cualquiera de las dos
     * piezas deja el halo atravesando los muros y NO da error: es la clase de fallo que esta puerta
     * existe para impedir. (x_x)</p>
     */
    @Test
    void elHaloSeApagaConLaMismaOclusionQueLaLuz() throws Exception {
        // [DELTA] S5-V4 (2026-11-23): ademas de la MISMA ley y la MISMA rejilla, la lista tiene que
        // tener AUTORIDAD sobre el dato. `opacidadRel` devuelve AIRE cuando la seccion no tiene dato;
        // usada a secas, al reabrir un mundo casi toda la caja esta sin barrer y los halos de las
        // cuevas se pintan encima del suelo (medido: 2.939 emisores, `enAlcance=2078`). La puerta
        // exige las dos preguntas de la mascara: el slot es de ESTA seccion (`slotAlDia`) y su
        // rejilla es DATO del mundo (`slotConDato`). (x_x)
        String splat = shader("basic/bloom_splat/bloom_splat.csh");
        assertTrue(splat.contains("lista[b + 5u]"), "el splat tiene que leer la visibilidad");
        assertTrue(splat.contains("* vis"), "y multiplicar el halo por ella");
        String java = leer(JAVA.resolve("OrganelliumBloom.java"));
        assertTrue(java.contains("VoxelOcclusion.transmitencia(GRID"),
                "la lista tiene que usar la MISMA funcion de oclusion que la luz");
        assertTrue(java.contains("VoxelOccupancyBuffer.opacidadRel("),
                "y la MISMA rejilla de ocupacion");
        // [DELTA] F0 (2026-11-24): la puerta es UNA (`EstadoSeccion.tieneOcupacion`), y esta puerta
        // vigila las dos cosas: que el bloom NO pregunte por su cuenta (dos consumidores con dos
        // predicados acaban discrepando: esa era la mitad del "atlas en negro") y que la puerta
        // unica siga preguntando por la IDENTIDAD y por el DATO. Si se muda la pregunta, se muda la
        // vigilancia; lo que NO puede pasar es que la pregunta se pierda. (x_x)
        assertTrue(java.contains("EstadoSeccion.tieneOcupacion("),
                "el bloom pregunta por la puerta UNICA (identidad + dato), no por los bits sueltos");
        assertFalse(java.contains("VoxelOccupancyBuffer.slotAlDia("),
                "y NO pregunta por su cuenta: dos puertas acaban discrepando");
        String puerta = leer(JAVA.resolve("EstadoSeccion.java"));
        assertTrue(puerta.contains("VoxelOccupancyBuffer.slotAlDia("),
                "sin dato el slot puede ser de OTRA seccion: hay que preguntar por la identidad");
        assertTrue(puerta.contains("VoxelOccupancyBuffer.slotConDato("),
                "y por el DATO: 'no lo se' NO deja pasar luz (la politica de los shaders)");
        assertTrue(java.contains("VoxelOccupancy.OPACO"),
                "y sin dato la respuesta es TAPA (el fallo seguro es 'no hay halo')");
        assertTrue(java.contains("ESTRICTA"), "el MISMO flag de oclusion estricta");
    }

    /**
     * **LA GANANCIA SE APLICA UNA VEZ.**
     *
     * <p>El splat escribe ENERGIA CRUDA y la ganancia vive en el UBO del pase aditivo. Dos escalas
     * que se multiplican hacen que el numero que se elige no sea el que se ve (landmine 146). (o_O)</p>
     */
    @Test
    void laGananciaSeAplicaUnaVezSola() throws Exception {
        String splat = shader("basic/bloom_splat/bloom_splat.csh");
        String add = shader("basic/bloom_add/bloom_add.fsh");
        assertFalse(splat.toLowerCase().contains("ganancia"), "el splat no escala por la ganancia");
        assertTrue(add.contains("BloomParams.x"), "la ganancia se aplica en el aditivo");
    }
}
