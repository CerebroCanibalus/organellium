// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseRouter;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;
import team.visceral.organellium.worldgen.clima.OrganelliumRejillaClima;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.opencl.CL10.clBuildProgram;
import static org.lwjgl.opencl.CL10.clCreateBuffer;
import static org.lwjgl.opencl.CL10.clCreateKernel;
import static org.lwjgl.opencl.CL10.clCreateProgramWithSource;
import static org.lwjgl.opencl.CL10.clEnqueueNDRangeKernel;
import static org.lwjgl.opencl.CL10.clEnqueueReadBuffer;
import static org.lwjgl.opencl.CL10.clFinish;
import static org.lwjgl.opencl.CL10.clReleaseMemObject;
import static org.lwjgl.opencl.CL10.clReleaseProgram;
import static org.lwjgl.opencl.CL10.CL_MEM_COPY_HOST_PTR;
import static org.lwjgl.opencl.CL10.CL_MEM_READ_ONLY;
import static org.lwjgl.opencl.CL10.CL_MEM_WRITE_ONLY;
import static org.lwjgl.opencl.CL10.CL_SUCCESS;

/**
 * [DELTA] (2026-10-26) ADR-0018 S2-M2: la SELECCION DE BIOMA EN EL DEVICE (`biomasSeleccion`).
 *
 * <p>Pipeline v1, deliberadamente simple, con piezas ya validadas:
 * <ol>
 *   <li>las 6 funciones de clima del router (`temperature/vegetation/continents/erosion/depth/
 *       ridges` - los nombres del router NO son los del clima) se compilan con el dfcl de siempre
 *       (arboles chicos fp32 => `opt.small` les da build optimizado) y se evaluan en la rejilla
 *       de quarts con `evalTreesMany` (UN finish, el batch probado por `columnasVarias`);</li>
 *   <li>el host cuantiza con la semantica EXACTA de vanilla ((long)(float*10000.0f)) y sube
 *       `int[6n]`;</li>
 *   <li>este kernel hace el scan de la tabla aplanada = la letra de
 *       {@code findValueBruteForce} clonada (primer-minimo estricto en orden de insercion,
 *       early-exit al fitness 0 - el 0 es el minimo absoluto, gana el primero, igual que el
 *       `<` del bucle de vanilla).</li>
 * </ol>
 *
 * <p>El gate M2 ({@code BiomasGpuParityTest}): kernel y replica Java, SOBRE LOS MISMOS q
 * cuantizados, indice IDENTICO (paridad entre implementaciones, patron
 * `EnsambleTablasGpuTest`). Si el kernel no esta listo o falla, el llamador usa la replica CPU:
 * MISMA formula, ⊘ riesgo de divergencia por el fallback.
 *
 * <p>Aritmetica: TODO en int64 en el camino caliente del device (distancia, cuadrado, suma):
 * un int32 con q fuera de [-20000,20000] DESBORDARIA y divergiria de la replica (que es long)
 * - la cota "q <= 20000 porque los splines acotan" NO esta medida, asi que ⊘ asumirla (L8).
 * Si el micro-bench muestra que el int64 de Pascal pesa, se baja a int32 CON la cota medida en
 * el test de muestreo real, no a priori. (mu_mu)
 *
 * <p>Build sincronico una vez (fuente de ~40 lineas: ms, no los minutos del gigante) y candado
 * propio: en M3, cuando lo llame el pipeline real, migrara al candado/cola del Enganche.
 */
public final class OrganelliumGpuBiomas {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /**
     * Kill switch del organo (regla 9), LEIDO POR LLAMADA: la version `static final` quedo
     * FALSA en la suite completa - otra clase toco la clase primero (el fidelidad llama a
     * funcionesClima) y el flag se horneo con la propiedad aun ausente (26-10, misma familia
     * de la landmine de flags al init de clase). `Boolean.getBoolean` lee el valor vigente.
     */
    public static boolean activo() {
        return Boolean.getBoolean("organellium.coral.biomas");
    }

