// [DELTA] (2026-11-16) - Module: neoforge
//
// LA PUERTA DEL PASE UNICO ENTERO (docs/plans/luz-clusters.md, F6): el ARBOL y el KERNEL.
//
// QUE FIJA:
//   1. el arbol CONSERVA la energia (la suma de las raices == la suma de todas las fuentes, con el RESTO
//      de cada columna incluido: si se pierde ahi, una columna con lava deja el lago apagado),
//   2. los 4 hijos de un nodo son los del 2x2 de su grupo (si no, el descenso visita otra region),
//   3. la cabecera solo lista raices NO vacias (si no, el kernel recorre 25 huecos por celda),
//   4. las constantes del kernel son las de `ArbolLuz` y `LadderEmitters` (el fallo de siempre),
//   5. el kernel es UN PASE: sin `pc.copiar`, sin cadena (`prevBase`), sin aura, con el criterio de
//      error, y el muestreo lee UNA rejilla sin mezclar niveles.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PaseUnicoTest {

    private static final Path KERNEL = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh");
    private static final Path INCLUDE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_field.glsl");

    /** Un emisor empaquetado como lo escribe `LadderEmitters` (x/z locales, y con bias, nivel, color). */
    private static int packed(int lx, int ly, int lz, int nivel) {
        return lx | (lz << 4) | ((ly + LadderEmitters.Y_BIAS) << 8) | ((nivel & 15) << 24);
    }

    @BeforeEach
    void mundoVacio() {
        ArbolLuz.vaciarTodo();
        // Una ventana limpia: 20 columnas a cero (el resto del anillo no la mira nadie).
        for (int cz = -20; cz <= 20; cz++) {
            for (int cx = -20; cx <= 20; cx++) {
                LadderEmitters.columnaDePrueba(cx, cz, new int[0], new int[0], 0f, 0);
            }
        }
    }

    /** La energia de una columna de 3 antorchas (nivel 14) + un resto de lava. (o_-) */
    private static void columnaConLuz(int cx, int cz, int cuantas, float resto) {
        int[] u0 = new int[cuantas];
        int[] u1 = new int[cuantas];
        for (int k = 0; k < cuantas; k++) {
            u0[k] = packed(k, 70, 0, 14);
            u1[k] = 0xFFAA33;
        }
        LadderEmitters.columnaDePrueba(cx, cz, u0, u1, resto, 70 + LadderEmitters.Y_BIAS);
    }

    /**
     * LA ENERGIA NO SE PIERDE SUBIENDO EL ARBOL, y el RESTO de cada columna cuenta.
     *
     * <p>Es la puerta contra "la luz no llega": si el arbol suma menos de lo que hay, el charco se queda
     * corto y no hay nada mas abajo que lo arregle. (x_x)</p>
     */
    @Test
    void elArbolConservaLaEnergia() {
        float antorcha = PaseLuz.intensidadDeNivel(14);
        float lava = PaseLuz.intensidadDeNivel(15);
        columnaConLuz(3, 4, 3, 0f);                 // 3 antorchas
        columnaConLuz(-7, 12, 2, 5f * lava);        // 2 antorchas + el resto de 5 bloques de lava
        ArbolLuz.centrar(0, 0);

        float esperado = 5 * antorcha + 5f * lava;
        boolean encontrado = false;
        for (int nivel = 0; nivel < ArbolLuz.NIVELES; nivel++) {
            // Todos los grupos de ese nivel en la ventana (el centro esta en el grupo `-N/2`).
            int g0 = -ArbolLuz.N[nivel] / 2;
            float total = 0f;
            for (int dz = 0; dz < ArbolLuz.N[nivel]; dz++) {
                for (int dx = 0; dx < ArbolLuz.N[nivel]; dx++) {
                    total += ArbolLuz.intensidadDeGrupo(nivel, g0 + dx, g0 + dz);
                }
            }
            if (total > 0f) {
                assertEquals(esperado, total, esperado * 1e-4f,
                        "el nivel " + nivel + " no conserva la energia");
                encontrado = true;
            }
        }
        assertTrue(encontrado, "el arbol no tiene luz: la prueba no probo nada");
    }

    /** Los 4 hijos de un nodo son los del 2x2 de su grupo. (o_-) */
    @Test
    void losCuatroHijosSonLosDeSuGrupo() {
        columnaConLuz(1, 1, 1, 0f);
        ArbolLuz.centrar(0, 0);
        // Un nodo de 64 bloques (nivel 2) en el origen: sus hijos son los cuatro de 32.
        float padre = ArbolLuz.intensidadDe(2, 0, 0);
        float suma = 0f;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                suma += ArbolLuz.intensidadDe(3, dx * 32, dz * 32);
            }
        }
        assertEquals(padre, suma, 1e-3f, "el padre tiene que ser la suma de sus 4 hijos");
        assertTrue(padre > 0f, "el nodo del origen tiene luz (1 antorcha en la columna (1,1))");
    }

    /** La cabecera solo lista raices no vacias. (o_-) */
    @Test
    void lasRaicesSonLasNoVacias() {
        columnaConLuz(0, 0, 1, 0f);
        ArbolLuz.centrar(0, 0);
        assertEquals(1, ArbolLuz.raicesConLuz(),
                "una sola columna con luz => UNA raiz (si salen mas, el kernel recorre huecos)");
        // Otra fuente en OTRO grupo de 256 bloques (16 chunks), pero dentro de la ventana: el anillo de
        // las raices solo tiene los grupos que caben, asi que una columna a 25 grupos colisionaria.
        columnaConLuz(16, 16, 1, 0f);
        ArbolLuz.columna(16, 16);
        assertEquals(2, ArbolLuz.raicesConLuz(), "y dos cuando la luz esta en dos grupos de 256");
    }

    /** Las constantes del kernel son las de la CPU. (o_-) */
    @Test
    void lasConstantesDelKernelSonLasDeLaCpu() throws Exception {
        String k = Files.readString(KERNEL);
        assertTrue(k.contains("const int NODO_CAB = " + ArbolLuz.CAB + ";"), "NODO_CAB");
        assertTrue(k.contains("const int NODO_STRIDE = " + ArbolLuz.STRIDE + ";"), "NODO_STRIDE");
        assertTrue(k.contains("const int NODO_DIST_MIN = " + ArbolLuz.DIST_MIN + ";"), "NODO_DIST_MIN");
        assertTrue(k.contains("const float NODO_ERROR = 1.0 / 255.0;"), "NODO_ERROR");
        assertTrue(k.contains("const float COLA_MAX = " + (float) PaseLuz.TAIL_MAX + ";"), "COLA_MAX");
        assertTrue(k.contains("const int BUCK_K = " + LadderEmitters.BUCK_K + ";"), "BUCK_K");
        assertTrue(k.contains("const int BUCK_STRIDE = " + LadderEmitters.BUCK_STRIDE + ";"), "BUCK_STRIDE");
        assertTrue(k.contains("const int BUCK_PASO = " + LadderEmitters.PASO + ";"), "BUCK_PASO");
        assertTrue(k.contains("const int BUCK_YBIAS = " + LadderEmitters.Y_BIAS + ";"), "BUCK_YBIAS");
        assertTrue(k.contains("const int RESTO_I = " + LadderEmitters.RESTO_I + ";"), "RESTO_I");
        assertTrue(k.contains("const int RESTO_Y = " + LadderEmitters.RESTO_Y + ";"), "RESTO_Y");
        assertTrue(k.contains("const int RESTO_RGB = " + LadderEmitters.RESTO_RGB + ";"), "RESTO_RGB");
        assertTrue(k.contains("const int GRID = " + OrganelliumField.LADDER_GRID + ";"), "GRID");
        assertTrue(k.contains("const int GRID_Y = " + OrganelliumField.LADDER_GRID_Y + ";"), "GRID_Y");
        assertTrue(k.contains("const int PASE_LADO = 16;"), "la celda del pase unico son 16 bloques");
        // Y que el arbol cabe en el atlas: una capa de 1024x128x1024 bloques.
        assertEquals(OrganelliumField.LADDER_CELLS, OrganelliumField.LADDER_GRID
                * OrganelliumField.LADDER_GRID_Y * OrganelliumField.LADDER_GRID);
        assertEquals(64 * 16, (int) Math.pow(2, 10), "la rejilla cubre 1024 bloques (la ventana)");
        assertEquals(1, OrganelliumField.LADDER_LEVELS, "UNA capa: las otras cinco eran memoria muerta");
    }

    /** El kernel es UN PASE: ni cadena, ni aura, ni capas apagadas, y con el criterio. (o_-) */
    @Test
    void elKernelEsUnPaseUnico() throws Exception {
        String bruto = Files.readString(KERNEL);
        StringBuilder sb = new StringBuilder();
        for (String linea : bruto.split("\\R")) {
            int c = linea.indexOf("//");
            sb.append(c >= 0 ? linea.substring(0, c) : linea).append('\n');
        }
        String k = sb.toString();
        assertFalse(k.contains("pc.copiar"), "no queda el modo apagado por capa (no hay capas)");
        assertFalse(k.contains("prevBase"), "no queda la cadena: el interior ya no hereda de nadie");
        assertFalse(k.contains("orgAura("), "no queda aura");
        assertFalse(k.contains("frac"), "no queda `frac`");
        assertTrue(k.contains("crudo * rel * rel > NODO_ERROR"),
                "el kernel tiene que DESCENDER con el criterio de error");
        assertTrue(k.contains("nodos[o + 8] == NODO_HOJA"), "y sumar EXACTO en la hoja");
        // Y la combinacion: la COLA se SUMA (es aditiva por fisica: la irradiancia de varias fuentes se
        // suma) y el resultado se ACOTA a COLA_MAX, que es lo que hace imposible el lienzo blanco.
        assertTrue(k.contains("acc += v * c;"),
                "la cola se suma: es lo que hace que un pueblo se lea y una antorcha sola no");
        assertTrue(k.contains("vec3 rgb = clamp(acc, 0.0, COLA_MAX);"),
                "y el resultado se acota: sin tope, una columna de lava pinta el terreno entero a 255");
        assertTrue(k.contains("float v = orgEmitterCola(nivel, de);"),
                "la hoja tiene que evaluar la COLA, no la ley entera (la ley entera es el cubo enorme)");
        assertTrue(k.contains("uintBitsToFloat(buckets[RESTO_I + col])"),
                "la hoja tiene que sumar el RESTO de la columna (o la lava se queda apagada)");
        assertTrue(k.contains("buckets[RESTO_RGB + col]"),
                "y con SU color: un resto pintado de blanco es luz blanca por todo el terreno");
        // UN solo despacho: una escritura en la imagen y sin `pc.nivel`.
        int escrituras = 0;
        int pos = 0;
        while ((pos = k.indexOf("imageStore(", pos)) >= 0) {
            escrituras++;
            pos += 5;
        }
        assertEquals(1, escrituras, "una sola escritura: un pase, una rejilla");
        assertFalse(k.contains("pc.nivel"), "no hay nivel de capa que elegir");
        // Y la pila del arbol tiene tope (sin el, un arbol mal formado cuelga el kernel).
        assertTrue(k.contains("VISITAS_TOPE"), "el recorrido tiene que tener tope de visitas");
    }

    /**
     * LA PUERTA DE LA COMPOSICION: **nunca menos luz que vanilla**, en el camino que CUENTA.
     *
     * <p>Es la que cierra los dos reportes del 16-11: "la luz se corta a muy poca distancia" y "los mobs
     * no se iluminan". Las dos eran el mismo bug: el terreno y las entidades hacian
     * `mix(terminoDeBloqueDeVanilla, campo, fade)`, o sea que **sustituian** la luz de bloque de vanilla
     * (exacta, 1 bloque, sin degradacion por distancia) por una rejilla de 16 bloques. Fuera de la caja
     * el `fade` es 1 y la rejilla lo tapaba TODO: una antorcha a 70 bloques no iluminaba ni sus 15
     * bloques. Ahora es `max`, y la rejilla entra solo como cola sumada. (x_x)</p>
     */
    @Test
    void elTerrenoNuncaQuedaPorDebajoDeVanilla() throws Exception {
        for (String ruta : new String[]{
                "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh",
                "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh"}) {
            String s = Files.readString(Path.of(ruta));
            assertTrue(s.contains("max(Color.rgb * blockTerm, propio);"),
                    ruta + ": el termino de bloque de vanilla tiene que entrar con `max`");
            assertFalse(s.contains("mix(Color.rgb * blockTerm"),
                    ruta + ": `mix` SUSTITUYE a vanilla (era el corte de luz y los mobs a oscuras)");
            assertTrue(s.contains("orgColaLejana(preWavePos)"),
                    ruta + ": y la cola tiene que sumarse aparte");
        }
        // Las 11 variantes de entidad: el mismo criterio (si una se queda con el camino viejo, el mob de
        // esa capa se apaga aunque las demas esten bien).
        Path dir = Path.of("src/main/resources/assets/vulkanmod/shaders");
        int entidades = 0;
        try (java.util.stream.Stream<Path> raiz = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) raiz.filter(x -> x.toString().endsWith(".vsh"))::iterator) {
                String s = Files.readString(p);
                if (!s.contains("orgLuzEntidad") && !s.contains("orgFieldMaskCerca")) {
                    continue;
                }
                if (!s.contains("lightMapColor") && !s.contains("return vec4(sky")) {
                    continue;
                }
                entidades++;
                assertFalse(s.contains("mix(orgBlock, orgOwn") || s.contains("mix(block, orgScaleToBudget"),
                        p.getFileName() + ": la entidad no puede sustituir la luz de bloque de vanilla");
            }
        }
        assertTrue(entidades >= 10, "hay que revisar TODAS las variantes de entidad (se vieron "
                + entidades + ")");
    }

    /** El muestreo lee UNA rejilla y no mezcla niveles. (o_-) */
    @Test
    void elMuestreoNoMezclaNiveles() throws Exception {
        String bruto = Files.readString(INCLUDE);
        StringBuilder sb = new StringBuilder();
        for (String linea : bruto.split("\\R")) {
            int c = linea.indexOf("//");
            sb.append(c >= 0 ? linea.substring(0, c) : linea).append('\n');
        }
        String g = sb.toString();
        assertTrue(g.contains("vec3 orgLadderSample(vec3 local)"),
                "el muestreo ya no recibe un nivel: hay UNA rejilla");
        // [DELTA] (2026-11-16) la rejilla ya no es "la luz lejana": es la COLA, y se pide aparte para
        // que el shader la SUME a lo que ya hay (nunca para sustituirlo).
        assertTrue(g.contains("vec3 orgColaLejana(vec3 blockWorld)"),
                "la rejilla tiene que exponerse como COLA y por su cuenta");
        assertTrue(g.contains("return orgLadderSample(blockWorld - u_OrgField.xyz);"),
                "y no mezcla: devuelve la rejilla tal cual");
        assertFalse(g.contains("LADDER_NIVEL_TOPE"), "no queda el tope de niveles");
        assertFalse(g.contains("mix(a, b, fr)"), "no queda la mezcla de dos niveles");
        assertFalse(g.contains("escalera ?"), "fuera de la caja ya no se devuelve la rejilla en lugar de vanilla");
        assertTrue(g.contains("int idx = LADDER_BASE + slot;"),
                "el indice no lleva `nivel * LADDER_CELLS`");
    }
}
