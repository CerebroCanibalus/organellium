// [DELTA] (2026-10-28) CARVERS/G1 - ORACULO UNIFICADO (cuevas + canones) y modelo de datos unico.
//
// Un elipsoide = 8 doubles: cx, cy, cz, rx(x/z), rz(y), piso, TIPO, indiceDeTunel.
//   TIPO_CUEVA  (0): skip por piso          -> dy <= piso || dx2+dy2+dz2 >= 1
//   TIPO_CANON  (1): skip por anchuras      -> (dx2+dz2)*anchuras[tunel*genDepth + y-minY-1] + dy2/6 >= 1
// Las cuevas llevan tunel = -1; los canones apuntan a su tabla de anchuras (una por tunel, generada
// por initWidthFactors y consumida en orden).
//
// POR QUE UN SOLO ARRAY: el orden de vanilla es vecino -> carver -> elipsoide y la mascara de
// tallado depende de ese orden. Con dos pipelines separados el resultado cambiaria; con una sola
// lista ordenada, no.
//
// El kernel de GPU replica `enumerar` EXACTAMENTE (misma rama, mismo orden): cualquier cambio aqui
// va tambien en assets/organellium/gpu/carve.cl o la paridad se rompe. (o_O)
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

    private static final int RANGO = 4;
    private static final int RANGO_CANON = 4;

    /** Campos por elipsoide: cx, cy, cz, rx, rz, piso, tipo, tunel. (mu_mu) */
    public static final int CAMPOS = 8;

    public static final double TIPO_CUEVA = 0.0;
    public static final double TIPO_CANON = 1.0;

    private CarveGraph() {
    }

    /** Muestreo de la altura del carver (en produccion: `cfg.y.sample(rng, contexto)`). (o_-) */
    @FunctionalInterface
    public interface MuestreoY {
        int sample(RandomSource rng);
    }

    // ================================================================== caminatas

    /** Cuevas: seed + indice del carver. (o_O) */
    public static double[] elipsoides(CaveCarverConfiguration cfg, long semilla, int chunkX, int chunkZ,
                                      int minGenY, int genDepth, MuestreoY muestreoY) {
        Salida salida = new Salida();
        RandomSource rng = RandomSource.create(0L);
        sembrarLargeFeature(rng, semilla, chunkX, chunkZ);
        new CaminataCueva(cfg, new ChunkPos(chunkX, chunkZ), muestreoY, salida).carve(rng);
        return salida.aArray();
    }

    /** Cuevas con el RNG ya sembrado y AVANZADO por `isStartChunk` (enganche). (x_x) */
    public static double[] elipsoidesConRng(CaveCarverConfiguration cfg, RandomSource rng, int chunkX,
                                            int chunkZ, int minGenY, int genDepth, MuestreoY muestreoY) {
        Salida salida = new Salida();
        new CaminataCueva(cfg, new ChunkPos(chunkX, chunkZ), muestreoY, salida).carve(rng);
        return salida.aArray();
    }

    /** Canones: seed + indice del carver. Devuelve elipsoides Y la tabla de anchuras. (o_O) */
    public static Grafo canon(CanyonCarverConfiguration cfg, long semilla, int chunkX, int chunkZ,
                              int minGenY, int genDepth, MuestreoY muestreoY) {
        Salida salida = new Salida();
        Anchuras anchuras = new Anchuras();
        RandomSource rng = RandomSource.create(0L);
        sembrarLargeFeature(rng, semilla, chunkX, chunkZ);
        new CaminataCanon(cfg, new ChunkPos(chunkX, chunkZ), genDepth, muestreoY, salida, anchuras).carve(rng);
        return new Grafo(salida.aArray(), anchuras.aArray(), genDepth);
    }

    /** Canones con el RNG ya avanzado por `isStartChunk` (enganche). (o_-) */
    public static Grafo canonConRng(CanyonCarverConfiguration cfg, RandomSource rng, int chunkX, int chunkZ,
                                    int minGenY, int genDepth, MuestreoY muestreoY) {
        Salida salida = new Salida();
        Anchuras anchuras = new Anchuras();
        new CaminataCanon(cfg, new ChunkPos(chunkX, chunkZ), genDepth, muestreoY, salida, anchuras).carve(rng);
        return new Grafo(salida.aArray(), anchuras.aArray(), genDepth);
    }

    /** Espejo de WorldgenRandom.setLargeFeatureSeed. (o_-) */
    private static void sembrarLargeFeature(RandomSource rng, long semilla, int chunkX, int chunkZ) {
        rng.setSeed(semilla);
        long l = rng.nextLong() | 1L;
        long i = rng.nextLong() | 1L;
        rng.setSeed((long) chunkX * l ^ (long) chunkZ * i ^ semilla);
    }

    /** Resultado de una caminata de canon: elipsoides + tabla de anchuras (una por tunel). (o_O) */
    public record Grafo(double[] elipsoides, double[] anchuras, int genDepth) {
    }

    /** Acumulador ORDENADO que usa el enganche: anexa cuevas y canones sin perder el orden. (o_-) */
    public static final class Acumulador {
        private double[] elipsoides = new double[1024];
        private double[] anchuras = new double[0];
        private int n;
        private int tuneles;

        public void anexarCueva(double[] ochoCampos) {
            anexarCrudo(ochoCampos);
        }

        /** Anexa un grafo de canon REMAPEANDO sus indices de tunel a la tabla comun. (x_x) */
        public void anexarCanon(Grafo g) {
            int base = this.tuneles;
            int desplazamiento = this.anchuras.length;
            this.anchuras = Arrays.copyOf(this.anchuras, desplazamiento + g.anchuras().length);
            System.arraycopy(g.anchuras(), 0, this.anchuras, desplazamiento, g.anchuras().length);
            int tunelesNuevos = g.genDepth() == 0 ? 0 : g.anchuras().length / g.genDepth();
            double[] copia = Arrays.copyOf(g.elipsoides(), g.elipsoides().length);
            for (int i = 7; i < copia.length; i += CAMPOS) {
                if (copia[i] >= 0) {
                    copia[i] += base;
                }
            }
            anexarCrudo(copia);
            this.tuneles = base + tunelesNuevos;
        }

        private void anexarCrudo(double[] trozo) {
            if (this.n + trozo.length > this.elipsoides.length) {
                this.elipsoides = Arrays.copyOf(this.elipsoides,
                        Math.max(this.elipsoides.length * 2, this.n + trozo.length));
            }
            System.arraycopy(trozo, 0, this.elipsoides, this.n, trozo.length);
            this.n += trozo.length;
        }

        public double[] elipsoides() {
            return Arrays.copyOf(this.elipsoides, this.n);
        }

        public double[] anchuras() {
            return this.anchuras;
        }

        public int celdas() {
            return this.n / CAMPOS;
        }
    }

    private static final class Salida {
        private double[] datos = new double[128];
        private int n;

        void add(double cx, double cy, double cz, double rx, double rz, double piso, double tipo,
                 int tunel) {
            if (this.n + CAMPOS > this.datos.length) {
                this.datos = Arrays.copyOf(this.datos, this.datos.length * 2);
            }
            this.datos[this.n++] = cx;
            this.datos[this.n++] = cy;
            this.datos[this.n++] = cz;
            this.datos[this.n++] = rx;
            this.datos[this.n++] = rz;
            this.datos[this.n++] = piso;
            this.datos[this.n++] = tipo;
            this.datos[this.n++] = tunel;
        }

        double[] aArray() {
            return Arrays.copyOf(this.datos, this.n);
        }
    }

    private static final class Anchuras {
        private double[] datos = new double[0];

        void nuevoTunel(float[] tabla) {
            int base = this.datos.length;
            this.datos = Arrays.copyOf(this.datos, base + tabla.length);
            for (int i = 0; i < tabla.length; i++) {
                this.datos[base + i] = tabla[i];
            }
        }

        double[] aArray() {
            return this.datos;
        }
    }

    /** CaveWorldCarver.carve + createRoom + createTunnel. Emite TIPO_CUEVA, tunel -1. (o_O) */
    private static final class CaminataCueva {
        private final CaveCarverConfiguration cfg;
        private final ChunkPos centro;
        private final MuestreoY muestreoY;
        private final Salida salida;

        CaminataCueva(CaveCarverConfiguration cfg, ChunkPos centro, MuestreoY muestreoY, Salida salida) {
            this.cfg = cfg;
            this.centro = centro;
            this.muestreoY = muestreoY;
            this.salida = salida;
        }

        void carve(RandomSource rng) {
            int i = SectionPos.sectionToBlockCoord(RANGO * 2 - 1);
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
                    this.salida.add(d0 + 1.0, d1, d2, rx, rx * d6, d5, TIPO_CUEVA, -1);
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
                    this.salida.add(x, y, z, d0 * hRadio, d1 * vRadio, piso, TIPO_CUEVA, -1);
                }
            }
        }
    }

    /** CanyonWorldCarver.carve + doCarve. Emite TIPO_CANON con indice de tunel. (o_O) */
    private static final class CaminataCanon {
        private final CanyonCarverConfiguration cfg;
        private final ChunkPos centro;
        private final int genDepth;
        private final MuestreoY muestreoY;
        private final Salida salida;
        private final Anchuras anchuras;
        private int tuneles;

        CaminataCanon(CanyonCarverConfiguration cfg, ChunkPos centro, int genDepth, MuestreoY muestreoY,
                      Salida salida, Anchuras anchuras) {
            this.cfg = cfg;
            this.centro = centro;
            this.genDepth = genDepth;
            this.muestreoY = muestreoY;
            this.salida = salida;
            this.anchuras = anchuras;
        }

        void carve(RandomSource rng) {
            int i = (RANGO_CANON * 2 - 1) * 16;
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
            float[] tabla = this.initWidthFactors(rnd);
            int tunel = this.tuneles++;
            this.anchuras.nuevoTunel(tabla);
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
                    if (!puedeAlcanzar(this.centro, x, z, i, hasta, grosor)) {
                        return;
                    }
                    this.salida.add(x, y, z, d0, d1, 0.0, TIPO_CANON, tunel);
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
            float f1 = this.cfg.shape.verticalRadiusDefaultFactor
                    + this.cfg.shape.verticalRadiusCenterFactor * f;
            return (double) f1 * radio * (double) Mth.randomBetween(rnd, 0.75F, 1.0F);
        }
    }

    /** WorldCarver.canReach (L222-229). (o_-) */
    static boolean puedeAlcanzar(ChunkPos pos, double x, double z, int desde, int hasta, float grosor) {
        double d0 = pos.getMiddleBlockX();
        double d1 = pos.getMiddleBlockZ();
        double d2 = x - d0;
        double d3 = z - d1;
        double d4 = hasta - desde;
        double d5 = grosor + 2.0F + 16.0F;
        return d2 * d2 + d3 * d3 - d4 * d4 <= d5 * d5;
    }

    // ================================================================== enumeracion

    /** Enumeracion SIN tabla de anchuras (solo cuevas): respaldo del oraculo. (o_O) */
    public static long[] posiciones(double[] elipsoides, int chunkX, int chunkZ, int minGenY,
                                    int genDepth) {
        return posiciones(elipsoides, new double[0], chunkX, chunkZ, minGenY, genDepth);
    }

    /** Enumeracion UNIFICADA: rama por tipo, mismo orden que vanilla. (mu_mu) */
    public static long[] posiciones(double[] elipsoides, double[] anchuras, int chunkX, int chunkZ,
                                    int minGenY, int genDepth) {
        Posiciones out = new Posiciones();
        for (int b = 0; b + CAMPOS <= elipsoides.length; b += CAMPOS) {
            boolean canon = elipsoides[b + 6] == TIPO_CANON;
            enumerar(elipsoides[b], elipsoides[b + 1], elipsoides[b + 2], elipsoides[b + 3],
                    elipsoides[b + 4], elipsoides[b + 5], canon, (int) elipsoides[b + 7], anchuras,
                    genDepth, chunkX, chunkZ, minGenY, out);
        }
        return out.aArray();
    }

    /** El bucle de carveEllipsoid con el skip segun tipo (espejo exacto del kernel). (o_O) */
    static void enumerar(double cx, double cy, double cz, double rx, double rz, double piso,
                         boolean canon, int tunel, double[] anchuras, int genDepth, int chunkX,
                         int chunkZ, int minGenY, Posiciones out) {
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
        int base = canon ? tunel * genDepth : -1;

        for (int j2 = k; j2 <= l; j2++) {
            int x = minBlockX + j2;
            double d3 = ((double) x + 0.5 - cx) / rx;
            for (int l2 = l1; l2 <= i2; l2++) {
                int z = minBlockZ + l2;
                double d4 = ((double) z + 0.5 - cz) / rx;
                double horiz = d3 * d3 + d4 * d4;
                // El test d3^2+d4^2 >= 1 es COMPARTIDO por todos los carvers (WorldCarver L100):
                // no es solo de cuevas. (x_x)
                if (horiz >= 1.0) {
                    continue;
                }
                for (int j3 = k1; j3 > i1; j3--) {
                    double d5 = ((double) j3 - 0.5 - cy) / rz;
                    boolean skip;
                    if (canon) {
                        int fila = j3 - minGenY - 1;
                        if (fila < 0 || fila >= genDepth || base < 0
                                || base + fila >= anchuras.length) {
                            continue;
                        }
                        skip = horiz * anchuras[base + fila] + d5 * d5 / 6.0 >= 1.0;
                    } else {
                        skip = d5 <= piso || horiz + d5 * d5 >= 1.0;
                    }
                    if (skip) {
                        continue;
                    }
                    out.add(x, j3, z);
                }
            }
        }
    }

    /** Acumulador de posiciones. (^o^) */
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

    /** Oracolo completo de cuevas (caminata + enumeracion). (o_O) */
    public static long[] cuevasEnOrden(CaveCarverConfiguration cfg, long semilla, int chunkX, int chunkZ,
                                       int minGenY, int genDepth, MuestreoY muestreoY) {
        return posiciones(elipsoides(cfg, semilla, chunkX, chunkZ, minGenY, genDepth, muestreoY),
                chunkX, chunkZ, minGenY, genDepth);
    }

    /** Oracolo completo de canones. (o_-) */
    public static long[] canonesEnOrden(CanyonCarverConfiguration cfg, long semilla, int chunkX,
                                        int chunkZ, int minGenY, int genDepth, MuestreoY muestreoY) {
        Grafo g = canon(cfg, semilla, chunkX, chunkZ, minGenY, genDepth, muestreoY);
        return posiciones(g.elipsoides(), g.anchuras(), chunkX, chunkZ, minGenY, genDepth);
    }
}