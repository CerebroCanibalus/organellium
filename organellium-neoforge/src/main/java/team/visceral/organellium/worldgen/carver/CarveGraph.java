// [DELTA] (2026-10-27) ORACULO DE CARVERS (G1, paso 1): geometria de cuevas como DATOS.
//
// Por que existe: para pasar CARVERS a GPU hay que separar GEOMETRIA (GPU) de APLICACION (CPU).
// Este fichero reproduce la geometria de `CaveWorldCarver.carve` -> `createRoom`/`createTunnel` ->
// `WorldCarver.carveEllipsoid`, pero en vez de escribir bloques emite la LISTA ORDENADA de
// posiciones candidatas (elipsoide Y !shouldSkip), en el MISMO orden que vanilla. La mascara de
// tallado y `carveBlock` (predicado + aquifer + setBlockState) NO se tocan aqui: se aplican
// despues, en CPU, en ese orden. Mismo orden + misma semilla => mismo resultado que vanilla.
//
// Es el ORACULO: la version GPU tendra que producir el MISMO array (test JUnit de paridad entre
// oraculo y kernel sobre miles de chunks sinteticos, sin mundo).
//
// NO reproduce `isStartChunk` ni el bucle de 289 vecinos: eso lo decide el llamador (el chunk es
// el centro; el RNG ya viene sembrado con setLargeFeatureSeed(semilla + indice, chunkX, chunkZ)).
//
// Todo lo que se copia de vanilla esta leido en build/_extract (CaveWorldCarver L25-100,
// WorldCarver L61-129 y L222-229). Ni una formula inventada. (o_O)
package team.visceral.organellium.worldgen.carver;

import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.carver.CaveCarverConfiguration;

public final class CarveGraph {

    /** getRange() de WorldCarver: 4 secciones => 112 bloques de longitud maxima de tunel. (o_-) */
    private static final int RANGO = 4;

    private CarveGraph() {
    }

    /**
     * Muestreo de la altura del carver. En produccion envuelve `cfg.y.sample(rng, contexto)` (los
     * HeightProvider CONSUMEN RNG: el orden manda). En test se inyecta una constante para poder
     * ejercitar la geometria sin un ChunkGenerator. (o_-)
     */
    @FunctionalInterface
    public interface MuestreoY {
        int sample(RandomSource rng);
    }

    /**
     * Geometria de cuevas para UN chunk centro, en el ORDEN de aplicacion de vanilla: este array
     * es el que se aplica tal cual (la mascara y el "ultimo gana" viven en la aplicacion). (o_O)
     *
     * @param cfg       configuracion del carver (los FloatProvider consumen RNG en orden)
     * @param semilla   semilla del carver PARA ESTE CHUNK (vanilla: seed + indice del carver)
     * @param minGenY   CarvingContext.getMinGenY()
     * @param genDepth  CarvingContext.getGenDepth()
     */
    public static long[] cuevasEnOrden(CaveCarverConfiguration cfg, long semilla, int chunkX, int chunkZ,
                                       int minGenY, int genDepth, MuestreoY muestreoY) {
        Salida salida = new Salida();
        RandomSource rng = RandomSource.create(0L);
        sembrarLargeFeature(rng, semilla, chunkX, chunkZ);
        new Cuevas(cfg, new ChunkPos(chunkX, chunkZ), minGenY, genDepth, muestreoY, salida).carve(rng);
        return salida.aArray();
    }

    /** Espejo de WorldgenRandom.setLargeFeatureSeed. (o_-) */
    private static void sembrarLargeFeature(RandomSource rng, long semilla, int chunkX, int chunkZ) {
        rng.setSeed(semilla);
        long l = rng.nextLong() | 1L;
        long i = rng.nextLong() | 1L;
        rng.setSeed((long) chunkX * l ^ (long) chunkZ * i ^ semilla);
    }

    // ------------------------------------------------------------------ salida

    /** Acumulador de posiciones (crece por duplicado; el consumidor no necesita dedupe). (^o^) */
    private static final class Salida {
        private long[] datos = new long[1024];
        private int n;

