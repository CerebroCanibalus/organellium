package team.visceral.organellium.impl.server.gpu;

import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.opencl.CL12.*;
import static org.lwjgl.system.MemoryUtil.*;

/**
 * [DELTA] W-GPU G3b-0: driver de Ã¡rboles DF compilados a CL.
 * EvalÃºa el MISMO Ã¡rbol compilado sobre arrays de coordenadas de bloque (int).
 */
public final class OrganelliumGpuDfKernels {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    private static volatile long cachedProgram = 0;
    private static volatile String cachedSourceKey = "";
    private static final AtomicBoolean buildFailed = new AtomicBoolean(false);

    private static Method mHolderNoiseParams;

    public static final AtomicLong evalCalls = new AtomicLong();
    public static final AtomicLong evalSamples = new AtomicLong();

    private OrganelliumGpuDfKernels() {
    }

    /**
     * EvalÃºa un Ã¡rbol compilado. Retorna null si la GPU no estÃ¡ disponible o falla
     * (el llamador cae al path Java).
     */
    public static double[] evalTree(OrganelliumDfClCompiler.Compiled tree,
                                    int[] xs, int[] ys, int[] zs) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable() || buildFailed.get()) return null;

        long program = program(dev, tree.kernelSource);
        if (program == 0) return null;

        int n = xs.length;
        IntBuffer bErr = BufferUtils.createIntBuffer(1);

        ByteBuffer xBuf = BufferUtils.createByteBuffer(n * 4);
        ByteBuffer yBuf = BufferUtils.createByteBuffer(n * 4);
        ByteBuffer zBuf = BufferUtils.createByteBuffer(n * 4);
        xBuf.asIntBuffer().put(xs);
        yBuf.asIntBuffer().put(ys);
        zBuf.asIntBuffer().put(zs);

        ByteBuffer pBuf = BufferUtils.createByteBuffer(Math.max(256, tree.perms.length)).put(tree.perms).flip();
        ByteBuffer oBuf = toDoubleBuffer(tree.oxys);
        ByteBuffer aBuf = toDoubleBuffer(tree.amps);
        ByteBuffer lBuf = toDoubleBuffer(tree.leafParams);

        long bufX = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, xBuf, bErr);
        long bufY = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, yBuf, bErr);
        long bufZ = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, zBuf, bErr);
        long bufP = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, pBuf, bErr);
        long bufO = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, oBuf, bErr);
        long bufA = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, aBuf, bErr);
        long bufL = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, lBuf, bErr);
        long bufOut = clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY, (long) n * 8L, bErr);
        if (bufX == 0 || bufY == 0 || bufZ == 0 || bufP == 0 || bufO == 0 || bufA == 0
                || bufL == 0 || bufOut == 0 || bErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU dfcl] createBuffer fallo (err={})", bErr.get(0));
            releaseAll(bufX, bufY, bufZ, bufP, bufO, bufA, bufL, bufOut);
            return null;
        }

        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = clCreateKernel(program, "df_eval", kErr);
        if (kern == 0 || kErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU dfcl] createKernel fallo (err={})", kErr.get(0));
            releaseAll(bufX, bufY, bufZ, bufP, bufO, bufA, bufL, bufOut);
            return null;
        }

        try {
            clSetKernelArg1p(kern, 0, bufX);
            clSetKernelArg1p(kern, 1, bufY);
            clSetKernelArg1p(kern, 2, bufZ);
            clSetKernelArg1p(kern, 3, bufP);
            clSetKernelArg1p(kern, 4, bufO);
            clSetKernelArg1p(kern, 5, bufA);
            clSetKernelArg1p(kern, 6, bufL);
            clSetKernelArg1p(kern, 7, bufOut);
            clSetKernelArg1i(kern, 8, n);

            PointerBuffer gws = memCallocPointer(1);
            gws.put(0, nextPow2(n));
            check(clEnqueueNDRangeKernel(dev.queue(), kern, 1, (PointerBuffer) null,
                    gws, (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null), "NDRange");
            memFree(gws);
            check(clFinish(dev.queue()), "finish");
            ByteBuffer outBuf = BufferUtils.createByteBuffer(n * 8);
            check(clEnqueueReadBuffer(dev.queue(), bufOut, true, 0, outBuf,
                    (PointerBuffer) null, (PointerBuffer) null), "read");
            DoubleBuffer fb = outBuf.asDoubleBuffer();
            double[] result = new double[n];
            fb.get(result);

            evalCalls.incrementAndGet();
            evalSamples.addAndGet(n);
            return result;
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU dfcl] evaluacion fallo (fallback Java): {}", t.toString());
            return null;
        } finally {
            clReleaseKernel(kern);
            releaseAll(bufX, bufY, bufZ, bufP, bufO, bufA, bufL, bufOut);
        }
    }

    /** Extrae los NoiseParameters de un NoiseHolder (para construir hojas en tests). */
    public static Object holderParams(Object noiseHolder) throws Exception {
        if (mHolderNoiseParams == null) {
            mHolderNoiseParams = noiseHolder.getClass().getMethod("noiseData");
        }
        return mHolderNoiseParams.invoke(noiseHolder);
    }

    private static void check(int err, String what) {
        if (err != CL_SUCCESS) throw new IllegalStateException("OpenCL " + what + " err=" + err);
    }

    private static void releaseAll(long... bufs) {
        for (long b : bufs) {
            if (b != 0) clReleaseMemObject(b);
        }
    }

    private static ByteBuffer toDoubleBuffer(double[] arr) {
        ByteBuffer bb = BufferUtils.createByteBuffer(arr.length * 8);
        bb.asDoubleBuffer().put(arr);
        return bb;
    }

    private static int nextPow2(int v) {
        int p = 1;
        while (p < v) p <<= 1;
        return Math.max(p, 1);
    }

    private static synchronized long program(OrganelliumGpuDevice dev, String source) {
        // Cache por fuente: Ã¡rboles distintos generan kernels distintos.
        if (cachedProgram != 0 && cachedSourceKey.equals(source)) return cachedProgram;
        if (buildFailed.get()) return 0;
        try {
            IntBuffer sErr = BufferUtils.createIntBuffer(1);
            long prog = clCreateProgramWithSource(dev.context(), new CharSequence[]{source}, sErr);
            if (prog == 0 || sErr.get(0) != CL_SUCCESS) {
                LOGGER.error("[W-GPU dfcl] createProgramWithSource fallo (err={})", sErr.get(0));
                buildFailed.set(true);
                return 0;
            }
            PointerBuffer devBuf = memCallocPointer(1);
            devBuf.put(0, dev.device());
            // FIX 1-ULP: la division float en OpenCL NO esta garantizada correctly-rounded
            // sin este flag (spec permite ~2.5 ulp si no). La spline divide (f-l1)/(l2-l1).
            int buildErr = clBuildProgram(prog, devBuf,
                    "-cl-fp32-correctly-rounded-divide-sqrt -cl-opt-disable", null, 0);
            memFree(devBuf);
            if (buildErr != CL_SUCCESS) {
                dev.logBuildError(prog, buildErr);
                clReleaseProgram(prog);
                buildFailed.set(true);
                return 0;
            }
            if (cachedProgram != 0) clReleaseProgram(cachedProgram);
            cachedProgram = prog;
            cachedSourceKey = source;
            LOGGER.info("[W-GPU dfcl] programa arbol compilado OK ({} chars)", source.length());
            return prog;
        } catch (Throwable t) {
            LOGGER.error("[W-GPU dfcl] carga/compilacion fallo: {}", t.toString());
            buildFailed.set(true);
            return 0;
        }
    }
}
