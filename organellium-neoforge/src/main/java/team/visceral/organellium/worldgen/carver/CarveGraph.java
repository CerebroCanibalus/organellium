// [DELTA] (2026-10-27) CARVERS/G1 - ORACULO partido en las dos piezas que pide la GPU:
//
//   1. ELIPSOIDES (CPU, secuencial y barato): reproduce la CAMINATA de vanilla
//      (CaveWorldCarver.carve -> createRoom/createTunnel) y emite los elipsoides que hay que
//      tallar. Aqui vive TODO el RNG, asi que el kernel no necesita portar ni un solo sorteo:
//      cero riesgo de divergencia por RNG.
//   2. POSICIONES (enumerable, el 90 % del trabajo): reproduce WorldCarver.carveEllipsoid, el
//      bucle triple de distancia y clipping al chunk centro. Es lo que se manda a la GPU; esta
//      funcion es el ORACULO contra el que se valida el kernel, y el camino de respaldo en CPU.
//
// Contrato: `posiciones(elipsoides(...))` debe dar EXACTAMENTE el mismo long[] que el kernel
// (mismo orden: x asc -> z asc -> y DESC, con el mismo skip y el mismo clipping). El orden manda
// porque la aplicacion usa la mascara de tallado y el "ultimo gana" de carveBlock.
//
// Todo copiado del vendor (CaveWorldCarver L25-100/L106-123/L125-233, WorldCarver L61-129/L222-229).
// (o_O)
package team.visceral.organellium.worldgen.carver;

import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.carver.CanyonCarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CaveCarverConfiguration;

public final class CarveGraph {

    /** getRange() de WorldCarver: 4 secciones => 112 bloques de longitud maxima de tunel. (o_-) */
    private static final int RANGO = 4;

    /** Campos por elipsoide en el array plano: cx, cy, cz, rx (x/z), rz (y), piso. (mu_mu) */
    public static final int CAMPOS = 6;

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

    // ------------------------------------------------------------------ 1) la caminata

    /**
     * Elipsoides a tallar para el chunk centro, en orden de vanilla (array plano de {@link #CAMPOS}
     * doubles por elipsoide). (o_O)
     */
    public static double[] elipsoides(CaveCarverConfiguration cfg, long semilla, int chunkX, int chunkZ,
                                      int minGenY, int genDepth, MuestreoY muestreoY) {
        Salida salida = new Salida();
        RandomSource rng = RandomSource.create(0L);
        sembrarLargeFeature(rng, semilla, chunkX, chunkZ);
        new Caminata(cfg, new ChunkPos(chunkX, chunkZ), minGenY, genDepth, muestreoY, salida).carve(rng);
        return salida.aArray();
    }

    /**
     * Variante para el ENGANCHE: el RNG ya viene sembrado y AVANZADO (`isStartChunk` consume un
     * sorteo antes de `carve`). Volver a sembrar aqui desincronizaria el stream y la cueva seria
     * otra. (x_x)
     */
    public static double[] elipsoidesConRng(CaveCarverConfiguration cfg, RandomSource rng, int chunkX,
                                            int chunkZ, int minGenY, int genDepth, MuestreoY muestreoY) {
        Salida salida = new Salida();
        new Caminata(cfg, new ChunkPos(chunkX, chunkZ), minGenY, genDepth, muestreoY, salida).carve(rng);
        return salida.aArray();
    }

    /** Espejo de WorldgenRandom.setLargeFeatureSeed. (o_-) */
    private static void sembrarLargeFeature(RandomSource rng, long semilla, int chunkX, int chunkZ) {
        rng.setSeed(semilla);
        long l = rng.nextLong() | 1L;
        long i = rng.nextLong() | 1L;
        rng.setSeed((long) chunkX * l ^ (long) chunkZ * i ^ semilla);
    }

    private static final class Salida {
        private double[] datos = new double[64];
        private int n;

