// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.gpu;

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

    private OrganelliumGpuNoiseKernels() {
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

        long bufX = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, xBuf, bErr);
        long bufY = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, yBuf, bErr);
        long bufZ = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, zBuf, bErr);
        long bufP = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, pBuf, bErr);
        long bufOut = clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY, (long) n * 8L, bErr);
        if (bufX == 0 || bufY == 0 || bufZ == 0 || bufP == 0 || bufOut == 0 || bErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU noise] createBuffer fallo (err={})", bErr.get(0));
            releaseBuffers(bufX, bufY, bufZ, bufP, bufOut);
            return null;
        }

        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = clCreateKernel(program, "improved_noise", kErr);
        if (kern == 0 || kErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU noise] createKernel fallo (err={})", kErr.get(0));
            releaseBuffers(bufX, bufY, bufZ, bufP, bufOut);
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
            checkErr(dev, clEnqueueNDRangeKernel(dev.queue(), kern, 1, (PointerBuffer) null,
                    gws, (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null), "NDRange");
            checkErr(dev, clFinish(dev.queue()), "finish");
            memFree(gws);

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
            clReleaseKernel(kern);
            releaseBuffers(bufX, bufY, bufZ, bufP, bufOut);
        }
    }

    private static void checkErr(OrganelliumGpuDevice dev, int err, String what) {
        if (err != CL_SUCCESS) {
            throw new IllegalStateException("OpenCL " + what + " fallo con err=" + err);
        }
    }

    private static void releaseBuffers(long... bufs) {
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
        try (var in = OrganelliumGpuNoiseKernels.class.getResourceAsStream(KERNEL_RESOURCE)) {
            if (in == null) {
                LOGGER.error("[W-GPU noise] recurso {} no encontrado", KERNEL_RESOURCE);
                buildFailed = true;
                return 0;
            }
            String src = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            IntBuffer sErr = BufferUtils.createIntBuffer(1);
            long prog = clCreateProgramWithSource(dev.context(), new CharSequence[]{src}, sErr);
            if (prog == 0 || sErr.get(0) != CL_SUCCESS) {
                LOGGER.error("[W-GPU noise] createProgramWithSource fallo (err={})", sErr.get(0));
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
            LOGGER.info("[W-GPU noise] programa ImprovedNoise compilado OK");
            return prog;
        } catch (Throwable t) {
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
