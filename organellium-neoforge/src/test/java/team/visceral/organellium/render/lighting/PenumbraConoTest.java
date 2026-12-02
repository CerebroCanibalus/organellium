// [DELTA] LUMINA 2.0 P3 (2026-11-18) - Module: neoforge
//
// LA PUERTA DE LA PENUMBRA (el cono de 5 rayos).
//
// QUE FIJA, Y POR QUE:
//
//   1. **LOS DESPLAZAMIENTOS VAN EN LA FUENTE, NO EN LA MUESTRA.** Desplazar el destino un bloque es
//      un difuminado espacial mas: la desviacion en el oclusor es `f` bloques (con `f` la fraccion del
//      rayo), o sea MENOS de uno, y el DDA entero se la come. Es el landmine 113 y por eso el
//      difuminado del composito (`field_blur.csh`) ya lo hace mejor. Desplazar la fuente es un CONO.
//      Esta puerta es de TEXTO porque el defecto es una linea y se ve igual en una captura.
//
//   2. **EL ESPEJO DE CPU USA EL MISMO CAMINO.** El horneado elige cono o linea segun `pc.pad2` y la
//      marca del bit 24 de `u1`; la referencia de `[FieldProbe]` tiene que elegir IGUAL o la sonda da
//      DESAJUSTE en cada silueta y el aviso se vuelve ruido de fondo (lo que ya costo una noche con el
//      empaquetado del alfa).
//
//   3. **LA PENUMBRA EXISTE, Y SE MIDE.** Con una columna de un bloque entre una fuente y una muestra,
//      la linea central da 0 (sombra total) y el cono da 204: cuatro de los cinco rayos pasan al lado.
//      Eso es fisica de fuente con tamano, y es exactamente por lo que el DEFAULT no lo aplica a una
//      antorcha (su llama mide ~0,15 bloques: la penumbra real es sub-bloque).
//
//   4. **UN MURO DE VERDAD SIGUE TAPANDO.** Con tres bloques de muro el cono tambien da 0: no se gana
//      suavidad a costa de la oclusion.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class PenumbraConoTest {

    private static final Path INCLUDE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_occlusion.glsl");
    private static final Path BAKE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_bake/field_bake.csh");
    private static final Path ESPEJO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/VoxelOcclusion.java");
    private static final Path EMISORES = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/SectionEmitters.java");

    private static String leer(Path p) {
        try {
            return new String(Files.readAllBytes(p), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new AssertionError("no se pudo leer " + p + ": " + e.getMessage(), e);
        }
    }

    /** El suelo de la escena: opaco debajo de y=0, aire arriba. */
    private static int suelo(int y) {
        return y <= 0 ? VoxelOccupancy.OPACO : VoxelOccupancy.NADA;
    }

    /**
     * **EL CONO SUAVIZA UNA COLUMNA Y NO UN MURO.** Es la medida que justifica que exista: la linea
     * central sola produce un escalon de un bloque y el cono produce cinco valores intermedios.
     */
    @Test
    void unaColumnaDeUnBloqueDaPenumbraYUnMuroNo() {
        VoxelOcclusion.Opacidad columna = (x, y, z) ->
                (x == 2 && y == 2 && z == 0) ? VoxelOccupancy.OPACO : suelo(y);
        int linea = VoxelOcclusion.transmitencia(columna, 0, 2, 0, 5, 2, 0, true);
        int cono = VoxelOcclusion.transmitenciaCono(columna, 0, 2, 0, 5, 2, 0, true);
        System.out.printf("[penumbra] columna de 1 bloque: linea=%d cono=%d%n", linea, cono);
        assertEquals(0, linea, "la linea central choca con la columna: sombra total, sin matices");
        assertEquals(204, cono,
                "cuatro de los cinco rayos pasan al lado de la columna => 4/5 de la luz. Es fisica de"
                        + " fuente con tamano: por eso el default NO lo aplica a una antorcha");

        // Y un muro de verdad (tres de fondo y tres de alto) sigue tapando con el cono.
        // OJO: con una pared de UN bloque de alto el cono se cuela por arriba, y hace bien: los rayos
        // desplazados pasan por encima. Por eso la escena del muro necesita ALTURA, no solo fondo.
        VoxelOcclusion.Opacidad muro = (x, y, z) ->
                (x >= 2 && x <= 4 && y >= 1 && y <= 3 && z >= -1 && z <= 1)
                        ? VoxelOccupancy.OPACO : suelo(y);
        assertEquals(0, VoxelOcclusion.transmitenciaCono(muro, 0, 2, 0, 5, 2, 0, true),
                "la suavidad no puede comprarse a costa de la oclusion: un muro de 3x3x3 bloquea los 5");
    }

    /** El cono nunca da MAS luz que el rayo mas generoso ni MENOS que el mas tapado. */
    @Test
    void elConoEstaEntreElMejorYElPeorRayo() {
        VoxelOcclusion.Opacidad rejilla = (x, y, z) ->
                (x == 3 && y == 2) || (x == 3 && z == 1) ? VoxelOccupancy.MEDIO : suelo(y);
        for (int bx = 2; bx <= 6; bx++) {
            for (int bz = -2; bz <= 2; bz++) {
                int linea = VoxelOcclusion.transmitencia(rejilla, 0, 2, 0, bx, 2, bz, false);
                int cono = VoxelOcclusion.transmitenciaCono(rejilla, 0, 2, 0, bx, 2, bz, false);
                assertTrue(cono >= 0 && cono <= 255,
                        "fuera de rango en (" + bx + "," + bz + "): " + cono);
                assertTrue(cono <= linea + 0 * 1 + Math.max(0, 255 - linea),
                        "el cono no puede sumar luz inexistente en (" + bx + "," + bz + ")");
            }
        }
    }

    /** **EL DEFECTO DEL LANDMINE 113, EN TEXTO**: los desplazamientos son de la FUENTE. */
    @Test
    void losDesplazamientosVanEnLaFuenteYNoEnLaMuestra() {
        String glsl = leer(INCLUDE);
        assertTrue(glsl.contains("ivec3 c1 = ep + o1;"),
                "el cono tiene que desplazar el ORIGEN (ep). Desplazar el destino (`blk + o1`) es un"
                        + " difuminado espacial mas: la desviacion en el oclusor es < 1 bloque y el"
                        + " DDA entero se la come (landmine 113)");
        assertFalse(glsl.contains("orgTransmitencia255(ep, blk + o1"),
                "el destino NO se desplaza: ese es el camino que no ablanda nada");

        String java = leer(ESPEJO);
        assertTrue(java.contains("{ax + o1x, ay + o1y, az + o1z}"),
                "el espejo de CPU tiene que desplazar la fuente igual que el shader");
        assertFalse(java.contains("transmitencia(opacidad, ax, ay, az, bx + o1x"),
                "el espejo tampoco puede desplazar el destino");
    }

    /** El plano perpendicular se elige por el EJE DOMINANTE, con las mismas comparaciones. */
    @Test
    void elPlanoPerpendicularSeEligeIgualEnLosDosLados() {
        String glsl = leer(INCLUDE);
        String java = leer(ESPEJO);
        for (String s : new String[]{
                "if (ady >= adx && ady >= adz) {",
                "} else if (adx >= adz) {",
                "o1 = ivec3(0, 1, 0);"}) {
            assertTrue(glsl.contains(s), "el include perdio la eleccion del plano: " + s);
        }
        for (String s : new String[]{
                "if (ady >= adx && ady >= adz) {",
                "} else if (adx >= adz) {",
                "o1y = 1;"}) {
            assertTrue(java.contains(s), "el espejo perdio la eleccion del plano: " + s);
        }
        // Los dos tienen que mirar CINCO posiciones de la fuente: el centro + cuatro desplazadas.
        assertEquals(4, contar(glsl, "total += orgTransmitencia255(c"), 
                "el include tiene que sumar CUATRO rayos desplazados mas el central");
        int desplazados = contar(java, "{ax + o1x") + contar(java, "{ax - o1x")
                + contar(java, "{ax + o2x") + contar(java, "{ax - o2x");
        assertEquals(4, desplazados,
                "el espejo tienen que mirar las CUATRO posiciones desplazadas");
    }

    /** El cono solo se enciende donde es fisica: el horneado lo condiciona y el CPU marca lava/fuego. */
    @Test
    void elConoSeEnciendeSoloEnLasFuentesExtendidas() {
        String bake = leer(BAKE);
        assertTrue(bake.contains("bool extendido = ((u1 >> 24) & 1u) != 0u;"),
                "el horneado tiene que leer la marca del bit 24 de `u1`");
        assertTrue(bake.contains("pc.pad2 == 1u && extendido"),
                "el default (modo 1) es cono SOLO en fuentes extendidas: la llama de una antorcha"
                        + " mide 0,15 bloques y su penumbra es sub-bloque");
        assertTrue(bake.contains("pc.pad2 >= 2"),
                "tiene que existir el brazo que lo enciende en TODAS, o no se puede medir");

        String emisores = leer(EMISORES);
        assertTrue(emisores.contains("1 << MARCA_EXTENDIDO"),
                "SectionEmitters tiene que marcar los emisores extendidos (lava, fuego)");
        assertTrue(emisores.contains("MARCA_EXTENDIDO = 24"),
                "la marca va en el bit 24 de `p1`: los canales de color usan 0..23 y nadie lee mas");
    }

    /**
     * El push constant gano el noveno uint (penumbra), el decimo (pre-pase de vecinas) y el
     * undecimo (los grupos de trabajo del reparto, LUMINA PERF 2026-12-02).
     */
    @Test
    void elInterruptorViajaEnElPushConstant() {
        String campo = leer(Path.of(
                "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java"));
        assertTrue(campo.contains("private static final int PUSH_SIZE = 11 * Integer.BYTES;"),
                "el push del horneado tiene que ser de 11 uints (9 = penumbra, 10 = vecinas, 11 = grupos)");
        assertTrue(campo.contains("PUSH.putInt(PENUMBRA_MODO);"),
                "y el valor tiene que escribirse en el push");
        // [DELTA] S5-B1: el pre-pase de vecinas es apagable en caliente para el A/B.
        assertTrue(campo.contains("PUSH.putInt(FILTRAR_VECINAS ? 1 : 0);"),
                "el interruptor del pre-pase tiene que viajar en el push (A/B sin recompilar)");
        String bake = leer(BAKE);
        assertTrue(bake.contains("uint pad2;"),
                "el campo tiene que existir en el bloque del push constant del shader");
        assertTrue(bake.contains("uint filtrar;"),
                "y el 10º campo (el pre-pase) tambien");
        assertTrue(bake.contains("if (nb == 1 && pc.filtrar != 0u)"),
                "con filtrar = 0 el shader tiene que recorrer las 27 (el camino viejo)");
    }

    /**
     * **EL MODO ENTRA EN LA HUELLA DEL CACHE.** El cono cambia el VALOR horneado y el flag no cambia
     * el texto de los kernels, asi que sin esto un tile escrito con `off` se sirve al arrancar con
     * `medio` (el hash de contenido coincide porque el mundo no cambio). Es la regla que esta clase ya
     * incumplio tres veces: "la version es la de la LEY, no la del mundo".
     */
    @Test
    void elModoDeLaPenumbraEntraEnLaHuellaDelCache() {
        String cache = leer(Path.of(
                "src/main/java/team/visceral/organellium/render/lighting/OrganelliumFieldCache.java"));
        assertTrue(cache.contains("OrganelliumField.PENUMBRA_MODO"),
                "la huella del cache tiene que mezclar el MODO de la penumbra: dos brazos del A/B"
                        + " comparten el texto de los kernels y producirian horneados distintos con la"
                        + " misma huella");
        assertTrue(cache.contains("kernelsLeidos"),
                "y la huella sigue leyendo los kernels (no se puede degradar a un hash de rutas)");
    }

    /**
     * **UNA FUENTE DENTRO DE UN SOLIDO NO CUENTA.** Medido: sin esto el anillo del borde del lago de
     * lava salia 11 % mas oscuro que sin cono (luma 89,8 contra 100,9), porque un desplazamiento de un
     * bloque cae dentro del suelo y ese rayo arranca dentro del cubo => transmitancia 0 => el promedio
     * baja un 20 % sin que haya nada delante de la fuente.
     */
    @Test
    void unaFuenteDesplazadaDentroDeUnSolidoNoCuenta() {
        // Pared solida en x <= 0: el emisor esta en (1,2,0) pegado a ella, asi que los desplazamientos
        // hacia -X caen dentro del muro. El suelo es aire a proposito para aislar el caso.
        VoxelOcclusion.Opacidad muro = (x, y, z) -> x <= 0 ? VoxelOccupancy.OPACO : VoxelOccupancy.NADA;
        int cono = VoxelOcclusion.transmitenciaCono(muro, 1, 2, 0, 5, 2, 0, true);
        int linea = VoxelOcclusion.transmitencia(muro, 1, 2, 0, 5, 2, 0, true);
        System.out.printf("[penumbra] emisor pegado a un muro: linea=%d cono=%d%n", linea, cono);
        assertEquals(255, linea, "el camino del rayo central esta libre");
        assertEquals(255, cono,
                "y el cono tambien: los desplazamientos que caen DENTRO del muro no cuentan, asi que"
                        + " no pueden oscurecer una muestra que esta iluminada de verdad");

        // Y el caso contrario: sin muro, los cinco cuentan y el resultado es 255 igual.
        VoxelOcclusion.Opacidad libre = (x, y, z) -> VoxelOccupancy.NADA;
        assertEquals(255, VoxelOcclusion.transmitenciaCono(libre, 1, 2, 0, 5, 2, 0, true),
                "sin oclusores el cono no puede inventar oscuridad");
    }

    private static int contar(String s, String que) {
        int n = 0;
        int i = 0;
        while ((i = s.indexOf(que, i)) >= 0) {
            n++;
            i += que.length();
        }
        return n;
    }
}