    /** `dist(i) = max(q - max, min - q, 0)`; `dist > dist` y el cuadrado, en long. */
    private static final String FUENTE = """
            __kernel void biomasSeleccion(
                    __global const int *q,        // n x 6 cuantizado (t,h,c,e,d,w)
                    __global const int *mins,     // hojas x 6
                    __global const int *maxs,     // hojas x 6
                    __global const int *pen,      // hojas: offset^2 (<=1e8, int cabe)
                    __global short *out,          // n: indice de hoja
                    const int hojas,
                    const int n) {
                const int i = get_global_id(0);
                if (i >= n) { return; }   // gws es pow2: los items de mas NO leen ni escriben
                const int b0 = i * 6;
                const long qt = q[b0], qh = q[b0 + 1], qc = q[b0 + 2];
                const long qe = q[b0 + 3], qd = q[b0 + 4], qw = q[b0 + 5];
                int mejor = 0;
                long mejorF = 0x7FFFFFFFFFFFFFFFL;
                for (int h = 0; h < hojas; h++) {
                    const int b = h * 6;
                    long acc = (long) pen[h];
                    long d1 = qt - (long) maxs[b];
                    long d2 = (long) mins[b] - qt;
                    long dd = d1 > d2 ? d1 : d2;
                    acc += dd > 0 ? dd * dd : 0;
                    d1 = qh - (long) maxs[b + 1];
                    d2 = (long) mins[b + 1] - qh;
                    dd = d1 > d2 ? d1 : d2;
                    acc += dd > 0 ? dd * dd : 0;
                    d1 = qc - (long) maxs[b + 2];
                    d2 = (long) mins[b + 2] - qc;
                    dd = d1 > d2 ? d1 : d2;
                    acc += dd > 0 ? dd * dd : 0;
                    d1 = qe - (long) maxs[b + 3];
                    d2 = (long) mins[b + 3] - qe;
                    dd = d1 > d2 ? d1 : d2;
                    acc += dd > 0 ? dd * dd : 0;
                    d1 = qd - (long) maxs[b + 4];
                    d2 = (long) mins[b + 4] - qd;
                    dd = d1 > d2 ? d1 : d2;
                    acc += dd > 0 ? dd * dd : 0;
                    d1 = qw - (long) maxs[b + 5];
                    d2 = (long) mins[b + 5] - qw;
                    dd = d1 > d2 ? d1 : d2;
                    acc += dd > 0 ? dd * dd : 0;
                    if (acc < mejorF) {
                        mejorF = acc;
                        mejor = h;
                        if (acc == 0) { break; }
                    }
                }
                out[i] = (short) mejor;
            }
            """;

    private static final Object CANDADO = new Object();
    private static long programa;
    private static long kernel;
    private static long bufMins;
    private static long bufMaxs;
    private static long bufPen;
    private static OrganelliumRejillaClima<?> tablaCargada;
    /** Un solo aviso para la guarda anti-truncamiento (M3.5b). */
    private static volatile boolean HOJAS_GUARD_AVISADA;

    private OrganelliumGpuBiomas() {
    }

    public static boolean listo() {
        synchronized (CANDADO) {
            return kernel != 0L;
        }
    }

