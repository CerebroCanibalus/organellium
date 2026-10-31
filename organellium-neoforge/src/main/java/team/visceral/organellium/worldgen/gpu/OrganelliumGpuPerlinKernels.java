// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.opencl.CL12.*;
import static org.lwjgl.system.MemoryUtil.*;

/**
 * [DELTA] W-GPU G3a: driver del kernel PerlinNoise (octavas) FP64 bit-exacto.
 *
 * <p>Extrae por reflection el estado de PerlinNoise vanilla (noiseLevels,
 * amplitudes, factores) y lo empaqueta una vez por instancia.
 * La GPU es función pura: coordenadas -> doubles. Fallback null si falla.
 */
public final class OrganelliumGpuPerlinKernels {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    private static final String KERNEL_RESOURCE = "/assets/organellium/gpu/perlin_noise.cl";

    private static volatile long cachedProgram = 0;
    private static volatile boolean buildFailed = false;

    // Reflection cache (estático — las clases MC son únicas por JVM).
    private static Field fNoiseLevels;
    private static Field fAmplitudes;
    private static Field fLowIn;
    private static Field fLowVal;
    private static Field fImprovedPerm;

    public static final AtomicLong evalCalls = new AtomicLong();
    public static final AtomicLong evalSamples = new AtomicLong();

    /**
     * [DELTA] (2026-10-30) CONTADORES DE HANDLES NATIVOS (gate de fuga).
     *
     * <p>POR QUE: `leak_probe.ps1` solo ve bytes privados del proceso; un handle OpenCL sin liberar
     * no aparece ni como CPU ni como heap, asi que el sintoma ("priv sube, heap estable") no se
     * puede atribuir a nada. Y el censo estatico tampoco vale: contar 7 `clCreateBuffer` frente a
     * 1 `clReleaseMemObject` cuenta LINEAS, no handles vivos (la liberacion esta en `releaseAll`,
     * un solo sitio que suelta siete). Estos dos contadores son la unica forma de afirmar
     * `creados == liberados` en la corrida siguiente. (o_-)
     *
     * <p>QUE CUENTA: buffers, kernels y programas creados/liberados por ESTA clase (solo handles
     * no nulos). El programa compilado vive cacheado a proposito (`cachedProgram`), asi que la
     * diferencia legitima y acotada es exactamente 1.
     */
    public static final AtomicLong creados = new AtomicLong();
    public static final AtomicLong liberados = new AtomicLong();

    private OrganelliumGpuPerlinKernels() {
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

    /** Cadencia del aviso de handles (no se publica una linea por evaluacion). (o_-) */
    private static final AtomicLong avisosSonda = new AtomicLong();

    /**
     * [DELTA] (2026-10-30) Sonda de handles para el censo de fuga.
     *
     * <p>LECTURA: `vivos` debe quedar en **1** (el programa cacheado). Si sube con el tiempo, hay
     * un handle que no se suelta; si es estable y `priv` sigue subiendo, lo que crece es otra cosa
     * (los `ByteBuffer` de host son `allocateDirect`: los cobra el GC, no `memFree`). (o_-)
     */
    public static String sonda() {
        return "handles creados=" + creados.get() + " liberados=" + liberados.get()
                + " vivos=" + (creados.get() - liberados.get());
    }

    /** Estado empaquetado de un PerlinNoise vanilla. */
    record PackedState(int numLevels, byte[] perms, double[] oxys, double[] amps,
                       double lowIn, double lowVal) {
    }

    public static double[] evalPerlin(net.minecraft.world.level.levelgen.synth.PerlinNoise noise,
                                      double[] xs, double[] ys, double[] zs) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable() || buildFailed) return null;

        long program = program(dev);
        if (program == 0) return null;

        PackedState st = pack(noise);
        if (st == null) return null;