        void add(int x, int y, int z) {
            if (this.n == this.datos.length) {
                this.datos = Arrays.copyOf(this.datos, this.datos.length * 2);
            }
            this.datos[this.n++] = BlockPos.asLong(x, y, z);
        }

        long[] aArray() {
            return Arrays.copyOf(this.datos, this.n);
        }
    }

    // ------------------------------------------------------------------ el caminante

    /** Copia fiel de CaveWorldCarver.carve + createRoom + createTunnel + carveEllipsoid. (o_O) */
    private static final class Cuevas {
        private final CaveCarverConfiguration cfg;
        private final ChunkPos centro;
        private final int minGenY;
        private final int genDepth;
        private final MuestreoY muestreoY;
        private final Salida salida;

        Cuevas(CaveCarverConfiguration cfg, ChunkPos centro, int minGenY, int genDepth,
               MuestreoY muestreoY, Salida salida) {
            this.cfg = cfg;
            this.centro = centro;
            this.minGenY = minGenY;
            this.genDepth = genDepth;
            this.muestreoY = muestreoY;
            this.salida = salida;
        }

        void carve(RandomSource rng) {
            int i = SectionPos.sectionToBlockCoord(RANGO * 2 - 1); // 112
            int j = rng.nextInt(rng.nextInt(rng.nextInt(15) + 1) + 1);

            for (int k = 0; k < j; k++) {
                double d0 = this.centro.getBlockX(rng.nextInt(16));
                double d1 = this.muestreoY.sample(rng);
                double d2 = this.centro.getBlockZ(rng.nextInt(16));
                double d3 = this.cfg.horizontalRadiusMultiplier.sample(rng);
                double d4 = this.cfg.verticalRadiusMultiplier.sample(rng);
                double d5 = this.cfg.floorLevel.sample(rng);
                int l = 1;
                if (rng.nextInt(4) == 0) {
                    double d6 = this.cfg.yScale.sample(rng);
                    float f1 = 1.0F + rng.nextFloat() * 6.0F;
                    // createRoom
                    double d0room = 1.5 + Mth.sin((float) (Math.PI / 2)) * f1;
                    double d1room = d0room * d6;
                    this.elipsoide(d0 + 1.0, d1, d2, d0room, d1room, d5);
                    l += rng.nextInt(4);
                }

                for (int k1 = 0; k1 < l; k1++) {
                    float f = rng.nextFloat() * (float) (Math.PI * 2);
                    float f3 = (rng.nextFloat() - 0.5F) / 4.0F;
                    float f2 = this.grosor(rng);
                    int i1 = i - rng.nextInt(i / 4);
                    this.tunel(rng.nextLong(), d0, d1, d2, d3, d4, f2, f, f3, 0, i1, 1.0, d5);
                }
            }
        }

        /** CaveWorldCarver.getThickness. (mu_mu) */
        private float grosor(RandomSource rng) {
            float f = rng.nextFloat() * 2.0F + rng.nextFloat();
            if (rng.nextInt(10) == 0) {
                f *= rng.nextFloat() * rng.nextFloat() * 3.0F + 1.0F;
            }
            return f;
        }

