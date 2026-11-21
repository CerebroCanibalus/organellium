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
        String glsl = Files.readString(INCLUDE);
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
        // [DELTA] S2 (2026-11-20): 4 bloques por celda (el doble de resolucion otra vez; la anisotropia
        // del 43 % de `charco-lago` era resolucion). EL NUMERO VIVE EN TRES SITIOS (Java push, kernel,
        // muestreo) y los tres tienen que coincidir: con dos de ellos desalineados la rejilla se coloca
        // cientos de bloques fuera y la cola se apaga sola.
        assertTrue(k.contains("const int PASE_LADO = " + OrganelliumField.LADDER_PASE + ";"),
                "el kernel tiene que usar LADDER_PASE");
        // [DELTA] T9 (2026-11-19): el muestreo tiene UNA constante (`ORG_LADDER_LADO`) para las tres
        // funciones que lo usan (magnitud, direccion y el instrumento). Se comprueba el VALOR y que no
        // haya una segunda copia suelta del numero, que es como se desincronizo en T8.
        assertTrue(glsl.contains("const int ORG_LADDER_LADO = " + OrganelliumField.LADDER_PASE + ";"),
                "el muestreo del atlas tiene que usar LADDER_PASE (si no, lee media celda corrida)");
        assertEquals(1, glsl.split("ORG_LADDER_LADO = ", -1).length - 1,
                "el numero de bloques por celda se declara UNA vez en el muestreo");
        // Y que el arbol cabe en el atlas: una capa de 64x1x64 celdas.
        assertEquals(OrganelliumField.LADDER_CELLS, OrganelliumField.LADDER_GRID
                * OrganelliumField.LADDER_GRID_Y * OrganelliumField.LADDER_GRID);
        // [DELTA] S2 (2026-11-20): EL ALCANCE ES EL PRODUCTO, no un literal. Estaba escrito
        // `assertEquals(64 * 8, 512, ...)`, que es una tautologia y por eso no podia fallar cuando el
        // lado cambio de 16 a 8 (landmine 85: un test puede bendecir el defecto). Con 4 bloques la
        // rejilla cubre 256 bloques de lado, o sea +-128 desde la caja.
        assertEquals(256, OrganelliumField.LADDER_GRID * OrganelliumField.LADDER_PASE,
                "la rejilla cubre GRID*PASE bloques (+-128 con PASE=4)");
        assertEquals(4, OrganelliumField.LADDER_PASE,
                "S2: 4 bloques por celda (la anisotropia del 43 % de `charco-lago` era resolucion)");
        // [DELTA] T7 (2026-11-19): DOS texeles por celda -tono+magnitud y DIRECCION-. Sigue siendo una
        // sola CAPA (una rejilla): el segundo texel es el vector de irradiancia, no otro nivel.
        assertEquals(2, OrganelliumField.LADDER_LEVELS,
                "una CAPA de rejilla, con dos texeles por celda (tono+magnitud y direccion)");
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
        assertTrue(k.contains("magAcc += v;"),
                "la cola se suma en la magnitud: es lo que hace que un pueblo se lea y una antorcha sola no");
        // [DELTA] (2026-11-16, noche 2) SATURACION SUAVE, NO RECORTE. El recorte duro pintaba un DISCO
        // PLANO del tope alrededor de cada fuente grande (medido: 103 bloques) con un escalon en el borde:
        // eso es la "capa de pintura marron". `x/(1+x)` es monotona y sin escalon.
        assertTrue(k.contains("float mag = x / (1.0 + x);"),
                "la magnitud se satura SUAVE: un recorte duro deja un disco plano con escalon");
        assertFalse(k.contains("clamp(magAcc, 0.0, COLA_MAX)"),
                "no puede volver el recorte duro de la magnitud");
        // [DELTA] (2026-11-16, noche 2) Y EL COLOR VOTA DONDE YA NO HAY LUZ: si la rama que descarta un
        // emisor lejano se va sin votar el tono, el mundo sale BLANCO a partir de ~30 bloques.
        assertTrue(k.contains("orgVotaTono(mejorW, mejorColor, mejorPos, wt,"),
                "un emisor que no aporta luz SI tiene que votar el tono (si no, la luz lejana es blanca)");
        // [DELTA] (2026-11-17) Y VOTA LA FUENTE DOMINANTE, NO LA MEDIA: con la media, una antorcha y una
        // lampara de la misma celda se tenian las dos del color intermedio ("se van a naranja todas").
        assertTrue(k.contains("void orgVotaTono(inout float mejorW, inout vec3 mejorColor, inout vec3 mejorPos"),
                "el tono de la celda es el de la fuente que MAS aporta, no el promedio");
        assertFalse(k.contains("tonoAcc +="), "no puede volver el promedio ponderado del tono");
        // [DELTA] (2026-11-16, tarde) EL ATLAS GUARDA TONO + MAGNITUD. Sin esto, el color premultiplicado
        // se colapsa a 1/255 y el General ve luz blanca a la distancia.
        assertTrue(k.contains("vec3 tono = orgTono(mejorColor, mejorW);"),
                "el kernel tiene que votar el TONO aparte de la magnitud");
        assertTrue(k.contains("uint(mag * 255.0 + 0.5)"),
                "y escribir la magnitud en el ALFA (el RGB es el tono normalizado)");
        assertTrue(k.contains("float orgEmitterNucleo("),
                "el tono vota tambien con el NUCLEO: sin el, una antorcha sola no tendria tono");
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
        // [DELTA] T7 (2026-11-19): DOS escrituras por celda en el MISMO pase -tono magnitud y la
        // DIRECCION de la fuente dominante-, no dos pases ni dos rejillas.
        assertEquals(2, escrituras, "dos texeles por celda: tono magnitud y direccion, un pase");
        assertFalse(k.contains("pc.nivel"), "no hay nivel de capa que elegir");
        // Y la pila del arbol tiene tope (sin el, un arbol mal formado cuelga el kernel).
        assertTrue(k.contains("VISITAS_TOPE"), "el recorrido tiene que tener tope de visitas");
    }

    /**
     * LA PUERTA DE LA COMPOSICION: **LA LEY MANDA Y EL CAMPO SOLO APORTA SOMBRA Y COLOR.**
     *
     * <p>[DELTA] LUMINA 2.0 P1 (2026-11-18) Esta puerta cambio de sentido por tercera vez, y ahora
     * fija el contrato que costo TRES corridas descubrir. Las dos versiones anteriores exigian
     * `mix(vanilla, propio, COBERTURA)`: sustituir el brillo de vanilla por el nuestro donde hubiera
     * un emisor. El defecto era que nuestro brillo venia de `orgPropio` (`min(nucleo*1.5, 1)`) y ese
     * recorte contra 1 es la BANDA BLANCA PLANA con contorno duro de la captura, ademas del +35 %
     * medido contra vanilla.</p>
     *
     * <p>AHORA la composicion tiene cuatro piezas y cada una se exige por su nombre:</p>
     * <ol>
     *   <li>el NIVEL sale del alfa del volumen TAL CUAL (0..1; `fieldSample` ya lo normalizo) — la
     *       doble division por 255 fue el bug que dejo el mundo plano a 0,125;</li>
     *   <li>la AUTORIDAD es una rampa continua (no un booleano, que daba el canto de 1 bloque);</li>
     *   <li>FUERA de la autoridad el brillo es la LEY DE VANILLA leida de `Position.a`
     *       (`orgBloqueAmbar(orgCurvaNivel(...) * ORG_LEY_GANANCIA)`), que es lo que daba antes;</li>
     *   <li>dentro, el color de la FUENTE (`tono`) manda y el ambar NO se aplica: aplicarlo teñia
     *       de violeta las llamas de alma, que son azules.</li>
     * </ol>
     */
    @Test
    void elTerrenoComponeConLaLeyYElCampoAportaSoloLaSombra() throws Exception {
        for (String ruta : new String[]{
                "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh",
                "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh"}) {
            String s = Files.readString(Path.of(ruta));
            // (1) EL NIVEL, SIN doble division
            assertTrue(s.contains("float nivelN = clamp(fld.a, 0.0, 1.0);"),
                    ruta + ": el nivel es `fld.a` TAL CUAL; `fld.a * 15/255` deja el charco a negro");
            assertFalse(s.contains("15.0 / 255.0"),
                    ruta + ": la doble division por 255 esta prohibida (ver FieldProbeEmpaquetadoTest)");
            // (2) LA AUTORIDAD, CONTINUA
            assertTrue(s.contains("float autoridad = smoothstep(0.0, 0.10, nivelN);"),
                    ruta + ": la autoridad tiene que ser una rampa (un `step` dibuja el canto de 1 bloque)");
            // (3) LA LEY DE VANILLA, LEIDA DEL VERTICE Y NO RECONSTRUIDA.
            //
            // [DELTA] LUMINA 2.0 (2026-11-18): aqui se exigia `orgBloqueAmbar(curva(nivel) * 1,5)`, o
            // sea reconstruir la ley de bloque -SIN el acabado de vanilla (dos pasos a gris + opcion de
            // brillo)-. Con `autoridad = 0` el vertice NO daba lo que daba vanilla: daba 2,9x menos a 10
            // bloques de una antorcha, y el charco moria a 4-5 bloques (medido en `sala` con la GI
            // apagada). `blockTerm` es `lightmap(bloque,cielo) - lightmap(0,cielo)`: la parte de bloque
            // del TEXEL, con su acabado y su opcion de brillo ya aplicadas. Con `skyTerm` al lado, la
            // composicion reproduce vanille al bit fuera de nuestra autoridad.
            assertTrue(s.contains("vec3 leyVanilla = blockTerm;"),
                    ruta + ": la pata de vanilla es `blockTerm`, LEIDA del lightmap del vertice"
                            + " (reconstruirla se deja fuera el acabado: fue el factor 3)");
            assertTrue(s.contains("vec3 blockTerm = max(vec3(0.0), full - skyTerm);"),
                    ruta + ": `blockTerm` tiene que salir de los DOS ejes de `Position.a`"
                            + " (ver `sample_lightmap2` y `VertexBuilder`)");
            assertTrue(s.contains("vec3 propio = orgPropio(fld.rgb);"),
                    ruta + ": nuestro aporte pasa por `orgPropio` (ganancia + acabado - suelo) y"
                            + " conserva el COLOR del horneado, no solo su luma");
            assertTrue(s.contains("vec3 brillo = mix(leyVanilla * tono, propio, autoridad);"),
                    ruta + ": la composicion es un `mix` por autoridad entre la ley (tenida) y nuestro"
                            + " brillo, que ya trae su propio color");
            // (4) EL COLOR: el tono de la fuente, y la cola fuera de la autoridad
            assertTrue(s.contains("vec3 tono = orgTinte(orgTonoLuz(fld, colaLuz), LADDER_TONO_FUERZA);"),
                    ruta + ": el tono sale del campo de 1 muestra/bloque (la caja) y no de la rejilla de 16");
            assertTrue(s.contains("orgColaLuz(preWavePos)"),
                    ruta + ": la cola (el color a la distancia) se sigue calculando");
            // [DELTA] LUMINA 2.0 P1-fix (2026-11-18) **EL RECORTE A 1 ES DE VANILLA Y VA AQUI.**
            // `LightTexture` termina en `clampColor` y el fragment multiplica DESPUES por la textura.
            // Sin el recorte, `texel * 1,4` da 0,7 donde vanilla da 0,5: MEDIDO en la escena de 49
            // antorchas, 0,717 contra 0,499 de luma media (1,44x) y 24 % de la plataforma saturada.
            assertTrue(s.contains("lightCol = min(total, vec3(1.0));"),
                    ruta + ": la luz tiene que recortarse a 1 ANTES de multiplicar por la textura,"
                            + " como el `clampColor` del lightmap de vanilla");
            // [DELTA] T7: la cola viaja al fragment con su DIRECCION y su magnitud ya escalada por
            // `(1 - autoridad)`; la regla (callar donde manda la caja) es la misma.
            assertTrue(s.contains("vColaE = vec4(orgColaDir(preWavePos) * (colaLuz.a * (1.0 - autoridad))"),
                    ruta + ": la cola tiene que callar donde manda la caja (si no, pinta la sombra"
                            + " de gris-marron: era el reporte de la noche 6)");
            // LO QUE YA NO VALE
            assertFalse(s.contains("mix(Color.rgb * blockTerm * tono, propio, cobertura)"),
                    ruta + ": la autoridad por `cobertura` sustituia el brillo de vanilla (banda blanca)");
            assertFalse(s.contains("min(nucleo * ORG_GANANCIA"), // no es textual, se deja por claridad
                    ruta + ": el recorte contra 1 era la banda blanca plana");
            assertFalse(s.contains("luma(fld.rgb) * ORG_LEY_GANANCIA") || s.contains("dot(fld.rgb, LADDER_LUM) * ORG_LEY_GANANCIA"),
                    ruta + ": la tabla PURA (sin acabado) es el factor 3 de la landmine 145");
            assertFalse(s.contains("orgRampaAutoridad("),
                    ruta + ": la rampa sobre la LUMA borraba la sombra (0 en el muro => manda vanilla)");
            assertFalse(s.contains("orgHueco("),
                    ruta + ": `orgHueco` sumaba vanilla + campo en la penumbra (el anillo mas brillante"
                            + " que la fuente) y ya no existe");
        }
        // Las 11 variantes de entidad: el mismo criterio (si una se queda con el camino viejo, el mob de
        // esa capa se apaga o pierde el color aunque las demas esten bien).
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
                assertTrue(s.contains("mix(orgBlock * orgTono, orgOwn, clamp(orgFld.a")
                                || s.contains("mix(block * tono, propio, cobertura)"),
                        p.getFileName() + ": la entidad tiene que decidir por COBERTURA, como el suelo");
                assertTrue(s.contains("LADDER_TONO_FUERZA"),
                        p.getFileName() + ": y tiene que teñirla con el tono (o el mob sale blanco)");
                // [DELTA] (2026-11-16, noche 2) LA ENTIDAD TIENE QUE LEER EL TONO DEL MISMO SITIO QUE EL
                // SUELO. Antes lo leia de la rejilla de 16 bloques, que es blanca donde no hay fuente a
                // menos de 15 => la oveja blanca sobre suelo naranja. El campo `orgFld` que ya calcula es
                // de 1 muestra por bloque: mismo color que el bloque que pisa.
                assertTrue(s.contains("orgTinte(orgTonoLuz("),
                        p.getFileName() + ": el tono de la entidad tiene que salir de SU campo (1 muestra/bloque),"
                                + " no de la rejilla de 16 (si no, la entidad y el suelo que pisa no coinciden)");
                assertFalse(s.contains("orgHueco("),
                        p.getFileName() + ": `orgHueco` ya no existe (ver `terrain.vsh`)");
            }
        }
        assertTrue(entidades >= 10, "hay que revisar TODAS las variantes de entidad (se vieron "
                + entidades + ")");
    }

    /**
     * **LAS ENTIDADES SE SOMBRAN UNA VEZ**, la de vanilla.
     *
     * <p>[DELTA] (2026-11-16, noche 3) Aqui habia un segundo sombreado por cara (`orgFaceShade`) multiplicado
     * sobre el de `minecraft_mix_light`. El `Normal` SI llega (el formato de entidad tiene 6 elementos y
     * `GraphicsPipeline` asigna `location` por indice => location 5 = NORMAL), asi que el difuso de vanilla
     * ya estaba; el segundo factor dejaba las caras laterales a 0,4·0,66 = 0,26 y la de abajo a 0,22, y
     * ademas dependia del fade de la caja: la misma entidad cambiaba de brillo al cruzar los 64 bloques.
     * Reportado: "las entidades estan bugeadas de luz, y de brillo sobre todo". (x_x)</p>
     */
    @Test
    void lasEntidadesSeSombranUnaSolaVez() throws Exception {
        Path dir = Path.of("src/main/resources/assets/vulkanmod/shaders");
        int revisados = 0;
        try (java.util.stream.Stream<Path> raiz = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) raiz.filter(x -> x.toString().endsWith(".fsh"))::iterator) {
                String s = Files.readString(p);
                revisados++;
                assertFalse(s.contains("mix(vec3(1.0), orgFaceShade"),
                        p.getFileName() + ": el difuso por cara ya lo pone `minecraft_mix_light`; multiplicarlo"
                                + " otra vez deja la cara a 0,22 y el brillo cambia con el borde de la caja");
            }
        }
        assertTrue(revisados >= 10, "hay que revisar todas las variantes de entidad (se vieron "
                + revisados + " fragment shaders)");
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
        assertTrue(g.contains("vec4 orgLadderSample(vec3 local)"),
                "el muestreo ya no recibe un nivel: hay UNA rejilla, y devuelve (tono, magnitud)");
        // [DELTA] (2026-11-16) la rejilla ya no es "la luz lejana": es la COLA, y se pide aparte para
        // que el shader la SUME a lo que ya hay (nunca para sustituirlo).
        assertTrue(g.contains("vec4 orgColaLuz(vec3 blockWorld)"),
                "la rejilla tiene que exponerse como COLA (tono + magnitud) y por su cuenta");
        assertTrue(g.contains("return orgLadderSample(blockWorld - u_OrgField.xyz);"),
                "y no mezcla: devuelve la rejilla tal cual");
        assertTrue(g.contains("const float LADDER_COLA_MAX = " + (float) PaseLuz.TAIL_MAX + ";"),
                "LADDER_COLA_MAX tiene que ser el espejo de `PaseLuz.TAIL_MAX`");
        assertTrue(g.contains("const float LADDER_TONO_FUERZA = "),
                "y la fuerza del tono sobre la luz de vanilla tiene que estar declarada, no incrustada");
        assertTrue(g.contains("vec3 orgTinte(vec3 hue, float fuerza)"),
                "el tinte tiene que pasar por `orgTinte` (el que conserva la LUMINANCIA)");
        assertTrue(g.contains("min(hue / max(lum, 0.5), vec3(1.0))") || g.contains("vec3 comp = hue / max(lum, 0.5);"),
                "conservar la energia en vez de la luminancia es lo que vuelve MARRON la penumbra");
        assertTrue(g.contains("vec3 orgTonoLuz(vec4 fld, vec4 colaLuz)"),
                "el tono tiene que mezclar las DOS escalas: la caja (1 muestra/bloque) y la cola (16 bloques)");
        assertTrue(g.contains("vec3 orgColaRgb(vec4 colaLuz)"),
                "el aporte aditivo sale de tono * magnitud, en un solo sitio");
        assertFalse(g.contains("LADDER_NIVEL_TOPE"), "no queda el tope de niveles");
        assertFalse(g.contains("mix(a, b, fr)"), "no queda la mezcla de dos niveles");
        assertFalse(g.contains("escalera ?"), "fuera de la caja ya no se devuelve la rejilla en lugar de vanilla");
        assertTrue(g.contains("int idx = LADDER_BASE + slot;"),
                "el indice no lleva `nivel * LADDER_CELLS`");
    }
}