    /** Prepara programa + kernel (idempotente). Fuente chica: el build sincronico cuesta ms. */
    public static boolean preparar(OrganelliumGpuDevice dev) {
        synchronized (CANDADO) {
            if (kernel != 0L) {
                return true;
            }
            try {
                IntBuffer err = org.lwjgl.BufferUtils.createIntBuffer(1);
                long prog = clCreateProgramWithSource(dev.context(), new CharSequence[]{FUENTE},
                        err);
                if (prog == 0 || err.get(0) != CL_SUCCESS) {
                    LOGGER.warn("[W-GPU biomas] createProgram fallo (err={})", err.get(0));
                    return false;
                }
                PointerBuffer devs = MemoryUtil.memCallocPointer(1);
                devs.put(0, dev.device());
                int bErr = clBuildProgram(prog, devs, "", null, 0);
                MemoryUtil.memFree(devs);
                if (bErr != CL_SUCCESS) {
                    dev.logBuildError(prog, bErr);
                    clReleaseProgram(prog);
                    LOGGER.warn("[W-GPU biomas] build fallo (err={})", bErr);
                    return false;
                }
                long k = clCreateKernel(prog, "biomasSeleccion", err);
                if (k == 0 || err.get(0) != CL_SUCCESS) {
                    clReleaseProgram(prog);
                    LOGGER.warn("[W-GPU biomas] createKernel fallo (err={})", err.get(0));
                    return false;
                }
                programa = prog;
                kernel = k;
                LOGGER.info("[W-GPU biomas] kernel biomasSeleccion listo");
                return true;
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU biomas] preparar fallo: {}", t.toString());
                return false;
            }
        }
    }

    private static long subirInts(OrganelliumGpuDevice dev, int[] datos) {
        ByteBuffer raw = org.lwjgl.BufferUtils.createByteBuffer(datos.length * 4);
        raw.asIntBuffer().put(datos);
        return clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR,
                raw, org.lwjgl.BufferUtils.createIntBuffer(1));
    }

    /** La tabla aplanada se sube UNA vez por lista de parámetros (por identidad de la replica). */
    private static void asegurarTabla(OrganelliumGpuDevice dev, OrganelliumRejillaClima<?> tabla) {
        if (tablaCargada == tabla && bufMins != 0) {
            return;
        }
        // [DELTA] M3.5b GUARDA ANTI-TRUNCAMIENTO (no fallo silencioso): el kernel y la cache de
        // region escriben indices de hoja en 16 bits. Una lista de datapack con >65.536 hojas
        // truncaria indices en silencio y daria biomas equivocados POR SIEMPRE. La casa no
        // conoce lista vanilla que llegue (overworld: 7.593 leido), pero el perimetro anti-mods
        // exige nombrarlo: tabla no cargable => el organo cede, vanilla manda, aviso visible.
        if (tabla.hojas() > 65536) {
            if (!HOJAS_GUARD_AVISADA) {
                HOJAS_GUARD_AVISADA = true;
                LOGGER.warn("[W-GPU biomas] tabla con {} hojas excede el indice de 16 bits: "
                        + "el organo se cede (vanilla manda)", tabla.hojas());
            }
            tablaCargada = null;
            return;
        }
        if (bufMins != 0) {
            clReleaseMemObject(bufMins);
        }
        if (bufMaxs != 0) {
            clReleaseMemObject(bufMaxs);
        }
        if (bufPen != 0) {
            clReleaseMemObject(bufPen);
        }
        bufMins = subirInts(dev, tabla.minsInt());
        bufMaxs = subirInts(dev, tabla.maxsInt());
        bufPen = subirInts(dev, tabla.penInt());
        tablaCargada = bufMins != 0 && bufMaxs != 0 && bufPen != 0 ? tabla : null;
    }

    /** Requests async vivos que leen la tabla subida (guarda del swap, ver seleccionarAsync). */
    private static final java.util.concurrent.atomic.AtomicLong PENDIENTES_TABLA =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] (2026-10-27) M3.5a: la MISMA seleccion, sin espera. Encola kernel + readback
     * no-bloqueante bajo `CANDADO` (los args del kernel se fotografian en el enqueue, y encolar
     * el read dentro de la seccion mantiene el par kernel/read contiguo en la cola in-order) y
     * devuelve el future que completa el callback del driver. `null` = no disponible (contrato
     * identico al sincronico: el llamador cede).
     *
     * <p>LA GUARDA DE LA TABLA: los buffers `bufMins/Maxs/Pen` son COMPARTIDOS por todos los
     * requests. En el camino sincronico el `clFinish` garantiza que no queda kernel vivo cuando
     * `asegurarTabla` libera la tabla vieja; en el async eso deja de ser cierto, asi que el
     * SWAP solo puede ocurrir con `PENDIENTES_TABLA == 0` (si no, se cede el chunk y ya). Es la
     * unica forma de que una segunda dimension no libere memoria que un kernel en vuelo aun
     * esta leyendo (use-after-free en device = AV de driver, familia landmine).
     */
    public static java.util.concurrent.CompletableFuture<int[]> seleccionarAsync(
            OrganelliumGpuDevice dev, OrganelliumRejillaClima<?> tabla, int[] q6, int n) {
        if (!activo() || n <= 0 || !preparar(dev)) {
            return null;
        }
        synchronized (CANDADO) {
            if (tablaCargada != null && tablaCargada != tabla && PENDIENTES_TABLA.get() > 0) {
                // Tabla distinta con requests en vuelo sobre la actual: ceder (⊘ liberar).
                return null;
            }
            asegurarTabla(dev, tabla);
            if (tablaCargada != tabla) {
                return null;
            }
            long bufQ;
            long bufOut;
            try {
                bufQ = subirInts(dev, q6);
                bufOut = clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY, (long) n * 2,
                        org.lwjgl.BufferUtils.createIntBuffer(1));
                if (bufQ == 0 || bufOut == 0) {
                    if (bufQ != 0) {
                        clReleaseMemObject(bufQ);
                    }
                    if (bufOut != 0) {
                        clReleaseMemObject(bufOut);
                    }
                    return null;
                }
                org.lwjgl.opencl.CL10.clSetKernelArg1p(kernel, 0, bufQ);
                org.lwjgl.opencl.CL10.clSetKernelArg1p(kernel, 1, bufMins);
                org.lwjgl.opencl.CL10.clSetKernelArg1p(kernel, 2, bufMaxs);
                org.lwjgl.opencl.CL10.clSetKernelArg1p(kernel, 3, bufPen);
                org.lwjgl.opencl.CL10.clSetKernelArg1p(kernel, 4, bufOut);
                org.lwjgl.opencl.CL10.clSetKernelArg1i(kernel, 5, tabla.hojas());
                org.lwjgl.opencl.CL10.clSetKernelArg1i(kernel, 6, n);
                PointerBuffer gws = MemoryUtil.memCallocPointer(1);
                gws.put(0, nextPow2(n));
                int enq = clEnqueueNDRangeKernel(dev.queue(), kernel, 1, (PointerBuffer) null,
                        gws, (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null);
                MemoryUtil.memFree(gws);
                if (enq != CL_SUCCESS) {
                    LOGGER.warn("[W-GPU biomas] enqueue async fallo (err={})", enq);
                    clReleaseMemObject(bufQ);
                    clReleaseMemObject(bufOut);
                    return null;
                }
                PENDIENTES_TABLA.incrementAndGet();
                java.util.concurrent.CompletableFuture<int[]> fut =
                        OrganelliumGpuAsyncLane.readbackShortsAsync(dev.queue(), bufOut, n,
                                false, bufQ, bufOut);
                return fut.whenComplete((r, e) -> PENDIENTES_TABLA.decrementAndGet());
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU biomas] seleccionarAsync fallo: {}", t.toString());
                return null;
            }
        }
    }

    /**
     * El scan en el device: `q6` = n quarts x 6 enteros cuantizados (orden t,h,c,e,d,w).
     * `null` = no disponible (el llamador cae a la replica CPU, misma formula).
     */
    public static int[] seleccionar(OrganelliumGpuDevice dev, OrganelliumRejillaClima<?> tabla,
                                    int[] q6, int n) {
        if (!activo() || n <= 0 || !preparar(dev)) {
            return null;
        }
        synchronized (CANDADO) {
            asegurarTabla(dev, tabla);
            if (tablaCargada != tabla) {
                return null;
            }
            long bufQ = 0;
            long bufOut = 0;
            try {
                bufQ = subirInts(dev, q6);
                bufOut = clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY, (long) n * 2,
                        org.lwjgl.BufferUtils.createIntBuffer(1));
                if (bufQ == 0 || bufOut == 0) {
                    return null;
                }
                org.lwjgl.opencl.CL10.clSetKernelArg1p(kernel, 0, bufQ);
                org.lwjgl.opencl.CL10.clSetKernelArg1p(kernel, 1, bufMins);
                org.lwjgl.opencl.CL10.clSetKernelArg1p(kernel, 2, bufMaxs);
                org.lwjgl.opencl.CL10.clSetKernelArg1p(kernel, 3, bufPen);
                org.lwjgl.opencl.CL10.clSetKernelArg1p(kernel, 4, bufOut);
                org.lwjgl.opencl.CL10.clSetKernelArg1i(kernel, 5, tabla.hojas());
                org.lwjgl.opencl.CL10.clSetKernelArg1i(kernel, 6, n);
                PointerBuffer gws = MemoryUtil.memCallocPointer(1);
                gws.put(0, nextPow2(n));
                int enq = clEnqueueNDRangeKernel(dev.queue(), kernel, 1, (PointerBuffer) null,
                        gws, (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null);
                MemoryUtil.memFree(gws);
                if (enq != CL_SUCCESS) {
                    LOGGER.warn("[W-GPU biomas] enqueue fallo (err={})", enq);
                    return null;
                }
                clFinish(dev.queue());
                ByteBuffer outRaw = org.lwjgl.BufferUtils.createByteBuffer(n * 2);
                if (clEnqueueReadBuffer(dev.queue(), bufOut, true, 0, outRaw,
                        (PointerBuffer) null, (PointerBuffer) null) != CL_SUCCESS) {
                    return null;
                }
                ShortBuffer sb = outRaw.asShortBuffer();
                int[] out = new int[n];
                for (int i = 0; i < n; i++) {
                    out[i] = sb.get(i) & 0xFFFF;
                }
                return out;
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU biomas] seleccionar fallo: {}", t.toString());
                return null;
            } finally {
                if (bufQ != 0) {
                    clReleaseMemObject(bufQ);
                }
                if (bufOut != 0) {
                    clReleaseMemObject(bufOut);
                }
            }
        }
    }

    /** gws potencia de 2 (lws lo elige el driver en este kernel de scan: sin landmine #13 de
     *  celdas pequenas - aqui NO hay gws % lws fijo, lws=null a proposito hasta el bench). */
    private static int nextPow2(int v) {
        int p = 1;
        while (p < v) {
            p <<= 1;
        }
        return p;
    }

    /** Las 6 funciones del router, en el ORDEN de las dimensiones de la replica (t,h,c,e,d,w). */
    public static List<DensityFunction> funcionesClima(NoiseRouter router) {
        List<DensityFunction> seis = new ArrayList<>(6);
        seis.add(router.temperature());
        seis.add(router.vegetation());   // = humidity
        seis.add(router.continents());   // = continentalness
        seis.add(router.erosion());
        seis.add(router.depth());
        seis.add(router.ridges());       // = weirdness
        return seis;
    }
}
