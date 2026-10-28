// [DELTA] (2026-10-28) CARVERS/G2 - PUERTA DE LA CELDA: 16 chunks por despacho sin cambiar la
// geometria de ningun chunk.
//
// Lo que se afirma aqui, y por que es LA prueba que importa:
//  1. Agrupar N chunks en UNA celda NO cambia la mascara de ninguno: el producto de la celda,
//     leido por `Mascara.de(cx,cz)`, es IDENTICO al de una celda de lado 1 en ese mismo chunk.
//     Eso cubre de una vez (a) el direccionamiento `dx*lado+dz` (landmine 21: un signo o un orden
//     mal transpone el mundo), (b) el REMAPEO de los indices de tunel de canon al concatenar las
//     tablas de anchuras, y (c) que el RNG se re-siembra por (vecino, carver) y no por recorrido.
//  2. Configs incompatibles (distinto `replaceable`) NO producen media celda: devuelven null.
//  3. El cache sirve los N chunks de la celda despues de un solo fallo, sin bloquear a nadie.
//
// NO se prueba aqui el kernel (eso es `CarveGpuTest`): con el device ausente `construir` cae al
// oraculo de CPU, que es la referencia, y el test corre en cualquier maquina. (o_O)
package team.visceral.organellium.worldgen.carver;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.util.valueproviders.ConstantFloat;
import net.minecraft.util.valueproviders.UniformFloat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.carver.CanyonCarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CanyonWorldCarver;
import net.minecraft.world.level.levelgen.carver.CarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CarverDebugSettings;
import net.minecraft.world.level.levelgen.carver.CaveCarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CaveWorldCarver;
import net.minecraft.world.level.levelgen.carver.ConfiguredWorldCarver;
import net.minecraft.world.level.levelgen.heightproviders.ConstantHeight;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;

class CarveCeldaTest {

