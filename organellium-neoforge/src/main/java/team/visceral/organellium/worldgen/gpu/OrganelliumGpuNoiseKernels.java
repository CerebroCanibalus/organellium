// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.opencl.CL12.*;
import static org.lwjgl.system.MemoryUtil.*;

/**
 * [DELTA] W-GPU G2: driver del kernel ImprovedNoise (FP64 bit-exacto).
 *
 * <p>La GPU es función pura (decisión D2): recibe arrays de coordenadas + tabla de
 * permutación, devuelve doubles. Cero estado de Minecraft.
 *
 * <p>Gate G2: paridad bit-exacta vs Java validada por JUnit antes de usar en worldgen.
 */
public final class OrganelliumGpuNoiseKernels {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** Fuente CL embebida en resources. */
    private static final String KERNEL_RESOURCE = "/assets/organellium/gpu/improved_noise.cl";

    private static volatile long cachedProgram = 0;
    private static volatile boolean buildFailed = false;

    // Reflection cache: campo p de ImprovedNoise es private byte[256].
    private static Field permField;

    public static final AtomicLong evalCalls = new AtomicLong();
    public static final AtomicLong evalSamples = new AtomicLong();

    /**
     * [DELTA] (2026-10-30) CONTADORES DE HANDLES NATIVOS (gate de fuga).
     *
     * <p>POR QUE: `leak_probe.ps1` solo ve bytes privados; un `cl_mem`/`cl_kernel` sin liberar no
     * aparece ni en CPU ni en heap. El censo estatico (5 `clCreateBuffer` frente a 1
     * `clReleaseMemObject`) cuenta LINEAS, no handles: la liberacion real esta en `releaseBuffers`,
     * un sitio que suelta cinco. Solo un contador de ejecucion puede afirmar `creados == liberados`. (o_-)
     *
     * <p>QUE CUENTA: buffers, kernels y programas de ESTA clase (solo handles no nulos). El
     * programa compilado vive cacheado a proposito, asi que la diferencia legitima es 1.
     */
    public static final AtomicLong creados = new AtomicLong();
    public static final AtomicLong liberados = new AtomicLong();

    private OrganelliumGpuNoiseKernels() {
    }

    /** [DELTA] (2026-10-30) Apunta un handle recien creado (0 = el driver fallo, no cuenta). (o_-) */
    private static long anotarCreado(long handle) {
        if (handle != 0) {
            creados.incrementAndGet();
        }
        return handle;
    }

    /** [DELTA] (2026-10-30) Suelta un buffer y lo apunta; un handle 0 no es un recurso. (o_-) */
    private static long soltar(long buf) {
        if (buf != 0) {
            liberados.incrementAndGet();
            clReleaseMemObject(buf);
        }
        return 0;
    }

    /** [DELTA] (2026-10-30) Suelta un kernel y lo apunta. (o_-) */
    private static long soltarKernel(long kern) {
        if (kern != 0) {
            liberados.incrementAndGet();
            clReleaseKernel(kern);
        }
        return 0;
    }

    /** [DELTA] (2026-10-30) Suelta un programa y lo apunta. (o_-) */
    private static long soltarPrograma(long prog) {
        if (prog != 0) {
            liberados.incrementAndGet();
            clReleaseProgram(prog);
        }
        return 0;
    }

    /** Cadencia del aviso de handles. (o_-) */
    private static final AtomicLong avisosSonda = new AtomicLong();

    /**
     * [DELTA] (2026-10-30) Sonda de handles para el censo de fuga.
     *
     * <p>LECTURA: `vivos` debe quedar en **1** (el programa cacheado). Si sube, hay un handle que no
     * se suelta; si es estable y `priv` sigue subiendo, crece otra cosa (los `ByteBuffer` de host
     * son `allocateDirect`: los cobra el GC, no `memFree`). (o_-)
     */
    public static String sonda() {
        return "handles creados=" + creados.get() + " liberados=" + liberados.get()
                + " vivos=" + (creados.get() - liberados.get());
    }

