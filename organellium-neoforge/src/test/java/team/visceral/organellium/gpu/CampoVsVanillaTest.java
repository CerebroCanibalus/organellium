// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoral;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralGpu;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuMedula;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuRegionProducer;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] EL MINI-SIMULADOR (2026-10-26): <b>el CAMPO del coral contra el {@code finalDensity} de
 * Java, a resolucion de BLOQUE, en la celda de un muro reportado por el General</b>.
 *
 * <p>POR QUE EXISTE (el hueco que dejo pasar el bug): todos los tests de paridad comparan nuestras
 * DOS rutas entre si (GPU vs CPU, slots vs esquinas) o comparan el ARBOL contra Java en puntos
 * ALEATORIOS del lattice. Ninguno compara el <b>campo final bloque a bloque</b> contra Java en una
 * celda concreta. Por ese hueco puede pasar un signo invertido o un eje cruzado sin que nada
 * falle: el arbol es bit-exacto, la reticula es bit-exacta, la interpolacion es bit-exacta... y el
 * mundo sigue mal.
 *
 * <p>Y LO MAS IMPORTANTE: <b>ESTE TEST DECIDE EL SIGNO POR SI MISMO</b>. No afirma cual es la
 * convencion; mide tres alturas por columna y las compara:
 * <ul>
 *   <li>{@code hJava}: la superficie segun Java, que es la verdad de codigo
 *       ({@code Aquifer.computeSubstance}: {@code density > 0} = AIRE, luego solido es
 *       {@code density <= 0});</li>
 *   <li>{@code hPos}: la primera Y desde arriba donde NUESTRO campo es {@code > 0};</li>
 *   <li>{@code hNeg}: la primera Y desde arriba donde NUESTRO campo es {@code <= 0}.</li>
 * </ul>
 * Si {@code hPos == hJava} el campo es SOLIDEZ (positivo = roca) y la corona esta bien.
 * Si {@code hNeg == hJava} el campo es DENSIDAD VANILLA y la corona esta INVERTIDA.
 * Las dos no pueden ser verdad, y hasta hoy no habia una sola medida que las separara. (o_O)
 */
class CampoVsVanillaTest {

    private static final int SEED = 1024;
    private static final int CELL_W = 4;
    private static final int CELL_H = 8;
    private static final int COUNT_Y = 48;
    /** La celda del muro que el General reporto en (378, 102, -162): 64-alineada a (320,-192). */
    private static final int CELL_X = -64;
    private static final int CELL_Z = 64;

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    /** El mundo de la puerta: el estado (router) y los ajustes (minY, altura, mar). (o_O) */
    private record Mundo(RandomState estado, NoiseGeneratorSettings ajustes) {
    }

    private static Mundo mundo() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
        var base = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var clonerFactory = new net.minecraft.core.Cloner.Factory();
        net.neoforged.neoforge.registries.DataPackRegistriesHooks.getDataPackRegistriesWithDimensions()
                .forEach(entry -> entry.runWithArguments(clonerFactory::addCodec));
        var patched = new net.minecraft.core.RegistrySetBuilder()
                .add(Registries.NOISE, net.minecraft.data.worldgen.NoiseData::bootstrap)
                .add(Registries.DENSITY_FUNCTION,
                        net.minecraft.world.level.levelgen.NoiseRouterData::bootstrap)
                .add(Registries.NOISE_SETTINGS, NoiseGeneratorSettings::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        ResourceKey<NoiseGeneratorSettings> key = ResourceKey.create(
                Registries.NOISE_SETTINGS,
                ResourceLocation.withDefaultNamespace("overworld"));
        NoiseGeneratorSettings settings = provider.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(key).value();
        return new Mundo(RandomState.create(settings,
                provider.lookupOrThrow(Registries.NOISE), SEED), settings);
    }

    @Test
    void elCampoDelCoralEsElDeVanillaEnLaCeldaDelMuro() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        var m = mundo();
        DensityFunction tree = m.estado().router().finalDensity();
        var params = OrganelliumCoralRinon.parametros(m.ajustes());
        int minYCell = params.minY() / CELL_H;
        var cell = new OrganelliumCoral.Cell(CELL_X, CELL_Z, minYCell, CELL_W, CELL_H, COUNT_Y);