    private static final int MIN_Y = -64;
    private static final int DEPTH = 384;
    private static final long SEMILLA = 20261028L;

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
    }

    @AfterEach
    void limpiar() {
        System.clearProperty(CarveCelda.FLAG);
        CarveCelda.reiniciarParaTest();
    }

    @BeforeEach
    void preparar() {
        CarveCelda.reiniciarParaTest();
    }

    /** Cuevas con proveedores CONSTANTES: la geometria se ejercita sin ChunkGenerator. (o_-) */
    private static CaveCarverConfiguration cuevas() {
        return new CaveCarverConfiguration(
                1.0F,
                ConstantHeight.of(VerticalAnchor.absolute(32)),
                ConstantFloat.of(0.1F),
                VerticalAnchor.aboveBottom(8),
                HolderSet.direct(Blocks.STONE.builtInRegistryHolder()),
                ConstantFloat.of(1.0F),
                ConstantFloat.of(1.0F),
                ConstantFloat.of(0.0F));
    }

    /** Canones: `distanceFactor` corto para que la caminata no se eternice. (mu_mu) */
    private static CanyonCarverConfiguration canones() {
        CanyonCarverConfiguration.CanyonShapeConfiguration forma =
                new CanyonCarverConfiguration.CanyonShapeConfiguration(
                        ConstantFloat.of(0.5F), UniformFloat.of(0.5F, 1.5F), 1,
                        ConstantFloat.of(1.0F), 0.5F, 1.0F);
        return new CanyonCarverConfiguration(1.0F,
                ConstantHeight.of(VerticalAnchor.absolute(32)), ConstantFloat.of(0.1F),
                VerticalAnchor.aboveBottom(8), CarverDebugSettings.DEFAULT,
                HolderSet.direct(Blocks.STONE.builtInRegistryHolder()), ConstantFloat.of(0.0F),
                forma);
    }

    /** Una fuente que devuelve SIEMPRE los mismos carvers (lo que hace el llano en el bioma). */
    private static CarveCelda.FuenteCarvers fuente(CarverConfiguration... configs) {
        List<Holder<ConfiguredWorldCarver<?>>> lista = new java.util.ArrayList<>();
        for (CarverConfiguration cfg : configs) {
            if (cfg instanceof CaveCarverConfiguration cc) {
                ConfiguredWorldCarver<?> c = new ConfiguredWorldCarver<>(new CaveWorldCarver(
                        CaveCarverConfiguration.CODEC), cc);
                lista.add(Holder.direct(c));
            } else if (cfg instanceof CanyonCarverConfiguration cc) {
                ConfiguredWorldCarver<?> c = new ConfiguredWorldCarver<>(new CanyonWorldCarver(
                        CanyonCarverConfiguration.CODEC), cc);
                lista.add(Holder.direct(c));
            } else {
                throw new IllegalArgumentException("config sin carver: " + cfg);
            }
        }
        return pos -> lista;
    }

    /**
     * Peticion de una celda. `alturas` va a null A PROPOSITO: las configs de este test usan
     * `ConstantHeight` con ancla absoluta, cuyo `resolveY` NO toca el contexto. (x_x)
     */
    private static CarveCelda.Peticion peticion(CarveCelda.FuenteCarvers fuente, int celdaX,
                                                int celdaZ, int lado) {
        return new CarveCelda.Peticion(SEMILLA, celdaX, celdaZ, lado, MIN_Y, DEPTH,
                GenerationStep.Carving.AIR, fuente, null);
    }

    @Test
    void laCeldaNoCambiaLaGeometriaDeNingunChunk() {
        CarveCelda.FuenteCarvers fuente = fuente(cuevas(), canones());
        int lado = 2;
        // Celda en coordenadas NEGATIVAS: el direccionamiento tiene que aguantar el signo. (o_-)
        int celdaX = -1;
        int celdaZ = 0;
        CarveCelda.Mascara celda = CarveCelda.construir(peticion(fuente, celdaX, celdaZ, lado));
        assertNotNull(celda, "la celda no se pudo construir");

        long total = 0;
        for (int dx = 0; dx < lado; dx++) {
            for (int dz = 0; dz < lado; dz++) {
                int cx = celdaX * lado + dx;
                int cz = celdaZ * lado + dz;
                CarveCelda.Mascara sola = CarveCelda.construir(peticion(fuente, cx, cz, 1));
                assertNotNull(sola, "el chunk (" + cx + "," + cz + ") solo no se pudo construir");
                long[] esperado = sola.de(cx, cz);
                long[] obtenido = celda.de(cx, cz);
                assertArrayEquals(esperado, obtenido,
                        "la celda cambia la mascara del chunk (" + cx + "," + cz + ")");
                total += obtenido.length;
            }
        }
        assertTrue(total > 0L, "la celda no produjo ni una posicion: el test no probaria nada");
    }

    @Test
    void dosCarversEnLaMismaFuenteNoMezclanSusTuneles() {
        // Solo canones: CADA chunk de la celda aporta su propia tabla de anchuras, y el kernel
        // indexa por el offset acumulado. Si el remapeo falta, los chunks 2..N salen distintos.
        CarveCelda.FuenteCarvers fuente = fuente(canones());
        CarveCelda.Mascara celda = CarveCelda.construir(peticion(fuente, 0, 0, 2));
        assertNotNull(celda, "la celda de canones no se pudo construir");
        int conGeometria = 0;
        for (int cx = 0; cx < 2; cx++) {
            for (int cz = 0; cz < 2; cz++) {
                long[] esperado = CarveCelda.construir(peticion(fuente, cx, cz, 1)).de(cx, cz);
                assertArrayEquals(esperado, celda.de(cx, cz),
                        "canones: el chunk (" + cx + "," + cz + ") difiere del camino de lado 1");
                if (esperado.length > 0) {
                    conGeometria++;
                }
            }
        }
        assertTrue(conGeometria >= 3, "solo " + conGeometria + " chunks con geometria: el test "
                + "no llega a ejercitar el remapeo de tuneles");
    }

    @Test
    void configsIncompatiblesDevuelvenNull() {
        CaveCarverConfiguration otro = new CaveCarverConfiguration(
                1.0F,
                ConstantHeight.of(VerticalAnchor.absolute(32)),
                ConstantFloat.of(0.1F),
                VerticalAnchor.aboveBottom(8),
                HolderSet.direct(Blocks.DIRT.builtInRegistryHolder()),
                ConstantFloat.of(1.0F),
                ConstantFloat.of(1.0F),
                ConstantFloat.of(0.0F));
        // La fuente cambia de `replaceable` segun el signo de la coordenada: la celda lo detecta y
        // se declara no construible en vez de devolver media mascara. (mu_mu)
        CarveCelda.FuenteCarvers fuente = pos -> {
            CaveCarverConfiguration cfg = pos.x < 0 ? otro : cuevas();
            ConfiguredWorldCarver<?> c = new ConfiguredWorldCarver<CaveCarverConfiguration>(
                    new CaveWorldCarver(CaveCarverConfiguration.CODEC), cfg);
            return List.of(Holder.direct(c));
        };
        assertNull(CarveCelda.construir(peticion(fuente, -1, -1, 2)),
                "dos `replaceable` distintos tienen que anular la celda");
        assertTrue(CarveCelda.INCOMPATIBLES.get() > 0L, "no se conto la incompatibilidad");
    }

    @Test
    void elCacheSirveTodaLaCeldaTrasUnSoloFallo() throws Exception {
        System.setProperty(CarveCelda.FLAG, "true");
        CarveCelda.FuenteCarvers fuente = fuente(cuevas());
        int lado = 2;
        CarveCelda.Peticion p = peticion(fuente, 3, -3, lado);
        // Primer chunk: fallo (y dispara la produccion). No bloquea. (o_-)
        assertNull(CarveCelda.servir(p, 3 * lado, -3 * lado), "el primer chunk no puede acertar");

        CarveCelda.Mascara m = null;
        long limite = System.nanoTime() + 60_000_000_000L;
        while (System.nanoTime() < limite) {
            m = CarveCelda.servir(p, 3 * lado, -3 * lado);
            if (m != null) {
                break;
            }
            Thread.sleep(5L);
        }
        assertNotNull(m, "la celda no se publico en 60 s: " + CarveCelda.resumen());

        // Los N chunks de la celda, por el mismo cache y sin volver a producir. (^o^)
        for (int dx = 0; dx < lado; dx++) {
            for (int dz = 0; dz < lado; dz++) {
                int cx = 3 * lado + dx;
                int cz = -3 * lado + dz;
                CarveCelda.Mascara suya = CarveCelda.servir(p, cx, cz);
                assertNotNull(suya, "el chunk (" + cx + "," + cz + ") no esta en el cache");
                assertArrayEquals(m.de(cx, cz), suya.de(cx, cz),
                        "el cache devuelve otra mascara para (" + cx + "," + cz + ")");
            }
        }
        assertEquals(1L, CarveCelda.CELDAS.get(), "se produjo la celda mas de una vez");
        assertEquals((long) (lado * lado), CarveCelda.CHUNKS.get(), "chunks contados != lado^2");
        assertEquals(0L, CarveCelda.CHUNKS_GPU.get(), "sin device no puede haber chunks despachados");
        assertEquals(0L, CarveCelda.LOTES.get(), "sin device no hay despachos que contar");
        assertTrue(CarveCelda.POR_CPU.get() >= 1L, "sin device la celda tiene que salir por el "
                + "oraculo de CPU: " + CarveCelda.resumen());
    }
}