        /** CaveWorldCarver.createTunnel (incluye la recursion con dos nextLong y el return). (o_-) */
        private void tunel(long semilla, double x, double y, double z, double hRadio, double vRadio,
                           float grosor, float guinada, float cabeceo, int desde, int hasta,
                           double yScale, double piso) {
            RandomSource rnd = RandomSource.create(semilla);
            int i = rnd.nextInt(hasta / 2) + hasta / 4;
            boolean flag = rnd.nextInt(6) == 0;
            float f = 0.0F;
            float f1 = 0.0F;

            for (int j = desde; j < hasta; j++) {
                double d0 = 1.5 + Mth.sin((float) Math.PI * (float) j / (float) hasta) * grosor;
                double d1 = d0 * yScale;
                float f2 = Mth.cos(cabeceo);
                x += Mth.cos(guinada) * f2;
                y += Mth.sin(cabeceo);
                z += Mth.sin(guinada) * f2;
                cabeceo *= flag ? 0.92F : 0.7F;
                cabeceo += f1 * 0.1F;
                guinada += f * 0.1F;
                f1 *= 0.9F;
                f *= 0.75F;
                f1 += (rnd.nextFloat() - rnd.nextFloat()) * rnd.nextFloat() * 2.0F;
                f += (rnd.nextFloat() - rnd.nextFloat()) * rnd.nextFloat() * 4.0F;
                if (j == i && grosor > 1.0F) {
                    this.tunel(rnd.nextLong(), x, y, z, hRadio, vRadio,
                            rnd.nextFloat() * 0.5F + 0.5F, guinada - (float) (Math.PI / 2),
                            cabeceo / 3.0F, j, hasta, 1.0, piso);
                    this.tunel(rnd.nextLong(), x, y, z, hRadio, vRadio,
                            rnd.nextFloat() * 0.5F + 0.5F, guinada + (float) (Math.PI / 2),
                            cabeceo / 3.0F, j, hasta, 1.0, piso);
                    return;
                }

                if (rnd.nextInt(4) != 0) {
                    if (!puedeAlcanzar(this.centro, x, z, j, hasta, grosor)) {
                        return;
                    }
                    this.elipsoide(x, y, z, d0 * hRadio, d1 * vRadio, piso);
                }
            }
        }

        /** WorldCarver.canReach (L222-229). (o_-) */
        private static boolean puedeAlcanzar(ChunkPos pos, double x, double z, int desde, int hasta,
                                             float grosor) {
            double d0 = pos.getMiddleBlockX();
            double d1 = pos.getMiddleBlockZ();
            double d2 = x - d0;
            double d3 = z - d1;
            double d4 = hasta - desde;
            double d5 = grosor + 2.0F + 16.0F;
            return d2 * d2 + d3 * d3 - d4 * d4 <= d5 * d5;
        }

        /**
         * WorldCarver.carveEllipsoid (L61-129) SIN mascara y SIN carveBlock: solo enumera las
         * posiciones del centro chunk que pasan el skip checker, en el orden de vanilla. (o_O)
         */
        private void elipsoide(double cx, double cy, double cz, double rx, double rz, double piso) {
            ChunkPos pos = this.centro;
            double d0 = pos.getMiddleBlockX();
            double d1 = pos.getMiddleBlockZ();
            double d2 = 16.0 + rx * 2.0;
            if (Math.abs(cx - d0) > d2 || Math.abs(cz - d1) > d2) {
                return;
            }
            int i = pos.getMinBlockX();
            int j = pos.getMinBlockZ();
            int k = Math.max(Mth.floor(cx - rx) - i - 1, 0);
            int l = Math.min(Mth.floor(cx + rx) - i, 15);
            int i1 = Math.max(Mth.floor(cy - rz) - 1, this.minGenY + 1);
            int k1 = Math.min(Mth.floor(cy + rz) + 1, this.minGenY + this.genDepth - 8);
            int l1 = Math.max(Mth.floor(cz - rx) - j - 1, 0);
            int i2 = Math.min(Mth.floor(cz + rx) - j, 15);

            for (int j2 = k; j2 <= l; j2++) {
                int k2 = pos.getBlockX(j2);
                double d3 = ((double) k2 + 0.5 - cx) / rx;
                for (int l2 = l1; l2 <= i2; l2++) {
                    int i3 = pos.getBlockZ(l2);
                    double d4 = ((double) i3 + 0.5 - cz) / rx;
                    if (d3 * d3 + d4 * d4 >= 1.0) {
                        continue;
                    }
                    for (int j3 = k1; j3 > i1; j3--) {
                        double d5 = ((double) j3 - 0.5 - cy) / rz;
                        if (skipCueva(d3, d5, d4, piso)) {
                            continue;
                        }
                        this.salida.add(k2, j3, i3);
                    }
                }
            }
        }

        /** CaveWorldCarver.shouldSkip (L235-237). (mu_mu) */
        private static boolean skipCueva(double dx, double dy, double dz, double piso) {
            return dy <= piso || dx * dx + dy * dy + dz * dz >= 1.0;
        }
    }
}