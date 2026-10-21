package team.visceral.organellium.gpu;

import net.minecraft.util.Mth;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C1 GATE (el coral): el {@code Mth.lerp3} de la GPU == el de vanilla, BIT A BIT.
 *
 * <p>Por que esta puerta decide el proyecto: todo el fill del coral (la medula, la corona, el
 * rinon) se apoya en la interpolacion del campo. Si la GPU interpola distinto que vanilla, el
 * terreno no es "casi el mismo": es otro mundo, y la paridad no es recuperable mas adelante.
 * Por eso la puerta es BIT-EXACTA y no "dentro de una tolerancia".
 *
 * <p>El algebra es exactamente la de vanilla ({@code Mth.lerp3} = {@code lerp(dz, lerp2(dx,dy),
 * lerp2(dx,dy))}, y {@code lerp(d,a,b) = a + d*(b-a)}), con las esquinas en el orden de
 * {@code NoiseChunk$NoiseInterpolator}: n000, n100, n010, n110, n001, n101, n011, n111.
 * La verdad esta en {@code build/_mc_src/} ({@code scripts/extract_mc_sources.py}).
 *
 * <p>Se prueba en fp64 y fp32: con {@code FP_CONTRACT OFF} y sin fast-math, la aritmetica IEEE
 * de la GPU y la de Java dan el mismo resultado bit a bit en las dos precisiones => si alguna vez
 * dejara de ser asi, el cambio es del driver, no nuestro.
 */
class Lerp3BitExactTest {

    private static final int SAMPLES = 200_000;
    /** 11 valores por muestra: dx, dy, dz + las 8 esquinas. */
    private static final int STRIDE = 11;

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    /** El kernel con EXACTAMENTE el algebra de vanilla (la misma que emite el compilador). */
    private static final String SRC_FP64 = """
            #pragma OPENCL FP_CONTRACT OFF
            static double mth_lerp(double delta, double start, double end) {
                return start + delta * (end - start);
            }
            __kernel void lerp3(__global const double *in, __global double *out, const int n) {
                int gid = get_global_id(0);
                if (gid >= n) return;
                __global const double *p = in + (long)gid * 11;
                double dx = p[0], dy = p[1], dz = p[2];
                double c0 = p[3], c1 = p[4], c2 = p[5], c3 = p[6];
                double c4 = p[7], c5 = p[8], c6 = p[9], c7 = p[10];
                double zXa = mth_lerp(dy, mth_lerp(dx, c0, c1), mth_lerp(dx, c2, c3));
                double zXb = mth_lerp(dy, mth_lerp(dx, c4, c5), mth_lerp(dx, c6, c7));
                out[gid] = mth_lerp(dz, zXa, zXb);
            }
            """;

    private static final String SRC_FP32 = """
            #pragma OPENCL FP_CONTRACT OFF
            static float mth_lerp(float delta, float start, float end) {
                return start + delta * (end - start);
            }
            __kernel void lerp3(__global const float *in, __global float *out, const int n) {
                int gid = get_global_id(0);
                if (gid >= n) return;
                __global const float *p = in + (long)gid * 11;
                float dx = p[0], dy = p[1], dz = p[2];
                float c0 = p[3], c1 = p[4], c2 = p[5], c3 = p[6];
                float c4 = p[7], c5 = p[8], c6 = p[9], c7 = p[10];
                float zXa = mth_lerp(dy, mth_lerp(dx, c0, c1), mth_lerp(dx, c2, c3));
                float zXb = mth_lerp(dy, mth_lerp(dx, c4, c5), mth_lerp(dx, c6, c7));
                out[gid] = mth_lerp(dz, zXa, zXb);
            }
            """;

    @Test
    void lerp3GpuMatchesVanillaBitExactFp64() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");
        var dev = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get();
        assertTrue(dev.runSelfTest(), "selftest del dispositivo fallo");

