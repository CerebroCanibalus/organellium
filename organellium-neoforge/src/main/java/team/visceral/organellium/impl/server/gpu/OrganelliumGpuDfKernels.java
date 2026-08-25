package team.visceral.organellium.impl.server.gpu;

import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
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
            PointerBuffer devBuf = memCallocPointer(1);
            devBuf.put(0, dev.device());

            // === G5 adelantado: CACHE DE BINARIOS DE PROGRAMA (patron C2ME ShaderCacheManager) ===
            // clBuildProgram del arbol overworld tarda ~4 MINUTOS en driver NVIDIA.
            // Guardamos el binario compilado en disco; el arranque siguiente carga en ms.
            // Clave: sha256(fuente) + identidad device/driver -> invalidacion automatica
            // si cambia kernel, GPU o driver. Cualquier fallo => fallback transparente
            // a compilacion desde fuente (nunca rompe el pipeline).
            byte[] diskBin = loadCachedBinary(dev, source);
            if (diskBin != null) {
                ByteBuffer binBuf = BufferUtils.createByteBuffer(diskBin.length).put(diskBin).flip();
                IntBuffer binStatus = BufferUtils.createIntBuffer(1);
                long progBin = clCreateProgramWithBinary(dev.context(), devBuf,
                        binBuf, binStatus, sErr);
                if (progBin != 0 && sErr.get(0) == CL_SUCCESS && binStatus.get(0) == CL_BUILD_SUCCESS) {
                    // Binarios NO requieren recompilar; build vacio registra el ejecutable.
                    // OJO LWJGL: el overload CharSequence NO acepta null (value.length()).
                    // "" == sin opciones en los tres vendors.
                    int bErr = clBuildProgram(progBin, devBuf, "", null, 0);
                    if (bErr == CL_SUCCESS) {
                        memFree(devBuf);
                        if (cachedProgram != 0) clReleaseProgram(cachedProgram);
                        cachedProgram = progBin;
                        cachedSourceKey = source;
                        LOGGER.info("[W-GPU dfcl] programa arbol cargado desde CACHE DE BINARIOS ({} bytes)", diskBin.length);
                        return progBin;
                    }
                }
                if (progBin != 0) clReleaseProgram(progBin);
                memFree(binStatus);
                LOGGER.info("[W-GPU dfcl] binario en disco inutilizable; recompilando fuente");
            }
            // =====================================================================================

            long prog = clCreateProgramWithSource(dev.context(), new CharSequence[]{source}, sErr);
            if (prog == 0 || sErr.get(0) != CL_SUCCESS) {
                LOGGER.error("[W-GPU dfcl] createProgramWithSource fallo (err={})", sErr.get(0));
                buildFailed.set(true);
                memFree(devBuf);
                return 0;
            }
            // FIX 1-ULP: division float correctly-rounded (spec permite ~2.5 ulp sin el).
            // -cl-opt-disable: el optimizador NVIDIA sobre el kernel overworld (366K chars)
            // tarda >13 MINUTOS con optimizacion activa vs ~4 min sin ella. La paridad
            // bit-exacta NO cambia (correctly-rounded sigue); perf del kernel se retoca en G5.
            int buildErr = clBuildProgram(prog, devBuf,
                    "-cl-fp32-correctly-rounded-divide-sqrt -cl-opt-disable", null, 0);
            memFree(devBuf);
            if (buildErr != CL_SUCCESS) {
                dev.logBuildError(prog, buildErr);
                clReleaseProgram(prog);
                buildFailed.set(true);
                return 0;
            }
            saveCachedBinary(dev, source, prog);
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

    // ------------------------------------------------------------------
    // Cache de binarios en disco. Directorio: -Dorganellium.gpu.cacheDir
    // (default build/organellium-cl-cache relativo al CWD del proceso).
    // ------------------------------------------------------------------

    private static Path cacheDir() {
        return Paths.get(System.getProperty("organellium.gpu.cacheDir",
                "build/organellium-cl-cache"));
    }

    /** sha256 hex de un string (clave de cache). */
    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode()); // nunca deberia pasar
        }
    }

    /** Identidad device+driver para invalidar la cache al cambiar hardware/software. */
    private static String deviceIdentity(OrganelliumGpuDevice dev) {
        try {
            ByteBuffer nameB = BufferUtils.createByteBuffer(256);
            PointerBuffer ret = memCallocPointer(1);
            clGetDeviceInfo(dev.device(), CL_DEVICE_NAME, nameB, ret);
            byte[] nb = new byte[(int) ret.get(0)];
            nameB.flip().get(nb);
            memFree(ret);
            String name = new String(nb, java.nio.charset.StandardCharsets.US_ASCII).trim();

            ByteBuffer verB = BufferUtils.createByteBuffer(256);
            ret = memCallocPointer(1);
            clGetDeviceInfo(dev.device(), CL_DRIVER_VERSION, verB, ret);
            byte[] vb = new byte[(int) ret.get(0)];
            verB.flip().get(vb);
            memFree(ret);
            String ver = new String(vb, java.nio.charset.StandardCharsets.US_ASCII).trim();
            return name + "|" + ver;
        } catch (Throwable t) {
            return "unknown-device";
        }
    }

    private static byte[] loadCachedBinary(OrganelliumGpuDevice dev, String source) {
        try {
            Path f = cacheDir().resolve(
                    sha256(source + "\n" + deviceIdentity(dev)) + ".clbin");
            if (Files.isRegularFile(f)) {
                byte[] data = Files.readAllBytes(f);
                if (data.length > 0) return data;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void saveCachedBinary(OrganelliumGpuDevice dev, String source, long program) {
        long dst = 0;
        PointerBuffer ptrArray = null;
        try {
            // CL_PROGRAM_BINARY_SIZES -> PointerBuffer de N devices.
            PointerBuffer sizes = memCallocPointer(1);
            int qErr = clGetProgramInfo(program, CL_PROGRAM_BINARY_SIZES, sizes, null);
            if (qErr != CL_SUCCESS || sizes.get(0) <= 0) {
                memFree(sizes);
                return;
            }
            int size = (int) sizes.get(0);
            memFree(sizes);

            // CL_PROGRAM_BINARIES: el driver espera param_value = array de PUNTEROS
            // destino ya asignados por nosotros (unsigned char**), NO bytes directos.
            dst = nmemAllocChecked(size);
            ptrArray = memCallocPointer(1);
            ptrArray.put(0, dst);
            int gErr = clGetProgramInfo(program, CL_PROGRAM_BINARIES, ptrArray, null);
            if (gErr != CL_SUCCESS) return;

            byte[] data = new byte[size];
            memByteBuffer(dst, size).get(data);

            Path dir = cacheDir();
            Files.createDirectories(dir);
            Path f = dir.resolve(sha256(source + "\n" + deviceIdentity(dev)) + ".clbin");
            Files.write(f, data);
            LOGGER.info("[W-GPU dfcl] binario guardado en cache ({} bytes): {}", data.length, f.getFileName());
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU dfcl] fallo guardando binario (no fatal): {}", t.toString());
        } finally {
            if (dst != 0) nmemFree(dst);
            if (ptrArray != null) memFree(ptrArray);
        }
    }
}
