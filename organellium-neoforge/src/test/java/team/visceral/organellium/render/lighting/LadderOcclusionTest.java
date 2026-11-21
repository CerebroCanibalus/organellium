// [DELTA] (2026-11-14) - Module: neoforge
//
// LA PUERTA DE LA OCLUSION DE LA LUZ LEJANA (pieza (a) de la escalera, por la via barata).
//
// QUE PRUEBA: la ley de la marcha del kernel `field_ladder.csh` (`orgBloquea`), con un mundo
// SINTETICO (alturas por chunk, sin chunks de verdad). Y de paso que el GLSL y Java dicen los mismos
// numeros: las DOS veces que se rompio este sistema hoy fue por una constante que no coincidia
// (landmines 111 y 112).
//
// Lo que NO puede probar (declarado): que la GPU ocluya igual — para eso hace falta un mundo con
// montañas a 200 bloques, y el banco de capturas solo tiene +-30 bloques pregenerados.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LadderOcclusionTest {

    private static final Path KERNEL = Path.of("src/main/resources/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh");

    @BeforeEach
    void terrenoPlano() {
        // Un mundo de altura 64 en toda la ventana: el punto de partida de cada prueba.
        // [DELTA] (2026-11-15) y la REJILLA DE SECCIONES a cero (AIRE = no bloquea): es estado
        // estatico compartido y una prueba que deje una SOLIDA cambiaria el resultado de la siguiente.
        LadderHeights.limpiarSecciones();
        for (int cz = -40; cz <= 40; cz++) {
            for (int cx = -40; cx <= 40; cx++) {
                LadderHeights.fijarAltura(cx, cz, 64);
            }
        }
    }

    /**
     * [DELTA] (2026-11-15) LA REGRESION DE LA INICIALIZACION CIRCULAR (cazada por la telemetria).
     *
     * <p>`LadderHeights` calcula `LADO = 2*LadderEmitters.RADIO + 1`. La primera version de la
     * persistencia reservaba en `LadderEmitters` un `new int[LadderHeights.TEXELES]` como campo
     * estatico: eso disparaba la inicializacion de `LadderHeights` ANTES de que `RADIO` estuviera
     * asignado => `LADO = 1` => el mapa de alturas de UN texel y la oclusion de la luz lejana
     * apagada, sin un solo error. El log lo delato: `escalera-alturas: lado=1 texeles=1/1`.</p>
     *
     * <p>El invariante que se fija aqui: `LADO` sigue al radio, se inicialice quien se inicialice
     * primero. (x_x)</p>
     */
    @Test
    void elMapaDeAlturasSigueAlRadioYNoSeQuedaEnUnTexel() {
        assertEquals(2 * LadderEmitters.RADIO + 1, LadderHeights.LADO,
                "LADO tiene que ser 2*RADIO+1: si no, se inicializo con RADIO a 0");
        assertEquals(LadderHeights.LADO * LadderHeights.LADO, LadderHeights.TEXELES);
        assertTrue(LadderHeights.TEXELES >= 25,
                "un mapa de 1 texel es la oclusion apagada en silencio (paso el 2026-11-15)");
    }

    @Test
    void unaMontanaTapaLaLuzLejana() {        // Una cresta de 120 bloques en la columna z = 6 (bloques 96..111), entre los dos puntos.
        for (int cx = -10; cx <= 10; cx++) {
            LadderHeights.fijarAltura(cx, 6, 120);
        }
        // Emisor a la altura 70 y celda a la altura 70, a 400 bloques: el rayo pasa por debajo.
        assertTrue(LadderHeights.bloquea(0, 70, 0, 0, 70, 400),
                "la cresta tiene que tapar el rayo que pasa a la altura 70");
    }

    @Test
    void unValleDejaePasarLaLuz() {
        // Todo a 64 y los dos extremos a 70: el rayo va POR ENCIMA de la superficie.
        assertFalse(LadderHeights.bloquea(0, 70, 0, 0, 70, 400),
                "sobre terreno plano el rayo pasa");
    }

    @Test
    void elRayoPorEncimaDeLaCrestaPasa() {
        for (int cx = -10; cx <= 10; cx++) {
            LadderHeights.fijarAltura(cx, 6, 120);
        }
        // Los dos extremos a 130 (por encima de la cresta de 120): no hay montaña en medio.
        assertFalse(LadderHeights.bloquea(0, 130, 0, 0, 130, 400),
                "por encima de la cresta no hay nada que tape");
    }

    @Test
    void bajoTierraSePruebaConLaRejillaDeSecciones() {
        // [DELTA] (2026-11-15) ESTE TEST CAMBIA DE SIGNIFICADO A PROPOSITO. Antes se llamaba
        // `bajoTierraNoSeTestea` y fijaba el agujero declarado: con un extremo bajo tierra se
        // abandonaba la prueba y la luz atravesaba el interior de una montana. Ahora se cruza la
        // REJILLA DE SECCIONES (2 bits) y solo bloquea la SOLIDA.
        for (int cx = -10; cx <= 10; cx++) {
            LadderHeights.fijarAltura(cx, 6, 120);
        }
        // [DELTA] S1 (2026-11-20) **ESTA ASERCION CAMBIA DE SIGNO, Y ES EL BUG QUE MIDIO S0.**
        //
        // Antes se exigia `false` ("nunca peor que antes"): un emisor enterrado que apunta a la
        // superficie NO se tapaba, y con miles de lavas bajo tierra el campo de superficie se saturaba
        // (medido: 0,1489 a 26 bloques y 0,1481 a 46 = un plato). Ahora el emisor por debajo del techo
        // de SU columna no alumbra a un receptor por encima del suyo: la luz tendria que cruzar el
        // terreno. La rejilla de secciones sigue mandando cuando los DOS extremos estan bajo tierra.
        assertTrue(LadderHeights.bloquea(0, 40, 0, 0, 70, 400),
                "un emisor enterrado no puede alumbrar la superficie atravesando el terreno (S1)");

        // Los DOS extremos dentro del terreno: ahi manda la rejilla (AIRE no tapa).
        assertFalse(LadderHeights.bloquea(0, 40, 0, 0, 40, 400),
                "con los dos extremos bajo tierra, la seccion AIRE no bloquea");

        // Una seccion SOLIDA en el camino (el "interior de la montana"): ahora SI tapa.
        LadderHeights.clasificar(0, 2, 4, LadderHeights.SOLIDA);
        assertTrue(LadderHeights.bloquea(0, 40, 0, 0, 40, 400),
                "una seccion de roca maciza entre los dos extremos tiene que tapar la luz");

        // ...y la MIXTA no decide: la superficie de un mundo normal es mixta casi siempre.
        LadderHeights.clasificar(0, 2, 4, LadderHeights.MIXTA);
        assertFalse(LadderHeights.bloquea(0, 40, 0, 0, 40, 400),
                "la seccion MIXTA no bloquea: no se sabe, y no saber nunca puede apagar una cueva");

        // La seccion SOLIDA fuera del segmento no pinta nada.
        LadderHeights.clasificar(0, 2, 4, LadderHeights.AIRE);
        LadderHeights.clasificar(0, 2, 9, LadderHeights.SOLIDA);
        assertFalse(LadderHeights.bloquea(0, 40, 0, 0, 40, 100),
                "una seccion solida FUERA del segmento no bloquea");
    }

    /**
     * **S1 (2026-11-20): un emisor ENTERRADO no alumbra la superficie.**
     *
     * <p>MEDIDO en S0: con la escalera encendida el campo lejano era un plato (0,1489 a 26 bloques de
     * la lava y 0,1481 a 46, -0,5 %); con la escalera apagada decaia (0,1510 -> 0,1373). La causa: la
     * rejilla de secciones devuelve MIXTA para una cueva y MIXTA no tapa, asi que miles de lavas
     * enterradas sumaban en la superficie. La regla: emisor por debajo del techo de SU columna y
     * receptor por encima del suyo => la luz cruzaria el terreno. (o_-)</p>
     */
    @Test
    void unEmisorEnterradoNoAlumbraLaSuperficie() {
        // Una montana de 120 en la columna del emisor (z = 6): el emisor esta a 30, bajo su techo.
        for (int cx = -10; cx <= 10; cx++) {
            LadderHeights.fijarAltura(cx, 6, 120);
        }
        assertTrue(LadderHeights.bloquea(0, 30, 6, 0, 70, 400),
                "la lava de una cueva bajo una montana no puede alumbrar la superficie atravesandola");
        // Un lago EN LA SUPERFICIE (a la altura de su columna) no se toca: sigue alumbrar.
        assertFalse(LadderHeights.bloquea(0, 64, 20, 0, 70, 400),
                "un lago en la superficie esta a la altura de su columna y no es 'enterrado'");
    }

    @Test
    void sinDatoNoBloqueaHaciaAbajoPeroSiHaciaArriba() {
        // [DELTA] S1-bis (2026-11-20) EL TEST CAMBIA DE SIGNIFICADO A PROPOSITO. Antes exigia que sin
        // dato NO bloqueara nunca ("nunca peor que antes") y eso, medido en S1, era el agujero: el
        // 86 % de la ventana de la escalera esta sin barrer (`texeles=609/4225`), asi que miles de
        // fuentes sumaban sin oclusion y el campo se saturaba (plato). Ahora la asimetria es la de la
        // fisica: sin techo medido no se alumbra HACIA ARRIBA, pero si hacia abajo (cueva a cueva).
        LadderHeights.limpiar();
        // El RECEPTOR (0,0) tiene techo medido y el EMISOR (160,160) cae en un texel sin barrer: es el
        // caso del 86 % de la ventana. El setup se COMPRUEBA (si el mapa cambia de paso, este test no
        // puede pasar por accidente).
        LadderHeights.fijarAltura(0, 0, 64);
        assertEquals(64, LadderHeights.orgHeightAt(0, 0), "setup: el receptor tiene techo medido");
        assertEquals(LadderHeights.SIN_DATO, LadderHeights.orgHeightAt(160, 160),
                "setup: el emisor NO tiene techo medido");
        assertTrue(LadderHeights.bloquea(160, 70, 160, 0, 90, 0),
                "sin dato de altura, un emisor no puede alumbrar HACIA ARRIBA: cruzaria terreno no medido");
        assertFalse(LadderHeights.bloquea(160, 70, 160, 0, 50, 0),
                "hacia ABAJO sigue sin taparse: ese es el caso que la regla vieja protegia");
    }

    @Test
    void elIndiceDelTexelEsElMismoEnJavaYEnElKernel() {
        // El anillo es `floorMod(chunk, LADO)`: el kernel lo escribe a mano (`orgFloorMod`).
        for (int v = -200; v <= 200; v++) {
            int r = LadderHeights.floorMod(v, LadderHeights.LADO);
            assertTrue(r >= 0 && r < LadderHeights.LADO, "floorMod siempre en rango: " + v);
            // La identidad que usa el kernel: `v - m*floorDiv(v,m) == floorMod(v,m)`.
            assertEquals(r, v - LadderHeights.LADO * LadderHeights.floorDiv(v, LadderHeights.LADO),
                    "floorDiv/floorMod no cuadran en " + v);
        }
    }

    @Test
    void elKernelDiceLosMismosNumerosQueJava() throws Exception {
        String glsl = Files.readString(KERNEL);
        assertTrue(glsl.contains("const int H_LADO = " + LadderHeights.LADO + ";"),
                "H_LADO del kernel != LadderHeights.LADO (" + LadderHeights.LADO + ")");
        assertTrue(glsl.contains("const int H_BIAS = " + LadderHeights.BIAS + ";"),
                "H_BIAS del kernel != LadderHeights.BIAS (" + LadderHeights.BIAS + ")");
        assertTrue(glsl.contains("const int H_PASO = " + LadderHeights.PASO_MARCHA + ";"),
                "H_PASO del kernel != LadderHeights.PASO_MARCHA (" + LadderHeights.PASO_MARCHA + ")");
        assertTrue(glsl.contains("H_SIN_DATO = " + LadderHeights.SIN_DATO + ";"),
                "H_SIN_DATO del kernel != LadderHeights.SIN_DATO (" + LadderHeights.SIN_DATO + ")");
        // [DELTA] (2026-11-15) LA REJILLA DE SECCIONES: sus cuatro numeros tienen que ser los mismos.
        // Si `S_BASE` no cuadra, el kernel leeria las ALTURAS como si fueran secciones (basura) y la
        // luz lejana se apagaria o se taparia sola: exactamente el fallo del indice del tile, otra vez.
        assertTrue(glsl.contains("const int S_LADO = " + LadderHeights.SEC_LADO + ";"),
                "S_LADO del kernel != LadderHeights.SEC_LADO (" + LadderHeights.SEC_LADO + ")");
        assertTrue(glsl.contains("const int S_ALTO = " + LadderHeights.SEC_ALTO + ";"),
                "S_ALTO del kernel != LadderHeights.SEC_ALTO (" + LadderHeights.SEC_ALTO + ")");
        assertTrue(glsl.contains("const int S_BASE = " + LadderHeights.SEC_BASE + ";"),
                "S_BASE del kernel != LadderHeights.SEC_BASE (" + LadderHeights.SEC_BASE + ")");
        // [DELTA] S1 (2026-11-20): el margen del emisor enterrado, en los dos lados.
        assertTrue(glsl.contains("const int ENTERRADO_MARGEN = " + LadderHeights.ENTERRADO_MARGEN + ";"),
                "ENTERRADO_MARGEN del kernel != LadderHeights.ENTERRADO_MARGEN");
        assertTrue(glsl.contains("const int S_PASO = " + LadderHeights.SEC_PASO + ";"),
                "S_PASO del kernel != LadderHeights.SEC_PASO (" + LadderHeights.SEC_PASO + ")");
        // Y que la marcha esta DE VERDAD en el bucle (una puerta que pasa sin probar nada es peor).
        // [DELTA] (2026-11-16) y que apunta AL SUELO de la celda levantado (`hasta`), no al centro: el
        // centro de una celda tiene el aire encima y el rayo a ras de suelo pasa por encima de las
        // crestas => "un parche de luz amarilla por todo el terreno llano" al cruzar una montana. Y a ras
        // de suelo, cualquier mogote apaga la celda entera => bordes duros.
        assertTrue(glsl.contains("orgBloquea(ivec3(ex, ey, ez), hasta)"),
                "el kernel no marcha la oclusion de las fuentes de la hoja");
        assertTrue(glsl.contains("orgBloquea(p, hasta)"),
                "el kernel no marcha la oclusion de los nodos");
        assertTrue(glsl.contains("int h = orgHeightAt(centro.x, centro.z);"),
                "la oclusion tiene que apuntar al SUELO que hay dentro de la celda");
        assertTrue(glsl.contains("ivec3 hasta = objetivo + ivec3(0, RAYO_LEVANTE, 0);"),
                "el rayo tiene que ir POR ENCIMA DEL HORIZONTE (los dos extremos levantados)");
    }

    /**
     * [DELTA] (2026-11-14) EL NUMERO DE DESCRIPTORES DEL PIPELINE TIENE QUE SER EL DEL KERNEL.
     *
     * <p>MEDIDO (costo una corrida): al anadir el mapa de alturas el kernel paso a tener TRES
     * `layout(binding = N)` y `ensureLadderPipeline` seguia declarando DOS tipos => cada dispatch
     * lanzaba una excepcion ("fallo la escalera por profundidad", 85 veces en 20 s) y `pasadas=0`: la
     * escalera NO se ejecutaba y la luz lejana desaparecia SIN que ningun test dijera nada. Esta puerta
     * es textual a proposito: lee los dos ficheros y compara. (x_x)</p>
     */
    @Test
    void elNumeroDeDescriptoresDelKernelCoincideConElPipeline() throws Exception {
        String glsl = Files.readString(KERNEL);
        // SOLO las lineas de declaracion, y sin comentarios (el kernel menciona "binding 7" en uno).
        int enKernel = 0;
        for (String linea : glsl.split("\\R")) {
            String limpia = linea;
            int c = limpia.indexOf("//");
            if (c >= 0) {
                limpia = limpia.substring(0, c);
            }
            if (limpia.contains("layout") && limpia.contains("binding")) {
                enKernel++;
            }
        }
        Path campo = Path.of("src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
        String java = Files.readString(campo);
        int i = java.indexOf("new ComputePipeline(\"basic/field_ladder/field_ladder\"");
        assertTrue(i > 0, "no encuentro la creacion del pipeline de la escalera");
        // [DELTA] (2026-11-16) HASTA EL CIERRE DE LA LLAMADA, no una ventana fija de caracteres: con
        // 700 un comentario largo empujaba el CUARTO descriptor fuera de la ventana y la puerta decia
        // "el pipeline declara 3" aunque estuvieran los 4. (x_x)
        int fin = java.indexOf("LADDER_PUSH_SIZE);", i);
        String trozo = java.substring(i, fin > i ? fin : Math.min(java.length(), i + 1400));
        int enJava = 0;
        int pos = 0;
        while ((pos = trozo.indexOf("VK_DESCRIPTOR_TYPE_", pos)) >= 0) {
            enJava++;
            pos += 5;
        }
        assertEquals(enKernel, enJava,
                "el kernel declara " + enKernel + " bindings y el pipeline " + enJava
                        + " descriptores: cada dispatch lanzaria una excepcion y la escalera no correria");
        assertTrue(trozo.indexOf("VK_DESCRIPTOR_TYPE_STORAGE_IMAGE") < trozo.indexOf("VK_DESCRIPTOR_TYPE_STORAGE_BUFFER"),
                "el binding 0 es la IMAGEN del atlas: el primer descriptor tiene que ser STORAGE_IMAGE");
    }

    /**
     * **LA GANANCIA DE LA COLA ES UNA PERILLA Y EL PUSH TIENE QUE LLEVARLA.**
     *
     * <p>Estaba como `const float COLA_GANANCIA = 4.0` en el kernel: la magnitud del campo lejano no se
     * podia A/B sin recompilar y cambiar de sesion, y el efecto buscado esta por debajo del ruido entre
     * sesiones (landmine 6/138). Ahora viaja en el push constant. Si el bloque `PasePush` y el
     * `putFloat` de Java se desalinean, la GPU lee un float de la basura: la cola sale a tope o a cero y
     * ninguno de los dos da error (landmine 165/131). Es una puerta de TEXTO porque el defecto es UN
     * campo. (x_x)</p>
     */
    @Test
    void laGananciaDeLaColaViajaEnElPushConstant() throws Exception {
        String glsl = Files.readString(KERNEL);
        assertTrue(glsl.contains("float ganancia;"),
                "el bloque PasePush del kernel tiene que declarar la ganancia");
        assertTrue(glsl.contains("magAcc * max(pc.ganancia, 1.0e-4)"),
                "la cola tiene que usar la ganancia del push, no una constante compilada");
        assertFalse(glsl.contains("const float COLA_GANANCIA ="),
                "la ganancia ya no puede ser una constante: era lo que impedia medirla");
        Path campo = Path.of("src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
        String java = Files.readString(campo);
        // 7 campos de 4 bytes + la ganancia
        assertTrue(java.contains("private static final int LADDER_PUSH_SIZE = 8 * Integer.BYTES;"),
                "el tamano del push tiene que incluir la ganancia (7 ints + 1 float)");
        assertTrue(java.contains("LADDER_PUSH.putFloat(LADDER_GANANCIA);"),
                "y Java tiene que escribirla, en el MISMO orden que el kernel la declara");
    }

    /**
     * **SIN ALTURA CONOCIDA, LA DIRECCION SE APLANA.**
     *
     * <p>`objetivo.y` es el SUELO de la columna solo cuando el mapa de alturas tiene ese chunk; sin dato
     * se queda el centro de la celda, que esta en el FONDO de la caja (35 bloques por debajo de los pies
     * con el jugador en y=202 y la caja empezando en 160). La direccion a una fuente que esta a la MISMA
     * altura salia inclinada `atan(35/d)` hacia arriba -41 grados a 40 bloques, 10 a 200- y el `N.L` de
     * un suelo llano inventaba hasta 0,66 de luz: el "velo" barnizando el terreno. La cola es un campo
     * 2D sobre XZ, asi que sin suelo conocido no se inventa la componente vertical. Es una puerta de
     * TEXTO porque el defecto es un ternario que nadie mira. (x_x)</p>
     */
    @Test
    void sinAlturaLaDireccionSeAplana() throws Exception {
        String glsl = Files.readString(KERNEL);
        assertTrue(glsl.contains("if (h == H_SIN_DATO) {") && glsl.contains("dpos.y = 0.0;"),
                "sin dato de altura la direccion no puede inclinarse hacia el fondo de la caja");
        assertFalse(glsl.contains("objetivo.y = centro.y"),
                "el fondo de la caja no es el suelo de la columna");
    }
}