    /**
     * Evalúa ImprovedNoise vanilla sobre N puntos en la GPU.
     *
     * @return array de resultados, o null si la GPU no está disponible / falla
     *         (el llamador debe caer al path Java).
     */
    public static double[] evalImprovedNoise(net.minecraft.world.level.levelgen.synth.ImprovedNoise noise,
                                             double[] xs, double[] ys, double[] zs) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable() || buildFailed) return null;

        long program = program(dev);
        if (program == 0) return null;

        int n = xs.length;
        if (ys.length != n || zs.length != n) {
            throw new IllegalArgumentException("arrays de longitud distinta");
        }

        byte[] perm = permTable(noise);
        if (perm == null) return null;

        IntBuffer bErr = BufferUtils.createIntBuffer(1);
        ByteBuffer xBuf = toBuffer(xs);
        ByteBuffer yBuf = toBuffer(ys);
        ByteBuffer zBuf = toBuffer(zs);
        ByteBuffer pBuf = BufferUtils.createByteBuffer(256).put(perm).flip();

        long bufX = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, xBuf, bErr));
        long bufY = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, yBuf, bErr));
        long bufZ = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, zBuf, bErr));
        long bufP = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, pBuf, bErr));
        long bufOut = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY, (long) n * 8L, bErr));
        if (bufX == 0 || bufY == 0 || bufZ == 0 || bufP == 0 || bufOut == 0 || bErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU noise] createBuffer fallo (err={})", bErr.get(0));
            releaseBuffers(bufX, bufY, bufZ, bufP, bufOut);
            return null;
        }

        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = anotarCreado(clCreateKernel(program, "improved_noise", kErr));
        if (kern == 0 || kErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU noise] createKernel fallo (err={})", kErr.get(0));
            releaseBuffers(bufX, bufY, bufZ, bufP, bufOut);
            soltarKernel(kern);   // [DELTA] (2026-10-30) handle no nulo con error: antes se perdia (o_-)
            return null;
        }

        double[] result = new double[n];
        try {
            clSetKernelArg1p(kern, 0, bufX);
            clSetKernelArg1p(kern, 1, bufY);
            clSetKernelArg1p(kern, 2, bufZ);
            clSetKernelArg1p(kern, 3, bufP);
            clSetKernelArg1d(kern, 4, noise.xo);
            clSetKernelArg1d(kern, 5, noise.yo);
            clSetKernelArg1d(kern, 6, noise.zo);
            clSetKernelArg1p(kern, 7, bufOut);
            clSetKernelArg1i(kern, 8, n);

            PointerBuffer gws = memCallocPointer(1);
            gws.put(0, nextPow2(n));
            try {
                checkErr(dev, clEnqueueNDRangeKernel(dev.queue(), kern, 1, (PointerBuffer) null,
                        gws, (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null), "NDRange");
                checkErr(dev, clFinish(dev.queue()), "finish");
            } finally {
                // [DELTA] (2026-10-30) `gws` es memoria NATIVA (`memCallocPointer`): si `checkErr`
                // lanzaba, el `memFree` de antes no se ejecutaba y quedaban 16 B por fallo. (o_-)
                memFree(gws);
            }

            ByteBuffer outBuf = BufferUtils.createByteBuffer(n * 8);
            checkErr(dev, clEnqueueReadBuffer(dev.queue(), bufOut, true, 0, outBuf,
                    (PointerBuffer) null, (PointerBuffer) null), "read");
            DoubleBuffer fb = outBuf.asDoubleBuffer();
            fb.get(result);

            evalCalls.incrementAndGet();
            evalSamples.addAndGet(n);
            return result;
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU noise] evaluacion fallo (fallback Java): {}", t.toString());
            return null;
        } finally {
            soltarKernel(kern);
            releaseBuffers(bufX, bufY, bufZ, bufP, bufOut);
            // [DELTA] (2026-10-30) La sonda se publica DESPUES de soltar (publicarla en el exito
            // diria "vivos=6" siempre y el gate mentiria). (o_-)
            if ((avisosSonda.incrementAndGet() & 63L) == 0L) {
                LOGGER.info("[W-GPU noise] {}", sonda());
            }
        }
    }

    private static void checkErr(OrganelliumGpuDevice dev, int err, String what) {
        if (err != CL_SUCCESS) {
            throw new IllegalStateException("OpenCL " + what + " fallo con err=" + err);
        }
    }

    private static void releaseBuffers(long... bufs) {
        for (long b : bufs) {
            soltar(b);
        }
    }

    private static ByteBuffer toBuffer(double[] arr) {
        ByteBuffer bb = BufferUtils.createByteBuffer(arr.length * 8);
        bb.asDoubleBuffer().put(arr);
        return bb;
    }

    private static int nextPow2(int v) {
        int p = 1;
        while (p < v) p <<= 1;
        return Math.max(p, 1);
    }

    private static synchronized long program(OrganelliumGpuDevice dev) {
        if (cachedProgram != 0) return cachedProgram;
        if (buildFailed) return 0;
        // [DELTA] (2026-10-30) El handle vive FUERA del `try`: el `catch (Throwable)` no veia el
        // `prog` local y cualquier fallo posterior a `clCreateProgramWithSource` dejaba el programa
        // sin soltar (un `cl_program` vivo por intento). (o_-)
        long prog = 0;
        try (var in = OrganelliumGpuNoiseKernels.class.getResourceAsStream(KERNEL_RESOURCE)) {
            if (in == null) {
                LOGGER.error("[W-GPU noise] recurso {} no encontrado", KERNEL_RESOURCE);
                buildFailed = true;
                return 0;
            }
            String src = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            IntBuffer sErr = BufferUtils.createIntBuffer(1);
            prog = anotarCreado(clCreateProgramWithSource(dev.context(), new CharSequence[]{src}, sErr));
            if (prog == 0 || sErr.get(0) != CL_SUCCESS) {
                LOGGER.error("[W-GPU noise] createProgramWithSource fallo (err={})", sErr.get(0));
                soltarPrograma(prog);
                prog = 0;
                buildFailed = true;
                return 0;
            }
            PointerBuffer devBuf = memCallocPointer(1);
            int buildErr;
            try {
                devBuf.put(0, dev.device());
                buildErr = clBuildProgram(prog, devBuf, "", null, 0);
            } finally {
                // [DELTA] (2026-10-30) memoria nativa de LWJGL: se libera tambien si el build lanza (o_-)
                memFree(devBuf);
            }
            if (buildErr != CL_SUCCESS) {
                dev.logBuildError(prog, buildErr);
                soltarPrograma(prog);
                prog = 0;
                buildFailed = true;
                return 0;
            }
            cachedProgram = prog;
            LOGGER.info("[W-GPU noise] programa ImprovedNoise compilado OK");
            return prog;
        } catch (Throwable t) {
            // [DELTA] (2026-10-30) Si el fallo es DESPUES de crear el programa, el handle fugaba. (x_x)
            if (prog != 0 && prog != cachedProgram) {
                soltarPrograma(prog);
            }
            LOGGER.error("[W-GPU noise] carga/compilacion fallo: {}", t.toString());
            buildFailed = true;
            return 0;
        }
    }

    private static synchronized byte[] permTable(net.minecraft.world.level.levelgen.synth.ImprovedNoise noise) {
        try {
            if (permField == null) {
                permField = net.minecraft.world.level.levelgen.synth.ImprovedNoise.class
                        .getDeclaredField("p");
                permField.setAccessible(true);
            }
            return (byte[]) permField.get(noise);
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU noise] extraccion tabla permutacion fallo: {}", t.toString());
            return null;
        }
    }
}