        int n = xs.length;
        IntBuffer bErr = BufferUtils.createIntBuffer(1);
        ByteBuffer xBuf = toBuffer(xs);
        ByteBuffer yBuf = toBuffer(ys);
        ByteBuffer zBuf = toBuffer(zs);
        ByteBuffer pBuf = BufferUtils.createByteBuffer(st.perms.length).put(st.perms).flip();
        ByteBuffer oBuf = toBuffer(st.oxys);
        ByteBuffer aBuf = toBuffer(st.amps);

        long bufX = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, xBuf, bErr));
        long bufY = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, yBuf, bErr));
        long bufZ = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, zBuf, bErr));
        long bufP = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, pBuf, bErr));
        long bufO = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, oBuf, bErr));
        long bufA = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, aBuf, bErr));
        long bufOut = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY, (long) n * 8L, bErr));
        if (bufX == 0 || bufY == 0 || bufZ == 0 || bufP == 0 || bufO == 0 || bufA == 0
                || bufOut == 0 || bErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU perlin] createBuffer fallo (err={})", bErr.get(0));
            releaseAll(bufX, bufY, bufZ, bufP, bufO, bufA, bufOut);
            return null;
        }

        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = anotarCreado(clCreateKernel(program, "perlin_noise", kErr));
        if (kern == 0 || kErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU perlin] createKernel fallo (err={})", kErr.get(0));
            releaseAll(bufX, bufY, bufZ, bufP, bufO, bufA, bufOut);
            soltarKernel(kern);   // [DELTA] (2026-10-30) handle no nulo con error: antes se perdia (o_-)
            return null;
        }

        try {
            clSetKernelArg1p(kern, 0, bufX);
            clSetKernelArg1p(kern, 1, bufY);
            clSetKernelArg1p(kern, 2, bufZ);
            clSetKernelArg1p(kern, 3, bufP);
            clSetKernelArg1p(kern, 4, bufO);
            clSetKernelArg1p(kern, 5, bufA);
            clSetKernelArg1d(kern, 6, st.lowIn);
            clSetKernelArg1d(kern, 7, st.lowVal);
            clSetKernelArg1i(kern, 8, st.numLevels);
            clSetKernelArg1p(kern, 9, bufOut);
            clSetKernelArg1i(kern, 10, n);

            PointerBuffer gws = memCallocPointer(1);
            gws.put(0, nextPow2(n));
            int err;
            try {
                err = clEnqueueNDRangeKernel(dev.queue(), kern, 1, (PointerBuffer) null,
                        gws, (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null);
            } finally {
                // [DELTA] (2026-10-30) `gws` es memoria NATIVA de LWJGL (`memCallocPointer`), no la
                // recoge el GC: si el encolado lanzaba, el `memFree` de abajo no se ejecutaba y
                // quedaban 16 B por fallo. Con un driver que devuelve -36 en rafaga eso es una
                // fuga sin techo. (o_-)
                memFree(gws);
            }
            if (err != CL_SUCCESS) throw new IllegalStateException("NDRange err=" + err);
            err = clFinish(dev.queue());
            if (err != CL_SUCCESS) throw new IllegalStateException("finish err=" + err);

            ByteBuffer outBuf = BufferUtils.createByteBuffer(n * 8);
            err = clEnqueueReadBuffer(dev.queue(), bufOut, true, 0, outBuf,
                    (PointerBuffer) null, (PointerBuffer) null);
            if (err != CL_SUCCESS) throw new IllegalStateException("read err=" + err);
            DoubleBuffer fb = outBuf.asDoubleBuffer();
            double[] result = new double[n];
            fb.get(result);

            evalCalls.incrementAndGet();
            evalSamples.addAndGet(n);
            return result;
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU perlin] evaluacion fallo (fallback Java): {}", t.toString());
            return null;
        } finally {
            soltarKernel(kern);
            releaseAll(bufX, bufY, bufZ, bufP, bufO, bufA, bufOut);
            // [DELTA] (2026-10-30) La sonda se publica DESPUES de soltar: publicarla en el camino de
            // exito diria "vivos=8" siempre y el gate mentiria. (o_-)
            if ((avisosSonda.incrementAndGet() & 63L) == 0L) {
                LOGGER.info("[W-GPU perlin] {}", sonda());
            }
        }
    }

    // ---------- empaquetado ----------

    private static PackedState pack(net.minecraft.world.level.levelgen.synth.PerlinNoise noise) {
        try {
            if (fNoiseLevels == null) {
                Class<?> c = net.minecraft.world.level.levelgen.synth.PerlinNoise.class;
                fNoiseLevels = c.getDeclaredField("noiseLevels");
                fAmplitudes = c.getDeclaredField("amplitudes");
                fLowIn = c.getDeclaredField("lowestFreqInputFactor");
                fLowVal = c.getDeclaredField("lowestFreqValueFactor");
                fNoiseLevels.setAccessible(true);
                fAmplitudes.setAccessible(true);
                fLowIn.setAccessible(true);
                fLowVal.setAccessible(true);
                fImprovedPerm = net.minecraft.world.level.levelgen.synth.ImprovedNoise.class
                        .getDeclaredField("p");
                fImprovedPerm.setAccessible(true);
            }
            Object levelsObj = fNoiseLevels.get(noise);
            var levels = (net.minecraft.world.level.levelgen.synth.ImprovedNoise[]) levelsObj;
            it.unimi.dsi.fastutil.doubles.DoubleList amps =
                    (it.unimi.dsi.fastutil.doubles.DoubleList) fAmplitudes.get(noise);
            double lowIn = (double) fLowIn.get(noise);
            double lowVal = (double) fLowVal.get(noise);

            int numLevels = levels.length;
            byte[] perms = new byte[numLevels * 256];
            double[] oxys = new double[numLevels * 3];
            double[] ampArr = new double[numLevels];
            for (int i = 0; i < numLevels; i++) {
                ampArr[i] = amps.getDouble(i);
                var in = levels[i];
                if (in == null) continue; // vanilla: null == amplitud 0, kernel la salta igual
                byte[] p = (byte[]) fImprovedPerm.get(in);
                System.arraycopy(p, 0, perms, i * 256, 256);
                oxys[i * 3 + 0] = in.xo;
                oxys[i * 3 + 1] = in.yo;
                oxys[i * 3 + 2] = in.zo;
            }
            return new PackedState(numLevels, perms, oxys, ampArr, lowIn, lowVal);
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU perlin] empaquetado fallo: {}", t.toString());
            return null;
        }
    }

    private static void releaseAll(long... bufs) {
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
        // [DELTA] (2026-10-30) El handle vive FUERA del `try`: el `catch (Throwable)` de abajo no
        // veia el `prog` local y cualquier fallo posterior a `clCreateProgramWithSource` (p. ej. el
        // `memCallocPointer` del device buffer) dejaba el programa sin soltar. (o_-)
        long prog = 0;
        try (var in = OrganelliumGpuPerlinKernels.class.getResourceAsStream(KERNEL_RESOURCE)) {
            if (in == null) {
                LOGGER.error("[W-GPU perlin] recurso {} no encontrado", KERNEL_RESOURCE);
                buildFailed = true;
                return 0;
            }
            String src = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            IntBuffer sErr = BufferUtils.createIntBuffer(1);
            prog = anotarCreado(clCreateProgramWithSource(dev.context(), new CharSequence[]{src}, sErr));
            if (prog == 0 || sErr.get(0) != CL_SUCCESS) {
                LOGGER.error("[W-GPU perlin] createProgramWithSource fallo (err={})", sErr.get(0));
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
            LOGGER.info("[W-GPU perlin] programa octavas compilado OK");
            return prog;
        } catch (Throwable t) {
            // [DELTA] (2026-10-30) Si el fallo es DESPUES de crear el programa, el handle fugaba:
            // un build roto por driver dejaba un `cl_program` vivo por intento. (x_x)
            if (prog != 0 && prog != cachedProgram) {
                soltarPrograma(prog);
            }
            LOGGER.error("[W-GPU perlin] carga/compilacion fallo: {}", t.toString());
            buildFailed = true;
            return 0;
        }
    }
}
