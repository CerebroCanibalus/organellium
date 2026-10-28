// [DELTA] (2026-10-28) LUZ/G1 - PUERTA DE PARIDAD del seeding de cielo en GPU (ADR-0022 SS2).
//
// Lo que se afirma:
//  - NIVELES POR CELDA: el DataLayer que devuelve el kernel tiene, celda a celda, el mismo nivel
//    que el camino CPU (`SeedingCpu`, transcripcion literal del mixin). Se compara el buffer
//    ENTERO (mascara incluida, o sea tambien los nibbles viejos que hay que conservar) y ademas
//    celda a celda para que el fallo diga DONDE.
//  - BANDERAS: los 5 booleanos de `increaseSkySourceInDirections` coinciden celda a celda.
//  - DETERMINISMO: dos ejecuciones dan el mismo resultado byte a byte.
//  - LOTE: chunks con distinto numero de secciones en UN despacho (el relleno de nSecMax no
//    puede colar secciones de otro chunk).
//
// Sin GPU el test se SALTA (assumeTrue), igual que el resto de puertas GPU de la casa. (o_-)
package team.visceral.organellium.worldgen.light;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

class LuzSeedingGpuTest {

    /** Mundo de 384 de alto: secciones -4..19 (mismo rango que el overworks del juego). (o_-) */
    private static final int SECCION_BAJA = -4;

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
    }

    /** Escenario de un chunk: 5 tablas de altura + nibbles viejos + rango de secciones. (o_-) */
    private record Caso(int cx, int cz, int seccionAlta, int[] fuentes, byte[] viejo) {

        int nSec() {
            return seccionAlta - SECCION_BAJA;
        }

        LuzSeedingGpu.Entrada entrada() {
            return new LuzSeedingGpu.Entrada(cx, cz, SECCION_BAJA, seccionAlta, fuentes, viejo);
        }
    }

    /**
     * Tabla de alturas sintetica con TODO lo que el kernel tiene que distinguir: valores por
     * debajo del mundo (Integer.MIN_VALUE, el sentinel de `extendSourcesBelowWorld`), valores
     * por encima del techo (nada que escribir), pendientes (fuentes de borde) y vecinos
     * distintos de la columna propia (los 4 wraps de chunk). (mu_mu)
     */
    private static int[] tabla(int semilla, int desplazamiento) {
        int[] t = new int[256];
        for (int i = 0; i < 256; i++) {
            int v = ((i * 37 + semilla * 101) % 400) - 80 + desplazamiento;
            if ((i + semilla) % 17 == 0) {
                v = Integer.MIN_VALUE; // columna sin fuentes: relleno total (o_-)
            } else if ((i + semilla) % 23 == 0) {
                v = 400; // por encima del mundo: esa columna no escribe nada (o_-)
            }
            t[i] = v;
        }
        return t;
    }

    private static Caso caso(int cx, int cz, int semilla, int seccionAlta) {
        int[] fuentes = new int[SeedingCpu.FUENTES_POR_CHUNK];
        // self, z-, z+, x-, x+ con desplazamientos distintos: los 4 vecinos tienen que MORDER. (o_-)
        System.arraycopy(tabla(semilla, 0), 0, fuentes, 0, 256);
        System.arraycopy(tabla(semilla + 1, -6), 0, fuentes, 256, 256);
        System.arraycopy(tabla(semilla + 2, 9), 0, fuentes, 512, 256);
        System.arraycopy(tabla(semilla + 3, -13), 0, fuentes, 768, 256);
        System.arraycopy(tabla(semilla + 4, 4), 0, fuentes, 1024, 256);
        int nSec = seccionAlta - SECCION_BAJA;
        byte[] viejo = new byte[nSec * SeedingCpu.BYTES_SECCION];
        // Nibbles viejos con basura determinista: el kernel TIENE que conservarlos bajo `src`. (o_-)
        for (int i = 0; i < viejo.length; i++) {
            viejo[i] = (byte) ((i * 31 + semilla * 7) & 0xFF);
        }
        return new Caso(cx, cz, seccionAlta, fuentes, viejo);
    }

    /** Concatena lo que el host devuelve a un DL por seccion (lo no escrito = nibble viejo). (mu_mu) */
    private static byte[] dlAplicado(Caso caso, LuzSeedingGpu.Resultado res) {
        int nSec = caso.nSec();
        byte[] todo = new byte[nSec * SeedingCpu.BYTES_SECCION];
        System.arraycopy(caso.viejo(), 0, todo, 0, todo.length);
        byte[] uno = new byte[SeedingCpu.BYTES_SECCION];
        for (int s = 0; s < nSec; s++) {
            if (!res.escribe(s)) {
                continue;
            }
            res.copiarSeccion(s, uno);
            System.arraycopy(uno, 0, todo, s * SeedingCpu.BYTES_SECCION, SeedingCpu.BYTES_SECCION);
        }
        return todo;
    }

    private static void comparar(Caso caso, LuzSeedingGpu.Resultado res) {
        String id = " chunk (" + caso.cx() + "," + caso.cz() + ") alta=" + caso.seccionAlta();
        int nSec = caso.nSec();
        SeedingCpu.Salida cpu = SeedingCpu.sembrar(caso.fuentes(), SECCION_BAJA, caso.seccionAlta(),
                caso.viejo());
        assertNotNull(cpu, "el oraculo no acepto el caso");

        // (1) mascara nibble a nibble: el buffer entero (15s y conservacion de lo viejo). (^o^)
        assertArrayEquals(cpu.dl(), dlAplicado(caso, res),
                "DL del kernel != DL del camino CPU" + id);

        // (2) el gate pedido: NIVELES POR CELDA, con el fallo localizado. (o_-)
        int distintos = 0;
        for (int s = 0; s < nSec; s++) {
            for (int rz = 0; rz < 16; rz++) {
                for (int rx = 0; rx < 16; rx++) {
                    for (int relY = 0; relY < 16; relY++) {
                        int esperado = cpu.nivel(s, relY, rz, rx);
                        int obtenido = res.nivel(s, relY, rz, rx);
                        if (esperado != obtenido) {
                            distintos++;
                            assertEquals(esperado, obtenido, "nivel distinto" + id + " seccion " + s
                                    + " celda (" + rx + "," + relY + "," + rz + ")");
                        }
                    }
                }
            }
        }
        assertEquals(0, distintos, "niveles distintos contra el oraculo");

        // (3) banderas de enqueue: mismos 5 booleanos en la misma celda. (mu_mu)
        for (int s = 0; s < nSec; s++) {
            for (int rz = 0; rz < 16; rz++) {
                for (int rx = 0; rx < 16; rx++) {
                    for (int relY = 0; relY < 16; relY++) {
                        assertEquals(cpu.bandera(s, relY, rz, rx), res.bandera(s, relY, rz, rx),
                                "bandera distinta" + id + " seccion " + s + " celda ("
                                        + rx + "," + relY + "," + rz + ")");
                    }
                }
            }
        }

        // (4) coherencia de los atajos: sin `escribe` el DL no puede haber cambiado. (o_-)
        byte[] aplicado = dlAplicado(caso, res);
        for (int s = 0; s < nSec; s++) {
            if (!res.escribe(s)) {
                assertArrayEquals(
                        Arrays.copyOfRange(caso.viejo(), s * SeedingCpu.BYTES_SECCION,
                                (s + 1) * SeedingCpu.BYTES_SECCION),
                        Arrays.copyOfRange(aplicado, s * SeedingCpu.BYTES_SECCION,
                                (s + 1) * SeedingCpu.BYTES_SECCION),
                        "la seccion " + s + " no escribe pero el DL cambio" + id);
            }
        }
    }

    @Test
    void nivelesYBanderasIgualesAlCaminoCpu() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay kernel");
        // Mundo entero (topSection 20) y ventana corta (topSection 8: la mitad de arriba no
        // escribe nada, que es el caso de las secciones de cielo por encima de la superficie). (o_-)
        Caso[] casos = {
            caso(0, 0, 1, 20),
            caso(-7, 13, 2, 8),
            caso(31, -45, 3, 20),
        };
        for (Caso c : casos) {
            LuzSeedingGpu.Resultado res = LuzSeedingGpu.sembrar(c.entrada());
            assertNotNull(res, "el host devolvio null (build/buffers): " + LuzSeedingGpu.resumen());
            comparar(c, res);
        }
        System.out.println("[luz seeding gpu] paridad OK (" + casos.length + " chunks): "
                + LuzSeedingGpu.resumen());
    }

    @Test
    void unLoteDeVariosChunksNoMezclaSecciones() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay kernel");
        // nSecMax lo fija el mayor: los chunks cortos tienen que dejar su hueco SIN tocar. (o_O)
        Caso[] lote = {caso(4, 4, 5, 20), caso(5, 4, 6, 10), caso(4, 5, 7, 14)};
        LuzSeedingGpu.Entrada[] entradas = new LuzSeedingGpu.Entrada[lote.length];
        for (int i = 0; i < lote.length; i++) {
            entradas[i] = lote[i].entrada();
        }
        LuzSeedingGpu.Resultado[] salida = LuzSeedingGpu.sembrar(entradas);
        assertNotNull(salida, "el host devolvio null para el lote: " + LuzSeedingGpu.resumen());
        assertEquals(lote.length, salida.length, "un resultado por chunk");
        for (int i = 0; i < lote.length; i++) {
            assertNotNull(salida[i], "resultado nulo en el chunk " + i);
            comparar(lote[i], salida[i]);
        }
    }

    @Test
    void dosEjecucionesDanLoMismo() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay kernel");
        Caso c = caso(9, -9, 11, 20);
        LuzSeedingGpu.Resultado a = LuzSeedingGpu.sembrar(c.entrada());
        assertNotNull(a, "primera pasada null: " + LuzSeedingGpu.resumen());
        byte[] dlA = dlAplicado(c, a);
        int nSec = c.nSec();
        int[] banA = new int[nSec * SeedingCpu.BYTES_BANDERAS_SECCION];
        for (int s = 0; s < nSec; s++) {
            for (int rz = 0; rz < 16; rz++) {
                for (int rx = 0; rx < 16; rx++) {
                    for (int relY = 0; relY < 16; relY++) {
                        banA[s * SeedingCpu.BYTES_BANDERAS_SECCION + (relY << 8) + (rz << 4) + rx] =
                                a.bandera(s, relY, rz, rx);
                    }
                }
            }
        }

        LuzSeedingGpu.Resultado b = LuzSeedingGpu.sembrar(c.entrada());
        assertNotNull(b, "segunda pasada null: " + LuzSeedingGpu.resumen());
        assertArrayEquals(dlA, dlAplicado(c, b), "el kernel no es determinista (DL)");
        for (int s = 0; s < nSec; s++) {
            for (int rz = 0; rz < 16; rz++) {
                for (int rx = 0; rx < 16; rx++) {
                    for (int relY = 0; relY < 16; relY++) {
                        assertEquals(banA[s * SeedingCpu.BYTES_BANDERAS_SECCION + (relY << 8) + (rz << 4) + rx],
                                b.bandera(s, relY, rz, rx),
                                "el kernel no es determinista (banderas)");
                    }
                }
            }
        }
    }

    @Test
    void lasBanderasDanElMismoEntryQueVanilla() {
        // No necesita GPU: fija el ORDEN de los 5 bits contra la API de vanilla para las 32
        // combinaciones. Es el unico sitio donde un bit cambiado de sitio se puede colar sin que
        // el gate de paridad lo vea (kernel y oraculo comparten codificacion). (o_O)
        for (int mask = 0; mask < 32; mask++) {
            boolean down = (mask & 1) != 0;
            boolean north = (mask & 2) != 0;
            boolean south = (mask & 4) != 0;
            boolean west = (mask & 8) != 0;
            boolean east = (mask & 16) != 0;
            long esperado = net.minecraft.world.level.lighting.LightEngine.QueueEntry
                    .increaseSkySourceInDirections(down, north, south, west, east);
            assertEquals(esperado, LuzSeedingGpu.entrada(mask),
                    "el mapeo de banderas cambio para la mascara " + mask);
        }
    }

    @Test
    void elHostRechazaEntradasQueNoCuadran() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay kernel");
        // Un caso BUENO devuelve resultado: asi el null de abajo no puede ser "la GPU no estaba". (o_-)
        Caso bueno = caso(0, 0, 1, 20);
        assertNotNull(LuzSeedingGpu.sembrar(bueno.entrada()), "el caso bueno debe pasar");
        // Contrato: el DL viejo tiene que medir nSec * 2048. Si no cuadra, a CPU (jamas a medias). (x_x)
        LuzSeedingGpu.Entrada mala = new LuzSeedingGpu.Entrada(0, 0, SECCION_BAJA, 20,
                bueno.fuentes(), new byte[17]);
        assertNull(LuzSeedingGpu.sembrar(mala), "un DL de tamano erroneo debe caer a CPU");
        // Y un rango de secciones imposible tampoco pasa. (o_-)
        LuzSeedingGpu.Entrada vacia = new LuzSeedingGpu.Entrada(0, 0, 5, 5, bueno.fuentes(),
                new byte[0]);
        assertNull(LuzSeedingGpu.sembrar(vacia), "un rango de secciones vacio debe caer a CPU");
    }
}