        void add(double cx, double cy, double cz, double rx, double rz, double piso) {
            if (this.n + CAMPOS > this.datos.length) {
                this.datos = Arrays.copyOf(this.datos, this.datos.length * 2);
            }
            this.datos[this.n++] = cx;
            this.datos[this.n++] = cy;
            this.datos[this.n++] = cz;
            this.datos[this.n++] = rx;
            this.datos[this.n++] = rz;
            this.datos[this.n++] = piso;
        }

        double[] aArray() {
            return Arrays.copyOf(this.datos, this.n);
        }
    }

    /** Copia fiel de CaveWorldCarver.carve + createRoom + createTunnel (sin enumerar). (o_O) */
    private static final class Caminata {
        private final CaveCarverConfiguration cfg;
        private final ChunkPos centro;
        private final int minGenY;
        private final int genDepth;
        private final MuestreoY muestreoY;
        private final Salida salida;

        Caminata(CaveCarverConfiguration cfg, ChunkPos centro, int minGenY, int genDepth,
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
                    double rx = 1.5 + Mth.sin((float) (Math.PI / 2)) * f1;
                    this.alta(d0 + 1.0, d1, d2, rx, rx * d6, d5);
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

        private float grosor(RandomSource rng) {
            float f = rng.nextFloat() * 2.0F + rng.nextFloat();
            if (rng.nextInt(10) == 0) {
                f *= rng.nextFloat() * rng.nextFloat() * 3.0F + 1.0F;
            }
            return f;
        }

        /** La recursion con dos nextLong() y el return es parte del stream de RNG: asi va. (x_x) */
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
                    this.alta(x, y, z, d0 * hRadio, d1 * vRadio, piso);
                }
            }
        }

        private void alta(double cx, double cy, double cz, double rx, double rz, double piso) {
            this.salida.add(cx, cy, cz, rx, rz, piso);
        }

        /** WorldCarver.canReach (L222-229). (o_-) */
        static boolean puedeAlcanzar(ChunkPos pos, double x, double z, int desde, int hasta,
                                             float grosor) {
            double d0 = pos.getMiddleBlockX();
            double d1 = pos.getMiddleBlockZ();
            double d2 = x - d0;
            double d3 = z - d1;
            double d4 = hasta - desde;
            double d5 = grosor + 2.0F + 16.0F;
            return d2 * d2 + d3 * d3 - d4 * d4 <= d5 * d5;
        }
    }

    // ------------------------------------------------------------------ 2) la enumeracion

    /**
     * Enumeracion de posiciones de un elipsoide (WorldCarver.carveEllipsoid L61-129) con el
     * clipping al chunk centro, SIN mascara. Es la funcion que el kernel replica: cualquier
     * cambio aqui hay que reflejarlo en `carve.cl` o la paridad se rompe. (o_O)
     */
    public static long[] posiciones(double[] elipsoides, int chunkX, int chunkZ, int minGenY,
                                    int genDepth) {
        Posiciones out = new Posiciones();
        int celdas = elipsoides.length / CAMPOS;
        for (int e = 0; e < celdas; e++) {
            int b = e * CAMPOS;
            enumerar(elipsoides[b], elipsoides[b + 1], elipsoides[b + 2], elipsoides[b + 3],
                    elipsoides[b + 4], elipsoides[b + 5], chunkX, chunkZ, minGenY, genDepth, out);
        }
        return out.aArray();
    }

    /** El bucle de carveEllipsoid, identico (double, orden x->z->y desc). (mu_mu) */
    static void enumerar(double cx, double cy, double cz, double rx, double rz, double piso,
                         int chunkX, int chunkZ, int minGenY, int genDepth, Posiciones out) {
        int minBlockX = chunkX << 4;
        int minBlockZ = chunkZ << 4;
        double medioX = (double) minBlockX + 8.0;
        double medioZ = (double) minBlockZ + 8.0;
        double d2 = 16.0 + rx * 2.0;
        if (Math.abs(cx - medioX) > d2 || Math.abs(cz - medioZ) > d2) {
            return;
        }
        int k = Math.max(Mth.floor(cx - rx) - minBlockX - 1, 0);
        int l = Math.min(Mth.floor(cx + rx) - minBlockX, 15);
        int i1 = Math.max(Mth.floor(cy - rz) - 1, minGenY + 1);
        int k1 = Math.min(Mth.floor(cy + rz) + 1, minGenY + genDepth - 8);
        int l1 = Math.max(Mth.floor(cz - rx) - minBlockZ - 1, 0);
        int i2 = Math.min(Mth.floor(cz + rx) - minBlockZ, 15);

        for (int j2 = k; j2 <= l; j2++) {
            int x = minBlockX + j2;
            double d3 = ((double) x + 0.5 - cx) / rx;
            for (int l2 = l1; l2 <= i2; l2++) {
                int z = minBlockZ + l2;
                double d4 = ((double) z + 0.5 - cz) / rx;
                if (d3 * d3 + d4 * d4 >= 1.0) {
                    continue;
                }
                for (int j3 = k1; j3 > i1; j3--) {
                    double d5 = ((double) j3 - 0.5 - cy) / rz;
                    if (d5 <= piso || d3 * d3 + d5 * d5 + d4 * d4 >= 1.0) {
                        continue;
                    }
                    out.add(x, j3, z);
                }
            }
        }
    }

    /** Acumulador de posiciones (crece por duplicado; el consumidor no necesita dedupe). (^o^) */
    public static final class Posiciones {
        private long[] datos = new long[4096];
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


    // ================================================================== CANONES
    //
    // CanyonWorldCarver (L29-105 carve + doCarve, L111-126 initWidthFactors, L128-132
    // updateVerticalRadius, L134-137 shouldSkip). Misma caminata que las cuevas, pero:
    //   * el radio vertical se modula por altura (updateVerticalRadius) y
    //   * el skip usa una TABLA DE ANCHURAS por nivel y (widths[y - minGenY - 1]) en vez del
    //     piso. La tabla se genera por tunel (initWidthFactors) y consume RNG.
    // Se emite como elipsoide tipo 1 con indice de tunel; las anchuras van en su propia tabla.
    // El orden de emision es el de vanilla (necesario para la mascara). (o_O)

    /** Tipo de elipsoide: cueva (skip por piso) o canon (skip por tabla de anchuras). (mu_mu) */
    public static final double TIPO_CUEVA = 0.0;
    public static final double TIPO_CANON = 1.0;

    /** Campos por elipsoide cuando hay canones: + tipo + indice de tunel. (o_-) */
    public static final int CAMPOS_TIPO = CAMPOS + 2;

    /** Resultado combinado: elipsoides (CAMPOS_TIPO doubles) + tabla de anchuras + genDepth. (o_O) */
    public record Grafo(double[] elipsoides, double[] anchuras, int genDepth) {
    }

    /** Anexa la caminata de CANON al grafo (aditivo: no cambia el camino de cuevas). (o_-) */
    public static Grafo canon(CanyonCarverConfiguration cfg, RandomSource rng, int chunkX, int chunkZ,
                              int minGenY, int genDepth, MuestreoY muestreoY) {
        SalidaCanon salida = new SalidaCanon(genDepth);
        new CaminataCanon(cfg, new ChunkPos(chunkX, chunkZ), minGenY, genDepth, muestreoY, salida).carve(rng);
        return new Grafo(salida.elipsoides(), salida.anchuras(), genDepth);
    }

    private static final class SalidaCanon {
        private final java.util.List<double[]> trozos = new java.util.ArrayList<>();
        private double[] anchuras = new double[0];
        private final int genDepth;

        SalidaCanon(int genDepth) {
            this.genDepth = genDepth;
        }

        void nuevoTunel(float[] tabla, int tunel) {
            int base = this.anchuras.length;
            this.anchuras = Arrays.copyOf(this.anchuras, base + tabla.length);
            for (int i = 0; i < tabla.length; i++) {
                this.anchuras[base + i] = tabla[i];
            }
        }

        void add(double cx, double cy, double cz, double rx, double rz, double piso, int tunel) {
            this.trozos.add(new double[]{cx, cy, cz, rx, rz, piso, TIPO_CANON, tunel});
        }

        double[] elipsoides() {
            double[] out = new double[this.trozos.size() * CAMPOS_TIPO];
            int n = 0;
            for (double[] t : this.trozos) {
                System.arraycopy(t, 0, out, n, CAMPOS_TIPO);
                n += CAMPOS_TIPO;
            }
            return out;
        }

        double[] anchuras() {
            return this.anchuras;
        }
    }

    private static final class CaminataCanon {
        private final CanyonCarverConfiguration cfg;
        private final ChunkPos centro;
        private final int minGenY;
        private final int genDepth;
        private final MuestreoY muestreoY;
        private final SalidaCanon salida;
        private int tuneles;

        CaminataCanon(CanyonCarverConfiguration cfg, ChunkPos centro, int minGenY, int genDepth,
                      MuestreoY muestreoY, SalidaCanon salida) {
            this.cfg = cfg;
            this.centro = centro;
            this.minGenY = minGenY;
            this.genDepth = genDepth;
            this.muestreoY = muestreoY;
            this.salida = salida;
        }

        void carve(RandomSource rng) {
            int i = (RANGO * 2 - 1) * 16; // 112 * 16
            double d0 = this.centro.getBlockX(rng.nextInt(16));
            int j = this.muestreoY.sample(rng);
            double d1 = this.centro.getBlockZ(rng.nextInt(16));
            float f = rng.nextFloat() * (float) (Math.PI * 2);
            float f1 = this.cfg.verticalRotation.sample(rng);
            double d2 = this.cfg.yScale.sample(rng);
            float f2 = this.cfg.shape.thickness.sample(rng);
            int k = (int) ((float) i * this.cfg.shape.distanceFactor.sample(rng));
            this.doCarve(rng.nextLong(), d0, j, d1, f2, f, f1, 0, k, d2);
        }

        private void doCarve(long semilla, double x, double y, double z, float grosor, float guinada,
                             float cabeceo, int desde, int hasta, double yScale) {
            RandomSource rnd = RandomSource.create(semilla);
            float[] anchuras = this.initWidthFactors(rnd);
            int tunel = this.tuneles++;
            this.salida.nuevoTunel(anchuras, tunel);
            float f = 0.0F;
            float f1 = 0.0F;

            for (int i = desde; i < hasta; i++) {
                double d0 = 1.5 + Mth.sin((float) i * (float) Math.PI / (float) hasta) * grosor;
                double d1 = d0 * yScale;
                d0 *= this.cfg.shape.horizontalRadiusFactor.sample(rnd);
                d1 = this.updateVerticalRadius(rnd, d1, (float) hasta, (float) i);
                float f2 = Mth.cos(cabeceo);
                float f3 = Mth.sin(cabeceo);
                x += Mth.cos(guinada) * f2;
                y += f3;
                z += Mth.sin(guinada) * f2;
                cabeceo *= 0.7F;
                cabeceo += f1 * 0.05F;
                guinada += f * 0.05F;
                f1 *= 0.8F;
                f *= 0.5F;
                f1 += (rnd.nextFloat() - rnd.nextFloat()) * rnd.nextFloat() * 2.0F;
                f += (rnd.nextFloat() - rnd.nextFloat()) * rnd.nextFloat() * 4.0F;
                if (rnd.nextInt(4) != 0) {
                    if (!Caminata.puedeAlcanzar(this.centro, x, z, i, hasta, grosor)) {
                        return;
                    }
                    this.salida.add(x, y, z, d0, d1, 0.0, tunel);
                }
            }
        }

        private float[] initWidthFactors(RandomSource rnd) {
            float[] tabla = new float[this.genDepth];
            float f = 1.0F;
            for (int j = 0; j < this.genDepth; j++) {
                if (j == 0 || rnd.nextInt(this.cfg.shape.widthSmoothness) == 0) {
                    f = 1.0F + rnd.nextFloat() * rnd.nextFloat();
                }
                tabla[j] = f * f;
            }
            return tabla;
        }

        private double updateVerticalRadius(RandomSource rnd, double radio, float total, float i) {
            float f = 1.0F - Mth.abs(0.5F - i / total) * 2.0F;
            float f1 = this.cfg.shape.verticalRadiusDefaultFactor + this.cfg.shape.verticalRadiusCenterFactor * f;
            return (double) f1 * radio * (double) Mth.randomBetween(rnd, 0.75F, 1.0F);
        }
    }

    /** Enumeracion de un elipsoide de CANON (skip por anchuras). (o_O) */
    public static long[] posicionesCanon(double[] elipsoides, double[] anchuras, int genDepth,
                                         int chunkX, int chunkZ, int minGenY) {
        Posiciones out = new Posiciones();
        int celdas = elipsoides.length / CAMPOS_TIPO;
        for (int e = 0; e < celdas; e++) {
            int b = e * CAMPOS_TIPO;
            int tunel = (int) elipsoides[b + 7];
            enumerarCanon(elipsoides[b], elipsoides[b + 1], elipsoides[b + 2], elipsoides[b + 3],
                    elipsoides[b + 4], anchuras, tunel, genDepth, chunkX, chunkZ, minGenY, out);
        }
        return out.aArray();
    }

    /** carveEllipsoid con el shouldSkip de canon: (dx2+dz2)*anchura[y-minY-1] + dy2/6 >= 1. (mu_mu) */
    static void enumerarCanon(double cx, double cy, double cz, double rx, double rz, double[] anchuras,
                              int tunel, int genDepth, int chunkX, int chunkZ, int minGenY,
                              Posiciones out) {
        int minBlockX = chunkX << 4;
        int minBlockZ = chunkZ << 4;
        double medioX = (double) minBlockX + 8.0;
        double medioZ = (double) minBlockZ + 8.0;
        double d2 = 16.0 + rx * 2.0;
        if (Math.abs(cx - medioX) > d2 || Math.abs(cz - medioZ) > d2) {
            return;
        }
        int k = Math.max(Mth.floor(cx - rx) - minBlockX - 1, 0);
        int l = Math.min(Mth.floor(cx + rx) - minBlockX, 15);
        int i1 = Math.max(Mth.floor(cy - rz) - 1, minGenY + 1);
        int k1 = Math.min(Mth.floor(cy + rz) + 1, minGenY + genDepth - 8);
        int l1 = Math.max(Mth.floor(cz - rx) - minBlockZ - 1, 0);
        int i2 = Math.min(Mth.floor(cz + rx) - minBlockZ, 15);
        int base = tunel * genDepth;

        for (int j2 = k; j2 <= l; j2++) {
            int x = minBlockX + j2;
            double d3 = ((double) x + 0.5 - cx) / rx;
            for (int l2 = l1; l2 <= i2; l2++) {
                int z = minBlockZ + l2;
                double d4 = ((double) z + 0.5 - cz) / rx;
                double horiz = d3 * d3 + d4 * d4;
                for (int j3 = k1; j3 > i1; j3--) {
                    int fila = j3 - minGenY - 1;
                    if (fila < 0 || fila >= genDepth) {
                        continue;
                    }
                    double d5 = ((double) j3 - 0.5 - cy) / rz;
                    if (horiz * anchuras[base + fila] + d5 * d5 / 6.0 >= 1.0) {
                        continue;
                    }
                    out.add(x, j3, z);
                }
            }
        }
    }

    /** Oracolo completo: caminata + enumeracion en el orden de vanilla. (o_O) */
    public static long[] cuevasEnOrden(CaveCarverConfiguration cfg, long semilla, int chunkX, int chunkZ,
                                       int minGenY, int genDepth, MuestreoY muestreoY) {
        return posiciones(elipsoides(cfg, semilla, chunkX, chunkZ, minGenY, genDepth, muestreoY),
                chunkX, chunkZ, minGenY, genDepth);
    }
}