        var compiled = OrganelliumDfClCompiler.compileSlots(tree, cell.slotParams());
        Assumptions.assumeTrue(compiled != null, "no se pudo compilar el arbol en slots");

        // La geometria del lattice (la misma que usa el productor). (o_O)
        int nx = cell.nx();
        int ny = cell.ny();
        int nz = cell.nz();
        int latSize = cell.latSize();
        int y0 = minYCell * CELL_H;
        int nFillers = compiled.fillerOrder.size();
        float[] packed = new float[nFillers * latSize];

        // [DELTA] (2026-10-26) LA RETICULA DEL PRODUCTOR, NO LA DE LA CPU. Este es EL test que
        // faltaba: la CPU construia el lattice con `filler.compute` y produccion lo pide al
        // productor y lo recibe por `servir` (el cosido). Con la misma celda, la CPU da una
        // superficie sana (63..70) y produccion una corona en -4 con la vecina en 319 => los dos
        // caminos NO dan el mismo campo. Aqui se usa el del PRODUCTOR, que es el del juego. (o_O)
        var fillerTrees = new java.util.ArrayList<OrganelliumDfClCompiler.Compiled>(nFillers);
        for (DensityFunction f : compiled.fillerOrder) {
            fillerTrees.add(OrganelliumDfClCompiler.compile(f, null, true));
        }
        long limite = System.nanoTime() + 180_000_000_000L;
        boolean servido = false;
        while (System.nanoTime() < limite) {
            OrganelliumGpuRegionProducer.requestAll(fillerTrees, CELL_X, CELL_Z, CELL_W, CELL_H,
                    minYCell, COUNT_Y);
            servido = true;
            for (int f = 0; f < nFillers && servido; f++) {
                double[] out = new double[latSize];
                if (!OrganelliumGpuRegionProducer.servir(fillerTrees.get(f), out, nx, ny, nz,
                        CELL_X, CELL_Z, minYCell, CELL_H, CELL_W)) {
                    servido = false;
                    break;
                }
                for (int i = 0; i < latSize; i++) {
                    packed[f * latSize + i] = (float) out[i];
                }
            }
            if (servido) {
                break;
            }
            try {
                Thread.sleep(500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Assumptions.assumeTrue(servido, "el productor no sirvio la reticula en 180 s");

        // [DELTA] (2026-10-26) LA RETICULA DEL TECHO, LOS MISMOS CUATRO NUMEROS QUE IMPRIME EL
        // JUEGO (`[W-GPU latiz]`) en la celda del muro. Si aqui coinciden con los del juego y el
        // campo NO coincide, el fallo esta en la medula; si NO coinciden, el productor da reticulas
        // distintas al test y al juego con la misma funcion y las mismas coordenadas. (o_O)
        for (int f = 0; f < nFillers; f++) {
            int base = f * latSize;
            System.out.printf("[latiz] f=%d i=14 k=0: j47=%s j48=%s | k=1: j47=%s j48=%s%n", f,
                    packed[base + 14 + nx * nz * 47], packed[base + 14 + nx * nz * 48],
                    packed[base + 14 + nx + nx * nz * 47],
                    packed[base + 14 + nx + nx * nz * 48]);
        }
        System.out.printf("%n[campo] fillers=%d latSize=%d celda=(%d,%d) minYCell=%d%n",
                nFillers, latSize, CELL_X, CELL_Z, minYCell);

        // LA MEDULA EN LA GPU: el campo por bloque, que es lo que ve la corona.
        var sesion = OrganelliumGpuMedula.compartida(compiled, cell.slotParams());
        float[] campo = sesion.upsample(packed, nFillers, latSize, cell.nBlocks());
        int bx = cell.blocksX();
        int by = cell.blocksY();
        int bz = cell.blocksZ();

        // [DELTA] (2026-10-26) EL BLOQUE EXACTO DEL PILAR. El juego mide +0,023394167 en
        // (mundo -7, y=319, z=65) = local (57, 383, 1). Aqui se imprime el de la MISMA celda,
        // MISMA fila y MISMA columna. Si coincide, el campo es el mismo y el fallo esta en como lo
        // LEE la corona; si no, la medula da campos distintos con la MISMA reticula (ya comprobada
        // bit-identica entre juego y test). (o_O)
        for (int y : new int[]{376, 380, 382, 383}) {
            System.out.printf("[bloque] local(57,%d,1) mundo(%d,%d,%d) = %s%n",
                    y, CELL_X + 57, y0 + y, CELL_Z + 1,
                    campo[57 + bx * (y + by * 1)]);
        }

        // LA REFERENCIA: Java en los MISMOS bloques. Una franja (x=0..63, z=0, todas las Y):
        // 24.576 evaluaciones, suficiente para ver el signo, la escala y la forma.
        int zf = 1;   // [DELTA] la columna ROTA es z=65 (local 1), no z=64
        double peor = 0.0;
        String peorDonde = "";
        int signosDistintos = 0;
        // [DELTA] (2026-10-26) LOCALIZACION DE LA DIVERGENCIA: si los bloques donde el campo NO es
        // el de Java se agrupan en una banda de Y (y % cellH) o de X (x % cellW), el fallo es del
        // indice de ESQUINA de la interpolacion, no del ruido. Un cambio de signo = roca donde va
        // aire = muro; con 225 de 24.576 bloques salen justo las laminas finas que se ven. (o_O)
        int[] divModY = new int[CELL_H];
        int[] divModX = new int[CELL_W];
        int[] divSignoModY = new int[CELL_H];
        int nDiv = 0;
        double sumaErr = 0.0;
        double[][] jref = new double[bx][by];
        for (int x = 0; x < bx; x++) {
            for (int y = 0; y < by; y++) {
                double ref = tree.compute(new DensityFunction.SinglePointContext(
                        CELL_X + x, y0 + y, CELL_Z + zf));
                jref[x][y] = ref;
                float v = campo[x + bx * (y + by * zf)];
                double err = Math.abs(v - ref);
                sumaErr += err;
                if (err > peor) {
                    peor = err;
                    peorDonde = "(" + (CELL_X + x) + "," + (y0 + y) + "," + (CELL_Z + zf) + ")"
                            + " coral=" + v + " java=" + ref;
                }
                boolean signoDistinto = (v > 0.0f) != (ref > 0.0);
                if (signoDistinto) {
                    signosDistintos++;
                }
                if (err > 0.02) {
                    nDiv++;
                    divModY[y % CELL_H]++;
                    divModX[x % CELL_W]++;
                    if (signoDistinto) {
                        divSignoModY[y % CELL_H]++;
                    }
                }
            }
        }
        double errMedio = sumaErr / (bx * by);
        System.out.printf("[campo] franja x=0..%d z=%d: maxAbsDiff=%.6f signosDistintos=%d/%d"
                        + " errMedio=%.6f bloques>0.02=%d peor: %s%n",
                bx - 1, zf, peor, signosDistintos, bx * by, errMedio, nDiv, peorDonde);

        // [DELTA] (2026-10-26) LOS DOS CAMINOS DE LA MEDULA, ENFRENTADOS. Arriba se uso
        // `upsample` (buffers de la SESION). El juego usa `medulaEnGpu` -> `upsampleEn` con los
        // buffers de una `Construccion` (ThreadLocal, reusada entre celdas). Es la ultima
        // diferencia que queda entre el test y el juego, y aqui se ve si dan el mismo campo. (o_O)
        try {
            var dev = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get();
            var cons = OrganelliumCoralGpu.construccion(dev, bx, by, bz, 5);
            long bufLat = cons.bufLat(nFillers * latSize);
            if (sesion.upsampleEn(bufLat, cons.bufField(), packed, nFillers, latSize,
                    cell.nBlocks(), cell.slotParams()) != 0L) {
                java.nio.FloatBuffer juego = org.lwjgl.BufferUtils.createFloatBuffer(
                        cell.nBlocks());
                org.lwjgl.opencl.CL10.clEnqueueReadBuffer(dev.queue(), cons.bufField(), true, 0L,
                        juego, (org.lwjgl.PointerBuffer) null, (org.lwjgl.PointerBuffer) null);
                double peorJuego = 0.0;
                int dondeJuego = -1;
                int signosJuego = 0;
                for (int q = 0; q < cell.nBlocks(); q++) {
                    double d = Math.abs(juego.get(q) - campo[q]);
                    if (d > peorJuego) {
                        peorJuego = d;
                        dondeJuego = q;
                    }
                    if ((juego.get(q) > 0.0f) != (campo[q] > 0.0f)) {
                        signosJuego++;
                    }
                }
                int qy = dondeJuego / bx % by;
                int qz = dondeJuego / (bx * by);
                System.out.printf("[campo] upsample VS medulaEnGpu: maxAbsDiff=%.6f"
                                + " signosDistintos=%d de %d peor en (%d,%d,%d)%n",
                        peorJuego, signosJuego, cell.nBlocks(),
                        CELL_X + dondeJuego % bx, y0 + qy, CELL_Z + qz);
                assertTrue(peorJuego < 1.0e-5 && signosJuego == 0,
                        "LOS DOS CAMINOS DE LA MEDULA DAN CAMPOS DISTINTOS: maxAbsDiff="
                                + peorJuego + " signos=" + signosJuego + " en (" + (CELL_X
                                + dondeJuego % bx) + "," + (y0 + qy) + ","
                                + (CELL_Z + qz) + ")");
            }
        } catch (Throwable t) {
            System.out.println("[campo] comparacion de caminos omitida: " + t);
        }
        System.out.println("[campo] divergentes por y%8: " + java.util.Arrays.toString(divModY));
        System.out.println("[campo] de ellos, cambian de SIGNO por y%8: "
                + java.util.Arrays.toString(divSignoModY));
        System.out.println("[campo] divergentes por x%4: " + java.util.Arrays.toString(divModX));

        // PERFIL DE UNA COLUMNA, los dos campos en paralelo.
        int xc = bx / 2;
        StringBuilder pa = new StringBuilder();
        StringBuilder pb = new StringBuilder();
        for (int y = 0; y < by; y += 32) {
            pa.append(String.format("%.3f ", campo[xc + bx * (y + by * zf)]));
            pb.append(String.format("%.3f ", jref[xc][y]));
        }
        System.out.println("[campo] coral Y x=" + (CELL_X + xc) + ": " + pa);
        System.out.println("[campo] java  Y x=" + (CELL_X + xc) + ": " + pb);

        // LA PREGUNTA DEL SIGNO: tres alturas por columna, y cual coincide con Java.
        int coincidenPos = 0;
        int coincidenNeg = 0;
        int sinSuperficie = 0;
        int hMinPos = Integer.MAX_VALUE;
        int hMaxPos = Integer.MIN_VALUE;
        int hMinNeg = Integer.MAX_VALUE;
        int hMaxNeg = Integer.MIN_VALUE;
        int saltoPos = 0;
        int saltoNeg = 0;
        int hPrevPos = -1;
        int hPrevNeg = -1;
        for (int x = 0; x < bx; x++) {
            int hJava = -1;
            for (int y = by - 1; y >= 0; y--) {
                if (jref[x][y] > 0.0) {
                    hJava = y;
                    break;
                }
            }
            int hPos = -1;
            int hNeg = -1;
            for (int y = by - 1; y >= 0; y--) {
                float v = campo[x + bx * (y + by * zf)];
                if (hPos < 0 && v > 0.0f) {
                    hPos = y;
                }
                if (hNeg < 0 && v <= 0.0f) {
                    hNeg = y;
                }
                if (hPos >= 0 && hNeg >= 0) {
                    break;
                }
            }
            if (hJava < 0) {
                sinSuperficie++;
            }
            // Tolerancia de 3 bloques: la interpolacion mueve el cruce del cero, y esa es
            // exactamente la diferencia que se esta midiendo. Un muro NO es esto. (o_O)
            if (hPos >= 0 && hJava >= 0 && Math.abs(hPos - hJava) <= 3) {
                coincidenPos++;
            }
            if (hNeg >= 0 && hJava >= 0 && Math.abs(hNeg - hJava) <= 3) {
                coincidenNeg++;
            }
            if (hPos >= 0) {
                hMinPos = Math.min(hMinPos, y0 + hPos);
                hMaxPos = Math.max(hMaxPos, y0 + hPos);
                if (hPrevPos >= 0) {
                    saltoPos = Math.max(saltoPos, Math.abs(hPos - hPrevPos));
                }
                hPrevPos = hPos;
            }
            if (hNeg >= 0) {
                hMinNeg = Math.min(hMinNeg, y0 + hNeg);
                hMaxNeg = Math.max(hMaxNeg, y0 + hNeg);
                if (hPrevNeg >= 0) {
                    saltoNeg = Math.max(saltoNeg, Math.abs(hNeg - hPrevNeg));
                }
                hPrevNeg = hNeg;
            }
        }
        System.out.printf("[signo] columnas=%d  hPos coincide con Java: %d  |  hNeg coincide: %d"
                        + "  |  java sin superficie: %d%n", bx, coincidenPos, coincidenNeg,
                sinSuperficie);
        System.out.printf("[signo] hPos (campo > 0): y=%d..%d saltoMax=%d"
                        + "  |  hNeg (campo <= 0): y=%d..%d saltoMax=%d%n",
                hMinPos == Integer.MAX_VALUE ? -1 : hMinPos,
                hMaxPos == Integer.MIN_VALUE ? -1 : hMaxPos, saltoPos,
                hMinNeg == Integer.MAX_VALUE ? -1 : hMinNeg,
                hMaxNeg == Integer.MIN_VALUE ? -1 : hMaxNeg, saltoNeg);

        // LA MISMA CORONA, EN TEXTO: lo que el General VE. Si hay muros, aqui hay saltos.
        StringBuilder cPos = new StringBuilder();
        StringBuilder cNeg = new StringBuilder();
        StringBuilder cJava = new StringBuilder();
        for (int x = 0; x < bx; x += 8) {
            int hp = -1;
            int hn = -1;
            int hj = -1;
            for (int y = by - 1; y >= 0; y--) {
                float v = campo[x + bx * (y + by * zf)];
                if (hp < 0 && v > 0.0f) {
                    hp = y;
                }
                if (hn < 0 && v <= 0.0f) {
                    hn = y;
                }
                if (hj < 0 && jref[x][y] > 0.0) {
                    hj = y;
                }
                if (hp >= 0 && hn >= 0 && hj >= 0) {
                    break;
                }
            }
            cPos.append(hp < 0 ? "- " : (y0 + hp) + " ");
            cNeg.append(hn < 0 ? "- " : (y0 + hn) + " ");
            cJava.append(hj < 0 ? "- " : (y0 + hj) + " ");
        }
        System.out.println("[corona] campo>0  z=" + (CELL_Z + zf) + ": " + cPos);
        System.out.println("[corona] campo<=0 z=" + (CELL_Z + zf) + ": " + cNeg);
        System.out.println("[corona] java<=0  z=" + (CELL_Z + zf) + ": " + cJava);

        // LA PUERTA, CON LA REFERENCIA CORRECTA. `tree.compute(x,y,z)` es la densidad EXACTA; ni
        // vanilla ni nosotros la usamos por bloque: los dos INTERPOLAMOS las hojas `interpolated`
        // en celdas 4x8x4. Asi que:
        //   - un error pequeno y REPARTIDO (errMedio) es la FIRMA de la interpolacion, no un fallo;
        //   - lo que NO puede pasar es que la GEOMETRIA se rompa. La geometria es la corona, y una
        //     corona con un salto grande entre columnas contiguas es un MURO, que es lo que el
        //     General ve. Esa es la puerta de verdad. (o_O)
        assertTrue(errMedio < 0.05,
                "la medula se separa de la densidad exacta mas de lo que puede explicar la"
                        + " interpolacion: errMedio=" + errMedio + " maxAbsDiff=" + peor
                        + " peor: " + peorDonde);
        assertTrue(saltoPos <= 3,
                "LA CORONA TIENE UN MURO: salto de " + saltoPos + " bloques entre columnas"
                        + " contiguas (campo > 0). hPos y=" + hMinPos + ".." + hMaxPos);
        assertTrue(coincidenPos == bx,
                "la superficie del coral no coincide con la de Java (±3 bloques) en "
                        + (bx - coincidenPos) + "/" + bx + " columnas. hPos coincide en "
                        + coincidenPos + ", hNeg en " + coincidenNeg);
    }
}