        // Muestras: deltas de celda reales (0..1) + esquinas con la magnitud de una densidad.
        Random rng = new Random(0xC0A1_1234L);
        double[] data = new double[SAMPLES * STRIDE];
        double[] expected = new double[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            int o = i * STRIDE;
            double dx = rng.nextInt(4) / 4.0;
            double dy = rng.nextInt(8) / 8.0;
            double dz = rng.nextInt(4) / 4.0;
            data[o] = dx;
            data[o + 1] = dy;
            data[o + 2] = dz;
            for (int k = 0; k < 8; k++) {
                double v = switch (k % 4) {
                    case 0 -> (rng.nextDouble() - 0.5) * 2.0;
                    case 1 -> (rng.nextDouble() - 0.5) * 2000.0;
                    case 2 -> (rng.nextDouble() - 0.5) * 0.02;
                    default -> rng.nextDouble() * 1e6;
                };
                data[o + 3 + k] = v;
            }
            expected[i] = Mth.lerp3(dx, dy, dz,
                    data[o + 3], data[o + 4], data[o + 5], data[o + 6],
                    data[o + 7], data[o + 8], data[o + 9], data[o + 10]);
        }

        double[] got = runFp64(dev, SRC_FP64, data, SAMPLES);
        long mismatches = 0;
        for (int i = 0; i < SAMPLES; i++) {
            if (Double.doubleToRawLongBits(got[i]) != Double.doubleToRawLongBits(expected[i])) {
                mismatches++;
            }
        }
        assertEquals(0, mismatches,
                "el lerp3 de la GPU difiere del de vanilla en " + mismatches + " de " + SAMPLES
                        + " muestras (tiene que ser 0: la puerta es bit-exacta)");
    }

    @Test
    void lerp3GpuMatchesVanillaBitExactFp32() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");
        var dev = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get();

        Random rng = new Random(0xF32_1234L);
        float[] data = new float[SAMPLES * STRIDE];
        float[] expected = new float[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            int o = i * STRIDE;
            float dx = rng.nextInt(4) / 4.0f;
            float dy = rng.nextInt(8) / 8.0f;
            float dz = rng.nextInt(4) / 4.0f;
            data[o] = dx;
            data[o + 1] = dy;
            data[o + 2] = dz;
            for (int k = 0; k < 8; k++) {
                data[o + 3 + k] = switch (k % 4) {
                    case 0 -> (rng.nextFloat() - 0.5f) * 2.0f;
                    case 1 -> (rng.nextFloat() - 0.5f) * 2000.0f;
                    case 2 -> (rng.nextFloat() - 0.5f) * 0.02f;
                    default -> rng.nextFloat() * 1e6f;
                };
            }
            expected[i] = lerp3F(dx, dy, dz,
                    data[o + 3], data[o + 4], data[o + 5], data[o + 6],
                    data[o + 7], data[o + 8], data[o + 9], data[o + 10]);
        }

        float[] got = runFp32(dev, SRC_FP32, data, SAMPLES);
        long mismatches = 0;
        for (int i = 0; i < SAMPLES; i++) {
            if (Float.floatToRawIntBits(got[i]) != Float.floatToRawIntBits(expected[i])) {
                mismatches++;
            }
        }
        assertEquals(0, mismatches,
                "el lerp3 fp32 de la GPU difiere del de vanilla en " + mismatches + " de " + SAMPLES
                        + " muestras (tiene que ser 0)");
    }

    // ---------- los dos dispatch (fp64 / fp32) ----------

    /**
     * El MISMO algebra de vanilla, pero enteramente en fp32 (que es lo que hace el coral:
     * la medula se calcula en fp32). OJO: NO es {@code (float) Mth.lerp3(...)} (esa hace la
     * interpolacion en double y luego castea => el redondeo es otro y el test miente).
     */
    private static float lerpF(float delta, float start, float end) {
        return start + delta * (end - start);
    }

    private static float lerp3F(float dx, float dy, float dz,
                                float n000, float n100, float n010, float n110,
                                float n001, float n101, float n011, float n111) {
        float zXa = lerpF(dy, lerpF(dx, n000, n100), lerpF(dx, n010, n110));
        float zXb = lerpF(dy, lerpF(dx, n001, n101), lerpF(dx, n011, n111));
        return lerpF(dz, zXa, zXb);
    }

    private static double[] runFp64(team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice dev,
                                    String src, double[] data, int n) {
        long ctx = dev.context();
        long queue = dev.queue();
        long prog = buildProgram(dev, src);
        long kern = createKernel(prog, "lerp3");

        ByteBuffer inBytes = BufferUtils.createByteBuffer(data.length * 8);
        DoubleBuffer inD = inBytes.asDoubleBuffer();
        inD.put(data);
        ByteBuffer outBytes = BufferUtils.createByteBuffer(n * 8);
        IntBuffer bErr = BufferUtils.createIntBuffer(1);
        long bufIn = CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, inBytes, bErr);
        long bufOut = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_WRITE_ONLY, (long) n * 8, bErr);
        assertTrue(bufIn != 0 && bufOut != 0 && bErr.get(0) == CL10.CL_SUCCESS, "clCreateBuffer fallo");

        CL10.clSetKernelArg1p(kern, 0, bufIn);
        CL10.clSetKernelArg1p(kern, 1, bufOut);
        // OJO: `n` es un int, NO un puntero => clSetKernelArg1i. Con 1p la GPU leia basura
        // y el kernel salia antes de calcular => 100% de mismatch.
        CL10.clSetKernelArg1i(kern, 2, n);
        dispatch(queue, kern, n);
        // Y hay que TRAER el buffer de la GPU al host: sin esto se leia el buffer local
        // (todo ceros) => 100% de mismatch.
        CL10.clEnqueueReadBuffer(queue, bufOut, true, 0L, outBytes.asDoubleBuffer(), null, null);

        double[] out = new double[n];
        outBytes.asDoubleBuffer().get(out);
        return out;
    }

    private static float[] runFp32(team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice dev,
                                   String src, float[] data, int n) {
        long ctx = dev.context();
        long queue = dev.queue();
        long prog = buildProgram(dev, src);
        long kern = createKernel(prog, "lerp3");

        ByteBuffer inBytes = BufferUtils.createByteBuffer(data.length * 4);
        FloatBuffer inF = inBytes.asFloatBuffer();
        inF.put(data);
        ByteBuffer outBytes = BufferUtils.createByteBuffer(n * 4);
        IntBuffer bErr = BufferUtils.createIntBuffer(1);
        long bufIn = CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, inBytes, bErr);
        long bufOut = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_WRITE_ONLY, (long) n * 4, bErr);
        assertTrue(bufIn != 0 && bufOut != 0 && bErr.get(0) == CL10.CL_SUCCESS, "clCreateBuffer fallo");

        CL10.clSetKernelArg1p(kern, 0, bufIn);
        CL10.clSetKernelArg1p(kern, 1, bufOut);
        CL10.clSetKernelArg1i(kern, 2, n);
        dispatch(queue, kern, n);
        // Readback (sin esto se lee el buffer local: todo ceros).
        CL10.clEnqueueReadBuffer(queue, bufOut, true, 0L, outBytes.asFloatBuffer(), null, null);

        float[] out = new float[n];
        outBytes.asFloatBuffer().get(out);
        return out;
    }

    private static long buildProgram(team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice dev,
                                     String src) {
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long prog = CL10.clCreateProgramWithSource(dev.context(), new CharSequence[]{src}, err);
        assertTrue(prog != 0 && err.get(0) == CL10.CL_SUCCESS, "createProgramWithSource fallo");
        PointerBuffer devs = MemoryUtil.memCallocPointer(1);
        devs.put(0, dev.device());
        int buildErr = CL10.clBuildProgram(prog, devs, "", null, 0);
        MemoryUtil.memFree(devs);
        if (buildErr != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clBuildProgram fallo: " + buildErr);
        }
        return prog;
    }

    private static long createKernel(long prog, String name) {
        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = CL10.clCreateKernel(prog, name, kErr);
        assertTrue(kern != 0 && kErr.get(0) == CL10.CL_SUCCESS, "clCreateKernel fallo");
        return kern;
    }

    private static void dispatch(long queue, long kern, int n) {
        PointerBuffer gws = MemoryUtil.memCallocPointer(1);
        gws.put(0, n);
        PointerBuffer lws = MemoryUtil.memCallocPointer(1);
        lws.put(0, 1);
        CL10.clEnqueueNDRangeKernel(queue, kern, 1, null, gws, lws, null, null);
        CL10.clFinish(queue);
        MemoryUtil.memFree(gws);
        MemoryUtil.memFree(lws);
    }
}
