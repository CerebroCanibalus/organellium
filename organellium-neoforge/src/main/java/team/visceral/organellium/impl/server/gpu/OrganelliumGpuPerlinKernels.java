// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.gpu;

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

    private OrganelliumGpuPerlinKernels() {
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

        long bufX = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, xBuf, bErr);
        long bufY = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, yBuf, bErr);
        long bufZ = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, zBuf, bErr);
        long bufP = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, pBuf, bErr);
        long bufO = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, oBuf, bErr);
        long bufA = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, aBuf, bErr);
        long bufOut = clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY, (long) n * 8L, bErr);
        if (bufX == 0 || bufY == 0 || bufZ == 0 || bufP == 0 || bufO == 0 || bufA == 0
                || bufOut == 0 || bErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU perlin] createBuffer fallo (err={})", bErr.get(0));
            releaseAll(bufX, bufY, bufZ, bufP, bufO, bufA, bufOut);
            return null;
        }

        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = clCreateKernel(program, "perlin_noise", kErr);
        if (kern == 0 || kErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU perlin] createKernel fallo (err={})", kErr.get(0));
            releaseAll(bufX, bufY, bufZ, bufP, bufO, bufA, bufOut);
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
            int err = clEnqueueNDRangeKernel(dev.queue(), kern, 1, (PointerBuffer) null,
                    gws, (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null);
            if (err != CL_SUCCESS) throw new IllegalStateException("NDRange err=" + err);
            err = clFinish(dev.queue());
            if (err != CL_SUCCESS) throw new IllegalStateException("finish err=" + err);
            memFree(gws);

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
            clReleaseKernel(kern);
            releaseAll(bufX, bufY, bufZ, bufP, bufO, bufA, bufOut);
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
            if (b != 0) clReleaseMemObject(b);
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
        try (var in = OrganelliumGpuPerlinKernels.class.getResourceAsStream(KERNEL_RESOURCE)) {
            if (in == null) {
                LOGGER.error("[W-GPU perlin] recurso {} no encontrado", KERNEL_RESOURCE);
                buildFailed = true;
                return 0;
            }
            String src = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            IntBuffer sErr = BufferUtils.createIntBuffer(1);
            long prog = clCreateProgramWithSource(dev.context(), new CharSequence[]{src}, sErr);
            if (prog == 0 || sErr.get(0) != CL_SUCCESS) {
                LOGGER.error("[W-GPU perlin] createProgramWithSource fallo (err={})", sErr.get(0));
                buildFailed = true;
                return 0;
            }
            PointerBuffer devBuf = memCallocPointer(1);
            devBuf.put(0, dev.device());
            int buildErr = clBuildProgram(prog, devBuf, "", null, 0);
            memFree(devBuf);
            if (buildErr != CL_SUCCESS) {
                dev.logBuildError(prog, buildErr);
                clReleaseProgram(prog);
                buildFailed = true;
                return 0;
            }
            cachedProgram = prog;
            LOGGER.info("[W-GPU perlin] programa octavas compilado OK");
            return prog;
        } catch (Throwable t) {
            LOGGER.error("[W-GPU perlin] carga/compilacion fallo: {}", t.toString());
            buildFailed = true;
            return 0;
        }
    }
}
