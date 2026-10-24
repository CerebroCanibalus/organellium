// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.world.level.levelgen.DensityFunction;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * [DELTA] EL RIÑON (el coral): <b>que bloque es fluido y cual no</b> (agua, lava o aire), con la
 * logica del acuifero de vanilla ({@code Aquifer.NoiseBasedAquifer}).
 *
 * <p>QUE HACE (por bloque, copiado de vanilla):
 * <ol>
 *   <li>si la sustancia es positiva =&gt; no hay fluido (es roca: lo dice la monda);</li>
 *   <li>si la dimension entera es lava a esa altura =&gt; lava (el "fluido global");</li>
 *   <li>si no: se buscan los <b>3 centros de acuifero mas cercanos</b> entre los 12 vecinos de la
 *       rejilla (celdas de 16x12x16 bloques) y se decide con la <b>similitud</b> de distancias y
 *       la <b>presion</b> entre los dos/tres candidatos (el borde entre acuiferos).</li>
 * </ol>
 *
 * <p>QUE <b>NO</b> HACE: los centros y los niveles de los acuiferos no se calculan aqui (los
 * calcula la CPU con la aritmetica de vanilla, bit-exacta por construccion: hash posicional,
 * ruidos de nivel y niveles de superficie) =&gt; aqui solo llega la TABLA (enteros) y el kernel
 * hace la geometria. Es la misma division que el bigote: la CPU aporta la geometria discreta, la
 * GPU decide por bloque.
 *
 * <p>EL {@code barrierNoise}: es un ruido <b>por bloque</b> que solo se consulta cuando los dos
 * acuiferos estan casi a la misma distancia. Se <b>INLINEA</b> en este kernel con la funcion de
 * dispositivo del compilador ({@link OrganelliumDfClCompiler#compileDeviceFunction}) =&gt; sin
 * buffer de 6 MB ni pase extra.
 *
 * <p>PRECISION: el coral es <b>f32</b> (regla del General) =&gt; el kernel hace la geometria en
 * float. Las distancias son enteras (exactas); lo que se redondea es la similitud y la presion
 * (magnitud ~1, error ~1e-7), que es la firma aceptada del coral.
 */
public final class OrganelliumGpuRinon {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** El resultado por bloque: que fluido hay (o ninguno). */
    public static final byte AIRE = 0;
    public static final byte AGUA = 1;
    public static final byte LAVA = 2;

    /** El nombre de la funcion de dispositivo de la barrera (el que emite el compilador). */
    public static final String FN_BARRERA = "barrera";

    // [DELTA] (2026-10-24) Splits de pared de `calcularEn` (ver metodo).
    public static final java.util.concurrent.atomic.AtomicLong MS_RINON_BUF =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong MS_RINON_GPU =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong N_RINON =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong N_RINON_AVISO =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] La TABLA de la rejilla del acuifero: por celda de la rejilla (16x12x16 bloques) su
     * centro (el punto que sortea el hash posicional de vanilla) y su estado de fluido.
     */
    public record Tablas(int[] centros, int[] niveles, byte[] tipos,
                         int gsX, int gsY, int gsZ,
                         int minGX, int minGY, int minGZ) {
        /** El indice de una celda de la rejilla (el MISMO que usa vanilla: {@code getIndex}). */
        public int indice(int gx, int gy, int gz) {
            int i = gx - minGX;
            int j = gy - minGY;
            int k = gz - minGZ;
            if (i < 0 || j < 0 || k < 0 || i >= gsX || j >= gsY || k >= gsZ) {
                return -1;
            }
            return (j * gsZ + k) * gsX + i;
        }

        public int celdas() {
            return gsX * gsY * gsZ;
        }
    }

    /** [DELTA] El fluido GLOBAL de la dimension (el que no depende de ningun acuifero). */
    public record AguaGlobal(int nivelLava, int nivelAgua, int tipoAgua) {
    }

    /**
     * [DELTA] El kernel. El orden de los parametros es el del contrato de
     * {@link #calcular}: no se toca sin tocar las dos cosas a la vez.
     */
    private static final String KERNEL = """
            static int floordiv(int a, int b) {
                int q = a / b;
                if ((a % b != 0) && ((a < 0) != (b < 0))) { q--; }
                return q;
            }

            // vanilla: similarity(first, second) = 1 - |second - first| / 25
            static float similitud(int a, int b) {
                int d = b - a;
                if (d < 0) { d = -d; }
                return 1.0f - (float)d / 25.0f;
            }

            // el fluido GLOBAL de la dimension a una altura: vanilla (y < min(-54, seaLevel)
            // ? lava(level -54) : agua(level seaLevel)).at(y)
            static uchar global_at(int y, int nivelLava, int nivelAgua, int tipoAgua) {
                if (y < nivelLava) { return (y < -54) ? (uchar)2 : (uchar)0; }
                return (y < nivelAgua) ? (uchar)tipoAgua : (uchar)0;
            }

            static int indice(int gx, int gy, int gz,
                              int gsX, int gsY, int gsZ,
                              int minGX, int minGY, int minGZ) {
                int i = gx - minGX;
                int j = gy - minGY;
                int k = gz - minGZ;
                if (i < 0 || j < 0 || k < 0 || i >= gsX || j >= gsY || k >= gsZ) { return -1; }
                return (j * gsZ + k) * gsX + i;
            }

            // vanilla: NoiseBasedAquifer.calculatePressure (la presion entre DOS acuiferos)
            static float presion(int y, int n1, uchar t1, int n2, uchar t2,
                                 int wx, int wy, int wz,
                                 __global const uchar *allPerms,
                                 __global const float *allOxys,
                                 __global const float *allAmps,
                                 __global const float *leafParams,
                                 __global const float *colScratch,
                                 const int gBaseX, const int gBaseZ, const int cellW) {
                uchar a1 = (y < n1) ? t1 : (uchar)0;
                uchar a2 = (y < n2) ? t2 : (uchar)0;
                // (lava, agua) en cualquier orden => 2.0 (el borde lava/agua es duro)
                if (!((a1 == (uchar)2 && a2 == (uchar)1)
                        || (a1 == (uchar)1 && a2 == (uchar)2))) {
                    int j = n1 - n2;
                    if (j < 0) { j = -j; }
                    if (j == 0) { return 0.0f; }
                    float d0 = 0.5f * (float)(n1 + n2);
                    float d1 = (float)y + 0.5f - d0;
                    float d2 = (float)j / 2.0f;
                    float d9 = d2 - fabs(d1);
                    float d10;
                    if (d1 > 0.0f) {
                        d10 = (d9 > 0.0f) ? d9 / 1.5f : d9 / 2.5f;
                    } else {
                        float d15 = 3.0f + d9;
                        d10 = (d15 > 0.0f) ? d15 / 3.0f : d15 / 10.0f;
                    }
                    float d12 = 0.0f;
                    // OJO: la comparacion es la de vanilla TAL CUAL (con NaN las dos son falsas)
                    if (!(d10 < -2.0f) && !(d10 > 2.0f)) {
                        d12 = (float)barrera(wx, wy, wz, allPerms, allOxys, allAmps,
                                             leafParams, colScratch, gBaseX, gBaseZ, cellW);
                    }
                    return 2.0f * (d12 + d10);
                }
                return 2.0f;
            }

            __kernel void rinon(__global const float *field,
                                __global const int *centros,
                                __global const int *niveles,
                                __global const uchar *tipos,
                                const int gsX, const int gsY, const int gsZ,
                                const int minGX, const int minGY, const int minGZ,
                                const int bx0, const int by0, const int bz0,
                                const int blocksX, const int blocksY, const int blocksZ,
                                const int nivelLava, const int nivelAgua, const int tipoAgua,
                                const float threshold,
                                __global uchar *out,
                                __global const uchar *allPerms,
                                __global const float *allOxys,
                                __global const float *allAmps,
                                __global const float *leafParams,
                                __global const float *colScratch,
                                const int gBaseX, const int gBaseZ, const int cellW) {
                int idx = get_global_id(0);
                int n = blocksX * blocksY * blocksZ;
                if (idx >= n) { return; }
                int x = idx % blocksX;
                int y = (idx / blocksX) % blocksY;
                int z = idx / (blocksX * blocksY);
                int wx = bx0 + x;
                int wy = by0 + y;
                int wz = bz0 + z;

                uchar res = (uchar)0;
                float sub = field[idx];
                if (sub <= threshold) {
                    if (global_at(wy, nivelLava, nivelAgua, tipoAgua) == (uchar)2) {
                        res = (uchar)2;                       // la dimension es lava aqui
                    } else {
                        int l  = floordiv(wx - 5, 16);
                        int i1 = floordiv(wy + 1, 12);
                        int j1 = floordiv(wz - 5, 16);
                        int k1 = 0x7fffffff;
                        int l1 = 0x7fffffff;
                        int i2 = 0x7fffffff;
                        int p1 = -1;
                        int p2 = -1;
                        int p3 = -1;
                        for (int i3 = 0; i3 <= 1; i3++) {
                            for (int j3 = -1; j3 <= 1; j3++) {
                                for (int k3 = 0; k3 <= 1; k3++) {
                                    int gi = indice(l + i3, i1 + j3, j1 + k3,
                                                    gsX, gsY, gsZ, minGX, minGY, minGZ);
                                    if (gi < 0) { continue; }
                                    int dx = centros[gi * 3] - wx;
                                    int dy = centros[gi * 3 + 1] - wy;
                                    int dz = centros[gi * 3 + 2] - wz;
                                    int d = dx * dx + dy * dy + dz * dz;
                                    // la cascada de vanilla (>= : los empates los gana el PRIMERO)
                                    if (k1 >= d) {
                                        p3 = p2; p2 = p1; p1 = gi;
                                        i2 = l1; l1 = k1; k1 = d;
                                    } else if (l1 >= d) {
                                        p3 = p2; p2 = gi;
                                        i2 = l1; l1 = d;
                                    } else if (i2 >= d) {
                                        p3 = gi; i2 = d;
                                    }
                                }
                            }
                        }
                        if (p1 >= 0) {
                            float ds1 = similitud(k1, l1);
                            uchar t1 = (wy < niveles[p1]) ? tipos[p1] : (uchar)0;
                            if (ds1 <= 0.0f) {
                                res = t1;                     // el borde exacto: manda el primero
                            } else if (t1 == (uchar)1
                                    && global_at(wy - 1, nivelLava, nivelAgua, tipoAgua) == (uchar)2) {
                                res = t1;                     // agua encima de lava: se queda el agua
                            } else {
                                float d2 = ds1 * presion(wy, niveles[p1], tipos[p1],
                                                         niveles[p2], tipos[p2], wx, wy, wz,
                                                         allPerms, allOxys, allAmps, leafParams,
                                                         colScratch, gBaseX, gBaseZ, cellW);
                                if (sub + d2 > 0.0f) {
                                    res = (uchar)0;
                                } else {
                                    uchar bloqueo = 0;
                                    float d0 = similitud(k1, i2);
                                    if (d0 > 0.0f) {
                                        float d3 = ds1 * d0 * presion(wy, niveles[p1], tipos[p1],
                                                                      niveles[p3], tipos[p3],
                                                                      wx, wy, wz, allPerms, allOxys,
                                                                      allAmps, leafParams, colScratch,
                                                                      gBaseX, gBaseZ, cellW);
                                        if (sub + d3 > 0.0f) { bloqueo = 1; }
                                    }
                                    if (bloqueo == 0) {
                                        float d4 = similitud(l1, i2);
                                        if (d4 > 0.0f) {
                                            float d5 = ds1 * d4 * presion(wy, niveles[p2], tipos[p2],
                                                                          niveles[p3], tipos[p3],
                                                                          wx, wy, wz, allPerms, allOxys,
                                                                          allAmps, leafParams,
                                                                          colScratch, gBaseX, gBaseZ,
                                                                          cellW);
                                            if (sub + d5 > 0.0f) { bloqueo = 1; }
                                        }
                                    }
                                    res = (bloqueo != 0) ? (uchar)0 : t1;
                                }
                            }
                        }
                    }
                }
                out[idx] = res;
            }
            """;

    /** Los programas ya construidos (por arbol de barrera: la fuente cambia con el). */
    private static final Map<OrganelliumDfClCompiler.Compiled, long[]> PROGRAMAS =
            new IdentityHashMap<>();

    private OrganelliumGpuRinon() {
    }

    /**
     * [DELTA] La decision de fluido de un bloque de la region (la GPU).
     *
     * @param field    la sustancia por bloque (la medula + el bigote)
     * @param tablas   la rejilla del acuifero (los centros y los niveles: los pone la CPU)
     * @param global   el fluido global de la dimension
     * @param bx0/by0/bz0 el bloque (0,0,0) de la region en coordenadas del mundo
     * @param barrera  la funcion de dispositivo del {@code barrierNoise}
     *                 ({@link OrganelliumDfClCompiler#compileDeviceFunction})
     * @param out      salida: {@link #AIRE}, {@link #AGUA} o {@link #LAVA} por bloque
     */
    public static void calcular(OrganelliumGpuDevice dev, float[] field, Tablas tablas,
                                AguaGlobal global, int bx0, int by0, int bz0,
                                int blocksX, int blocksY, int blocksZ,
                                OrganelliumDfClCompiler.Compiled barrera, float threshold,
                                byte[] out) {
        long ctx = dev.context();
        long queue = dev.queue();
        int n = blocksX * blocksY * blocksZ;
        IntBuffer bErr = BufferUtils.createIntBuffer(1);
        long bufField = bufferDe(ctx, campoBytes(field), bErr, "field");
        long bufOut = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_WRITE_ONLY, (long) n, bErr);
        if (bufField == 0 || bufOut == 0 || bErr.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateBuffer(rinon) fallo (err=" + bErr.get(0) + ")");
        }
        calcularEn(dev, tablas, global, bx0, by0, bz0, blocksX, blocksY, blocksZ, barrera,
                threshold, bufField, bufOut);
        ByteBuffer outBytes = BufferUtils.createByteBuffer(n);
        CL10.clEnqueueReadBuffer(queue, bufOut, true, 0L, outBytes, null, null);
        outBytes.get(out);
        CL10.clReleaseMemObject(bufField);
        CL10.clReleaseMemObject(bufOut);
    }

    /**
     * [DELTA] (2026-10-23) EL RIÑON CON LOS BUFFERS DEL LLAMADOR: el campo YA esta en la VRAM (no
     * se sube) y la salida va a un buffer que el llamador reusa (no se crea ni se lee aqui).
     *
     * <p>POR QUE (medido): la cadena vieja subia los 6,3 MB del campo en CADA etapa (corona,
     * monda, rinon) y creaba/destruia 9 buffers por celda. Aqui solo se sube la TABLA del acuifero
     * (16 KB) y los buffers de las hojas se CACHEAN por barrera.
     */
    public static void calcularEn(OrganelliumGpuDevice dev, Tablas tablas,
                                  AguaGlobal global, int bx0, int by0, int bz0,
                                  int blocksX, int blocksY, int blocksZ,
                                  OrganelliumDfClCompiler.Compiled barrera, float threshold,
                                  long bufField, long bufOut) {
        // [DELTA] (2026-10-24) SPLITS DE PARED del sospechoso nº 1 (rinon 40-174 ms con tablas
        // en ~20 ms: lo que queda es esto). Sin profiling ya separan subidas de ejecucion.
        // Acumulados + log con throttle en la linea de reparto del cuadro.
        long tBuf0 = System.nanoTime();
        long ctx = dev.context();
        long queue = dev.queue();
        int n = blocksX * blocksY * blocksZ;
        if (!barrera.fp32) {
            throw new IllegalStateException("la barrera del rinon TIENE que ser f32 (el coral es "
                    + "f32 y el kernel declara float)");
        }
        if (barrera.columnSlots > 0) {
            throw new IllegalStateException("la barrera con caches de columna ("
                    + barrera.columnSlots + " slots) no esta soportada en el rinon: el kernel "
                    + "no tiene pasada col_fill");
        }
        long[] pk = programaDe(dev, barrera);
        long prog = pk[0];
        long kern = pk[1];
        if (prog == 0 || kern == 0) {
            throw new IllegalStateException("el programa del rinon no se pudo construir");
        }

        IntBuffer bErr = BufferUtils.createIntBuffer(1);
        long bufCentros = bufferInts(ctx, tablas.centros(), bErr);
        long bufNiveles = bufferInts(ctx, tablas.niveles(), bErr);
        long bufTipos = bufferBytes(ctx, tablas.tipos(), bErr);
        MS_RINON_BUF.addAndGet(System.nanoTime() - tBuf0);
        N_RINON.addAndGet(1);
        if (bufCentros == 0 || bufNiveles == 0 || bufTipos == 0
                || bErr.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateBuffer(rinon) fallo (err=" + bErr.get(0) + ")");
        }

        // Los buffers de las hojas del arbol de la barrera (en float: el coral es f32). Son
        // INMUTABLES por barrera => se cachean (antes se subian 4 buffers por celda).
        long[] est = estaticos(dev, barrera);
        long bufPerms = est[0];
        long bufOxys = est[1];
        long bufAmps = est[2];
        long bufLeaf = est[3];
        long bufCol = 0;

        int a = 0;
        CL10.clSetKernelArg1p(kern, a++, bufField);
        CL10.clSetKernelArg1p(kern, a++, bufCentros);
        CL10.clSetKernelArg1p(kern, a++, bufNiveles);
        CL10.clSetKernelArg1p(kern, a++, bufTipos);
        CL10.clSetKernelArg1i(kern, a++, tablas.gsX());
        CL10.clSetKernelArg1i(kern, a++, tablas.gsY());
        CL10.clSetKernelArg1i(kern, a++, tablas.gsZ());
        CL10.clSetKernelArg1i(kern, a++, tablas.minGX());
        CL10.clSetKernelArg1i(kern, a++, tablas.minGY());
        CL10.clSetKernelArg1i(kern, a++, tablas.minGZ());
        CL10.clSetKernelArg1i(kern, a++, bx0);
        CL10.clSetKernelArg1i(kern, a++, by0);
        CL10.clSetKernelArg1i(kern, a++, bz0);
        CL10.clSetKernelArg1i(kern, a++, blocksX);
        CL10.clSetKernelArg1i(kern, a++, blocksY);
        CL10.clSetKernelArg1i(kern, a++, blocksZ);
        CL10.clSetKernelArg1i(kern, a++, global.nivelLava());
        CL10.clSetKernelArg1i(kern, a++, global.nivelAgua());
        CL10.clSetKernelArg1i(kern, a++, global.tipoAgua());
        // OJO: el parametro del kernel es const FLOAT => clSetKernelArg1f (con 1d son 8 bytes
        // en un hueco de 4 => el umbral es basura: la landmine ya medida en la monda).
        CL10.clSetKernelArg1f(kern, a++, threshold);
        CL10.clSetKernelArg1p(kern, a++, bufOut);
        CL10.clSetKernelArg1p(kern, a++, bufPerms);
        CL10.clSetKernelArg1p(kern, a++, bufOxys);
        CL10.clSetKernelArg1p(kern, a++, bufAmps);
        CL10.clSetKernelArg1p(kern, a++, bufLeaf);
        CL10.clSetKernelArg1p(kern, a++, bufCol);
        CL10.clSetKernelArg1i(kern, a++, 0);
        CL10.clSetKernelArg1i(kern, a++, 0);
        CL10.clSetKernelArg1i(kern, a++, 4);

        PointerBuffer gws = MemoryUtil.memCallocPointer(1);
        gws.put(0, ((long) n + 63L) / 64L * 64L);
        PointerBuffer lws = MemoryUtil.memCallocPointer(1);
        lws.put(0, 64);
        long tGpu0 = System.nanoTime();
        CL10.clEnqueueNDRangeKernel(queue, kern, 1, null, gws, lws, null,
                GpuPerfil.evento("rinon"));
        CL10.clFinish(queue);
        long msGpu = (System.nanoTime() - tGpu0) / 1_000_000L;
        MS_RINON_GPU.addAndGet(System.nanoTime() - tGpu0);
        if (msGpu >= 40 && N_RINON_AVISO.incrementAndGet() <= 8) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU rinon] calcularEn LENTO: n={} buf={}us gpu(enqueue+finish)={}ms"
                            + " (medias: buf={}us gpu={}ms en {} celdas)",
                    n, MS_RINON_BUF.get() / Math.max(1, N_RINON.get()) / 1000L, msGpu,
                    MS_RINON_BUF.get() / Math.max(1, N_RINON.get()) / 1000L,
                    MS_RINON_GPU.get() / Math.max(1, N_RINON.get()) / 1_000_000L,
                    N_RINON.get());
        }
        MemoryUtil.memFree(gws);
        MemoryUtil.memFree(lws);

        CL10.clReleaseMemObject(bufCentros);
        CL10.clReleaseMemObject(bufNiveles);
        CL10.clReleaseMemObject(bufTipos);
        // El kernel, el programa y los buffers de las hojas se quedan en cache (no cambian).
    }

    /** [DELTA] Los buffers inmutables de una barrera (perms/oxys/amps/leafParams): se cachean. */
    private static final Map<OrganelliumDfClCompiler.Compiled, long[]> ESTATICOS =
            new IdentityHashMap<>();

    private static synchronized long[] estaticos(OrganelliumGpuDevice dev,
                                                 OrganelliumDfClCompiler.Compiled barrera) {
        long[] ya = ESTATICOS.get(barrera);
        if (ya != null) {
            return ya;
        }
        long ctx = dev.context();
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long[] out = new long[]{
                bufferBytes(ctx, barrera.perms, err),
                bufferFloats(ctx, aFloats(barrera.oxys), err),
                bufferFloats(ctx, aFloats(barrera.amps), err),
                bufferFloats(ctx, aFloats(barrera.leafParams), err)};
        if (out[0] == 0 || out[1] == 0 || out[2] == 0 || out[3] == 0) {
            throw new IllegalStateException("clCreateBuffer(rinon hojas) fallo (err="
                    + err.get(0) + ")");
        }
        ESTATICOS.put(barrera, out);
        return out;
    }

    /**
     * [DELTA] La referencia de CPU del riñon: la MISMA geometria, en {@code double} (la
     * aritmetica de vanilla) =&gt; es el blanco de la puerta.
     *
     * <p>Se compara contra la GPU f32: las distancias son enteras (exactas) y lo que cambia es
     * la similitud y la presion (magnitud ~1, error ~1e-7) =&gt; los desacuerdos solo pueden caer
     * en el bloque exacto del borde de un acuifero (la firma del coral, declarada).
     */
    public static byte[] calcularEnCpu(float[] field, Tablas tablas, AguaGlobal global,
                                       int bx0, int by0, int bz0,
                                       int blocksX, int blocksY, int blocksZ,
                                       DensityFunction barrera, double threshold) {
        byte[] out = new byte[blocksX * blocksY * blocksZ];
        for (int z = 0; z < blocksZ; z++) {
            for (int y = 0; y < blocksY; y++) {
                for (int x = 0; x < blocksX; x++) {
                    int idx = x + blocksX * (y + blocksY * z);
                    out[idx] = decidir(field[idx], tablas, global,
                            bx0 + x, by0 + y, bz0 + z, barrera, threshold);
                }
            }
        }
        return out;
    }

    /** [DELTA] La decision de UN bloque, en Java (la transcripcion de vanilla). */
    public static byte decidir(float field, Tablas tablas, AguaGlobal global,
                               int wx, int wy, int wz, DensityFunction barrera, double threshold) {
        double sub = field;
        if (sub > threshold) {
            return AIRE;
        }
        if (global_at(wy, global) == LAVA) {
            return LAVA;
        }
        int l = Math.floorDiv(wx - 5, 16);
        int i1 = Math.floorDiv(wy + 1, 12);
        int j1 = Math.floorDiv(wz - 5, 16);
        int k1 = Integer.MAX_VALUE;
        int l1 = Integer.MAX_VALUE;
        int i2 = Integer.MAX_VALUE;
        int p1 = -1;
        int p2 = -1;
        int p3 = -1;
        for (int i3 = 0; i3 <= 1; i3++) {
            for (int j3 = -1; j3 <= 1; j3++) {
                for (int k3 = 0; k3 <= 1; k3++) {
                    int gi = tablas.indice(l + i3, i1 + j3, j1 + k3);
                    if (gi < 0) {
                        continue;
                    }
                    int dx = tablas.centros()[gi * 3] - wx;
                    int dy = tablas.centros()[gi * 3 + 1] - wy;
                    int dz = tablas.centros()[gi * 3 + 2] - wz;
                    int d = dx * dx + dy * dy + dz * dz;
                    if (k1 >= d) {
                        p3 = p2;
                        p2 = p1;
                        p1 = gi;
                        i2 = l1;
                        l1 = k1;
                        k1 = d;
                    } else if (l1 >= d) {
                        p3 = p2;
                        p2 = gi;
                        i2 = l1;
                        l1 = d;
                    } else if (i2 >= d) {
                        p3 = gi;
                        i2 = d;
                    }
                }
            }
        }
        if (p1 < 0) {
            return AIRE;
        }
        double ds1 = similitud(k1, l1);
        byte t1 = (wy < tablas.niveles()[p1]) ? tablas.tipos()[p1] : AIRE;
        if (ds1 <= 0.0) {
            return t1;
        }
        if (t1 == AGUA && global_at(wy - 1, global) == LAVA) {
            return t1;
        }
        double d2 = ds1 * presion(wy, tablas.niveles()[p1], tablas.tipos()[p1],
                tablas.niveles()[p2], tablas.tipos()[p2], wx, wy, wz, barrera);
        if (sub + d2 > 0.0) {
            return AIRE;
        }
        double d0 = similitud(k1, i2);
        if (d0 > 0.0) {
            double d3 = ds1 * d0 * presion(wy, tablas.niveles()[p1], tablas.tipos()[p1],
                    tablas.niveles()[p3], tablas.tipos()[p3], wx, wy, wz, barrera);
            if (sub + d3 > 0.0) {
                return AIRE;
            }
        }
        double d4 = similitud(l1, i2);
        if (d4 > 0.0) {
            double d5 = ds1 * d4 * presion(wy, tablas.niveles()[p2], tablas.tipos()[p2],
                    tablas.niveles()[p3], tablas.tipos()[p3], wx, wy, wz, barrera);
            if (sub + d5 > 0.0) {
                return AIRE;
            }
        }
        return t1;
    }

    /** vanilla: {@code similarity}. */
    private static double similitud(int a, int b) {
        return 1.0 - (double) Math.abs(b - a) / 25.0;
    }

    /** vanilla: el fluido global de la dimension en una altura ({@code FluidStatus.at}). */
    private static byte global_at(int y, AguaGlobal g) {
        if (y < g.nivelLava()) {
            return (y < -54) ? LAVA : AIRE;
        }
        return (y < g.nivelAgua()) ? (byte) g.tipoAgua() : AIRE;
    }

    /** vanilla: {@code calculatePressure}. */
    private static double presion(int y, int n1, byte t1, int n2, byte t2,
                                  int wx, int wy, int wz, DensityFunction barrera) {
        byte a1 = (y < n1) ? t1 : AIRE;
        byte a2 = (y < n2) ? t2 : AIRE;
        if (!((a1 == LAVA && a2 == AGUA) || (a1 == AGUA && a2 == LAVA))) {
            int j = Math.abs(n1 - n2);
            if (j == 0) {
                return 0.0;
            }
            double d0 = 0.5 * (double) (n1 + n2);
            double d1 = (double) y + 0.5 - d0;
            double d2 = (double) j / 2.0;
            double d9 = d2 - Math.abs(d1);
            double d10;
            if (d1 > 0.0) {
                d10 = (d9 > 0.0) ? d9 / 1.5 : d9 / 2.5;
            } else {
                double d15 = 3.0 + d9;
                d10 = (d15 > 0.0) ? d15 / 3.0 : d15 / 10.0;
            }
            double d12 = 0.0;
            if (!(d10 < -2.0) && !(d10 > 2.0)) {
                d12 = barrera == null ? 0.0
                        : barrera.compute(new DensityFunction.SinglePointContext(wx, wy, wz));
            }
            return 2.0 * (d12 + d10);
        }
        return 2.0;
    }

    // ---- infraestructura de OpenCL ----

    private static long[] programaDe(OrganelliumGpuDevice dev,
                                     OrganelliumDfClCompiler.Compiled barrera) {
        synchronized (PROGRAMAS) {
            long[] pk = PROGRAMAS.get(barrera);
            if (pk != null && pk[0] != 0) {
                return pk;
            }
            String fuente = barrera.kernelSource + KERNEL;
            IntBuffer err = BufferUtils.createIntBuffer(1);
            long prog = CL10.clCreateProgramWithSource(dev.context(), new CharSequence[]{fuente}, err);
            if (prog == 0 || err.get(0) != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clCreateProgramWithSource(rinon) fallo (err="
                        + err.get(0) + ")");
            }
            PointerBuffer devs = MemoryUtil.memCallocPointer(1);
            devs.put(0, dev.device());
            int buildErr = CL10.clBuildProgram(prog, devs, "", null, 0);
            MemoryUtil.memFree(devs);
            if (buildErr != CL10.CL_SUCCESS) {
                dev.logBuildError(prog, buildErr);
                throw new IllegalStateException("clBuildProgram(rinon) fallo (err=" + buildErr + ")");
            }
            IntBuffer kErr = BufferUtils.createIntBuffer(1);
            long kern = CL10.clCreateKernel(prog, "rinon", kErr);
            if (kern == 0 || kErr.get(0) != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clCreateKernel(rinon) fallo (err=" + kErr.get(0) + ")");
            }
            LOGGER.info("[W-GPU rinon] programa construido ({} chars, barrera={} hojas)",
                    fuente.length(), barrera.leafOrder.size());
            long[] out = new long[]{prog, kern};
            PROGRAMAS.put(barrera, out);
            return out;
        }
    }

    private static ByteBuffer campoBytes(float[] arr) {
        ByteBuffer bb = BufferUtils.createByteBuffer(arr.length * 4);
        bb.asFloatBuffer().put(arr);
        return bb;
    }

    private static float[] aFloats(double[] arr) {
        float[] out = new float[arr.length];
        for (int i = 0; i < arr.length; i++) {
            out[i] = (float) arr[i];
        }
        return out;
    }

    private static long bufferDe(long ctx, ByteBuffer datos, IntBuffer err, String que) {
        long buf = CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, datos, err);
        if (buf == 0 || err.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateBuffer(rinon " + que + ") fallo (err="
                    + err.get(0) + ")");
        }
        return buf;
    }

    private static long bufferInts(long ctx, int[] arr, IntBuffer err) {
        ByteBuffer bb = BufferUtils.createByteBuffer(arr.length * 4);
        bb.asIntBuffer().put(arr);
        return bufferDe(ctx, bb, err, "ints");
    }

    private static long bufferFloats(long ctx, float[] arr, IntBuffer err) {
        return bufferDe(ctx, campoBytes(arr), err, "floats");
    }

    private static long bufferBytes(long ctx, byte[] arr, IntBuffer err) {
        ByteBuffer bb = BufferUtils.createByteBuffer(arr.length);
        bb.put(arr);
        bb.rewind();
        return bufferDe(ctx, bb, err, "bytes");
    }
}
