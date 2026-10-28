// [DELTA] (2026-10-27) CARVERS/G1 - HOST del kernel de enumeracion (carve.cl).
//
// Contrato: `grafos(...)` devuelve, por chunk, EXACTAMENTE el mismo long[] que
// `CarveGraph.posiciones(...)` (mismo orden). Si la GPU no esta, el programa no compila o un
// chunk desborda su capacidad, devuelve null (o el slot a null) y el llamador usa la CPU: nunca
// se entrega geometria a medias.
//
// La caminata (RNG) NO se hace aqui: el llamador pasa los elipsoides ya caminados. Esa es la
// razon de que la paridad sea exacta y de que este fichero no toque ni un sorteo. (o_O)
package team.visceral.organellium.worldgen.carver;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.system.MemoryUtil.memCallocPointer;
import static org.lwjgl.system.MemoryUtil.memFree;

public final class CarveGpu {

    /** Bandera del experimento (ambas zonas del kts; default OFF). (o_-) */
    public static final String FLAG = "organellium.gpu.carvers";

    private static final String KERNEL = "/assets/organellium/gpu/carve.cl";

    /**
     * Capacidad por chunk. NO es el maximo teorico (98304): medido 28/10, reservar eso por chunk
     * son 786 KB de buffer + 786 KB de readback POR CHUNK (625 chunks = ~1 GB de trafico, tasa
     * 10,6 ch/s). Un chunk tallado suele producir cientos de posiciones; 16k es holgado y si se
     * desborda se cae a CPU y se cuenta. (x_x)
     */
    public static final int CAP = 16384;

    public static final AtomicLong LOTES = new AtomicLong();
    public static final AtomicLong CHUNKS = new AtomicLong();
    public static final AtomicLong CAIDAS = new AtomicLong();
    public static final AtomicLong DESBORDES = new AtomicLong();

    private static volatile long programa;
    private static volatile boolean roto;

    private CarveGpu() {
    }

    public static boolean encendido() {
        return Boolean.getBoolean(FLAG);
    }

    public static boolean disponible() {
        return encendido() && !roto && OrganelliumGpuDevice.get().isAvailable();
    }

    /**
     * Enumeracion en GPU.
     *
     * @param elipsoides array plano (CAMPOS doubles por elipsoide, en ORDEN global)
     * @param rango      [inicio, fin) por chunk (2 ints por chunk)
     * @param coords     chunkX, chunkZ por chunk
     * @return un long[] por chunk (en orden de vanilla), o null si la GPU no puede
     */
    public static long[][] grafos(double[] elipsoides, double[] anchuras, int[] rango,
                                  int[] coords, int minY, int genDepth) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable() || roto) {
            return null;
        }
        int nChunks = coords.length / 2;
        if (nChunks == 0) {
            return new long[0][];
        }
        long prog = programa(dev);
        if (prog == 0) {
            return null;
        }

        IntBuffer err = BufferUtils.createIntBuffer(1);
        if (anchuras.length == 0) {
            anchuras = new double[]{1.0}; // buffer no vacio: OpenCL no admite tamano 0 (o_-)
        }
        ByteBuffer bAnch = BufferUtils.createByteBuffer(anchuras.length * 8);
        bAnch.asDoubleBuffer().put(anchuras);
        ByteBuffer bElip = BufferUtils.createByteBuffer(elipsoides.length * 8);
        bElip.asDoubleBuffer().put(elipsoides);
        ByteBuffer bRango = BufferUtils.createByteBuffer(rango.length * 4);
        bRango.asIntBuffer().put(rango);
        ByteBuffer bCoords = BufferUtils.createByteBuffer(coords.length * 4);
        bCoords.asIntBuffer().put(coords);

        long bufElip = 0;
        long bufAnch = 0;
        long bufRango = 0;
        long bufCoords = 0;
        long bufOut = 0;
        long bufCount = 0;
        long kern = 0;
        try {
            bufAnch = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR,
                    bAnch, err);
            bufElip = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR,
                    bElip, err);
            bufRango = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR,
                    bRango, err);
            bufCoords = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR,
                    bCoords, err);
            bufOut = clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY,
                    (long) nChunks * CAP * 8L, err);
            bufCount = clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY, (long) nChunks * 4L, err);
            if (bufAnch == 0 || bufElip == 0 || bufRango == 0 || bufCoords == 0 || bufOut == 0 || bufCount == 0
                    || err.get(0) != CL_SUCCESS) {
                CAIDAS.incrementAndGet();
                return null;
            }

            IntBuffer kErr = BufferUtils.createIntBuffer(1);
            long k = clCreateKernel(prog, "carve", kErr);
            if (k == 0 || kErr.get(0) != CL_SUCCESS) {
                roto = true;
                CAIDAS.incrementAndGet();
                return null;
            }
            kern = k;
            clSetKernelArg1p(k, 0, bufElip);
            clSetKernelArg1p(k, 1, bufAnch);
            clSetKernelArg1p(k, 2, bufRango);
            clSetKernelArg1p(k, 3, bufCoords);
            clSetKernelArg1p(k, 4, bufOut);
            clSetKernelArg1p(k, 5, bufCount);
            clSetKernelArg1i(k, 6, CAP);
            clSetKernelArg1i(k, 7, minY);
            clSetKernelArg1i(k, 8, genDepth);
            return lanzar(dev, k, nChunks, bufOut, bufCount);
        } catch (Throwable t) {
            roto = true;
            CAIDAS.incrementAndGet();
            return null;
        } finally {
            if (kern != 0) {
                clReleaseKernel(kern);
            }
            for (long b : new long[]{bufAnch, bufElip, bufRango, bufCoords, bufOut, bufCount}) {
                if (b != 0) {
                    clReleaseMemObject(b);
                }
            }
        }
    }

    private static long[][] lanzar(OrganelliumGpuDevice dev, long kern, int nChunks, long bufOut,
                                   long bufCount) {
        PointerBuffer gws = memCallocPointer(1);
        gws.put(0, nChunks);
        int e = clEnqueueNDRangeKernel(dev.queue(), kern, 1, (PointerBuffer) null, gws,
                (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null);
        memFree(gws);
        if (e != CL_SUCCESS) {
            roto = true;
            CAIDAS.incrementAndGet();
            return null;
        }
        if (clFinish(dev.queue()) != CL_SUCCESS) {
            roto = true;
            CAIDAS.incrementAndGet();
            return null;
        }

        ByteBuffer bCount = BufferUtils.createByteBuffer(nChunks * 4);
        if (clEnqueueReadBuffer(dev.queue(), bufCount, true, 0, bCount, (PointerBuffer) null,
                (PointerBuffer) null) != CL_SUCCESS) {
            roto = true;
            CAIDAS.incrementAndGet();
            return null;
        }
        IntBuffer counts = bCount.asIntBuffer();
        int total = 0;
        for (int i = 0; i < nChunks; i++) {
            int c = counts.get(i);
            if (c > CAP || c < 0) {
                DESBORDES.incrementAndGet();
                return null; // un solo desbordamiento invalida el lote (x_x)
            }
            total += c;
        }

        long[][] salida = new long[nChunks][];
        for (int i = 0; i < nChunks; i++) {
            int c = counts.get(i);
            long[] chunk = new long[c];
            if (c > 0) {
                // Solo se copian los c longs usados del slot i: el resto del buffer no se toca.
                ByteBuffer trozo = BufferUtils.createByteBuffer(c * 8);
                if (clEnqueueReadBuffer(dev.queue(), bufOut, true, (long) i * CAP * 8L, trozo,
                        (PointerBuffer) null, (PointerBuffer) null) != CL_SUCCESS) {
                    roto = true;
                    CAIDAS.incrementAndGet();
                    return null;
                }
                trozo.asLongBuffer().get(chunk);
            }
            salida[i] = chunk;
        }
        LOTES.incrementAndGet();
        CHUNKS.addAndGet(nChunks);
        return salida;
    }

    private static synchronized long programa(OrganelliumGpuDevice dev) {
        if (programa != 0) {
            return programa;
        }
        if (roto) {
            return 0;
        }
        try (var in = CarveGpu.class.getResourceAsStream(KERNEL)) {
            if (in == null) {
                roto = true;
                return 0;
            }
            String src = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            IntBuffer err = BufferUtils.createIntBuffer(1);
            long p = clCreateProgramWithSource(dev.context(), new CharSequence[]{src}, err);
            if (p == 0 || err.get(0) != CL_SUCCESS) {
                roto = true;
                return 0;
            }
            PointerBuffer devs = memCallocPointer(1);
            devs.put(0, dev.device());
            int build = clBuildProgram(p, devs, "", null, 0);
            memFree(devs);
            if (build != CL_SUCCESS) {
                // Sin el log de build esto se depura a ciegas: se imprime el error del driver. (x_x)
                System.err.println("[carversGpu] clBuildProgram fallo err=" + build
                        + " log=" + logBuild(p, dev.device()));
                roto = true;
                return 0;
            }
            programa = p;
            return p;
        } catch (Throwable t) {
            roto = true;
            return 0;
        }
    }

    /** Log del compilador de kernels (diagnostico de build). (o_-) */
    private static String logBuild(long programa, long device) {
        try {
            org.lwjgl.PointerBuffer tam = org.lwjgl.BufferUtils.createPointerBuffer(1);
            if (org.lwjgl.opencl.CL10.clGetProgramBuildInfo(programa, device,
                    org.lwjgl.opencl.CL10.CL_PROGRAM_BUILD_LOG, (java.nio.ByteBuffer) null, tam)
                    != org.lwjgl.opencl.CL10.CL_SUCCESS) {
                return "(sin log)";
            }
            int bytes = (int) tam.get(0);
            java.nio.ByteBuffer buf = org.lwjgl.BufferUtils.createByteBuffer(Math.max(bytes, 1));
            if (org.lwjgl.opencl.CL10.clGetProgramBuildInfo(programa, device,
                    org.lwjgl.opencl.CL10.CL_PROGRAM_BUILD_LOG, buf, null)
                    != org.lwjgl.opencl.CL10.CL_SUCCESS) {
                return "(sin log)";
            }
            byte[] b = new byte[buf.remaining()];
            buf.get(b);
            return new String(b, java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return "(log ilegible: " + t + ")";
        }
    }

    public static String resumen() {
        return "carversGpu lotes=" + LOTES.get() + " chunks=" + CHUNKS.get() + " caidas="
                + CAIDAS.get() + " desbordes=" + DESBORDES.get();
    }
}