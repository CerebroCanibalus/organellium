// [DELTA] (2026-10-28) CARVERS/G1 - HOST con RECURSOS POR HILO (landmine 19) y buffers reusados.
//
// Por que reescrito: medido el 28/10, el camino GPU daba ~59 ms POR DESPACHO. La casa ya tiene la
// ley (landmine 19): `cl_command_queue` y `cl_kernel` NO son thread-safe y hay que tenerlos POR
// HILO; y crear 6 buffers por chunk (uno de ellos de 131 KB) es pagar asignacion de driver 625
// veces. Aqui: cola `dev.colaHilo()`, kernel y buffers cacheados en un ThreadLocal que solo crece.
//
// Contrato intacto: `grafos(...)` devuelve, por chunk, el MISMO long[] que CarveGraph.posiciones.
// Si algo falla -> null y el llamador usa CPU (nunca geometria a medias). (o_O)
package team.visceral.organellium.worldgen.carver;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.system.MemoryUtil.memCallocPointer;
import static org.lwjgl.system.MemoryUtil.memFree;

public final class CarveGpu {

    public static final String FLAG = "organellium.gpu.carvers";
    private static final String KERNEL = "/assets/organellium/gpu/carve.cl";

    /** Capacidad por chunk (un chunk tallado rara vez pasa de miles; desborde -> CPU). (mu_mu) */
    public static final int CAP = 16384;

    public static final AtomicLong LOTES = new AtomicLong();
    public static final AtomicLong CHUNKS = new AtomicLong();
    public static final AtomicLong CAIDAS = new AtomicLong();
    public static final AtomicLong DESBORDES = new AtomicLong();

    private static volatile long programa;
    private static volatile boolean roto;

    /** Recursos POR HILO: cola, kernel y buffers. (landmine 19) (x_x) */
    private static final ThreadLocal<Recursos> RECURSOS = ThreadLocal.withInitial(Recursos::new);

    private CarveGpu() {
    }

    public static boolean encendido() {
        return Boolean.getBoolean(FLAG);
    }

    public static boolean disponible() {
        return encendido() && !roto && OrganelliumGpuDevice.get().isAvailable();
    }

    /** Ajusta el buffer a `bytes` (crece; nunca se encoge). (o_-) */
    private static long dimensionar(OrganelliumGpuDevice dev, long actual, long tam, long flags) {
        if (actual != 0 && tam <= Buf.tamano(actual)) {
            return actual;
        }
        if (actual != 0) {
            clReleaseMemObject(actual);
        }
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long nuevo = clCreateBuffer(dev.context(), flags, tam, err);
        if (nuevo == 0 || err.get(0) != CL_SUCCESS) {
            return 0;
        }
        Buf.anotar(nuevo, tam);
        return nuevo;
    }

    /** Tamano anotado por buffer (LWJGL no lo expone): mapa minimo. (o_-) */
    private static final class Buf {
        private static final java.util.Map<Long, Long> TAMANOS = new java.util.concurrent.ConcurrentHashMap<>();

        static void anotar(long id, long tam) {
            TAMANOS.put(id, tam);
        }

        static long tamano(long id) {
            Long t = TAMANOS.get(id);
            return t == null ? 0L : t;
        }
    }

    /** Recursos de un hilo de worldgen. (o_O) */
    private static final class Recursos {
        long cola;
        long kernel;
        long bufElip;
        long bufAnch;
        long bufRango;
        long bufCoords;
        long bufOut;
        long bufCount;
        ByteBuffer hostElip;
        ByteBuffer hostAnch;
        ByteBuffer hostRango;
        ByteBuffer hostCoords;
        ByteBuffer hostCount;
        ByteBuffer hostOut;
    }

    public static long[][] grafos(double[] elipsoides, double[] anchuras, int[] rango, int[] coords,
                                  int minY, int genDepth) {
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
        if (anchuras.length == 0) {
            anchuras = new double[]{1.0}; // OpenCL no admite buffers de tamano 0 (o_-)
        }

        Recursos r = RECURSOS.get();
        try {
            if (r.cola == 0) {
                r.cola = dev.colaHilo();
            }
            if (r.kernel == 0) {
                IntBuffer kErr = BufferUtils.createIntBuffer(1);
                long k = clCreateKernel(prog, "carve", kErr);
                if (k == 0 || kErr.get(0) != CL_SUCCESS) {
                    roto = true;
                    CAIDAS.incrementAndGet();
                    return null;
                }
                r.kernel = k;
            }

            // --- buffers (crecen, se reusan) ---
            long tamElip = (long) elipsoides.length * 8L;
            long tamAnch = (long) anchuras.length * 8L;
            long tamRango = (long) rango.length * 4L;
            long tamCoords = (long) coords.length * 4L;
            long tamOut = (long) nChunks * CAP * 8L;
            long tamCount = (long) nChunks * 4L;
            r.bufElip = dimensionar(dev, r.bufElip, tamElip, (long) CL_MEM_READ_ONLY | (long) CL_MEM_ALLOC_HOST_PTR);
            r.bufAnch = dimensionar(dev, r.bufAnch, tamAnch, (long) CL_MEM_READ_ONLY | (long) CL_MEM_ALLOC_HOST_PTR);
            r.bufRango = dimensionar(dev, r.bufRango, tamRango, (long) CL_MEM_READ_ONLY | (long) CL_MEM_ALLOC_HOST_PTR);
            r.bufCoords = dimensionar(dev, r.bufCoords, tamCoords, (long) CL_MEM_READ_ONLY | (long) CL_MEM_ALLOC_HOST_PTR);
            r.bufOut = dimensionar(dev, r.bufOut, tamOut, (long) CL_MEM_READ_WRITE);
            r.bufCount = dimensionar(dev, r.bufCount, tamCount, (long) CL_MEM_READ_WRITE);
            if (r.bufElip == 0 || r.bufAnch == 0 || r.bufRango == 0 || r.bufCoords == 0
                    || r.bufOut == 0 || r.bufCount == 0) {
                CAIDAS.incrementAndGet();
                return null;
            }

            // --- subida de argumentos (write directo, sin crear buffers) ---
            r.hostElip = subir(r.hostElip, elipsoides, tamElip);
            r.hostAnch = subir(r.hostAnch, anchuras, tamAnch);
            r.hostRango = subirInt(r.hostRango, rango, tamRango);
            r.hostCoords = subirInt(r.hostCoords, coords, tamCoords);
            if (clEnqueueWriteBuffer(r.cola, r.bufElip, true, 0, r.hostElip, (PointerBuffer) null,
                    (PointerBuffer) null) != CL_SUCCESS
                    || clEnqueueWriteBuffer(r.cola, r.bufAnch, true, 0, r.hostAnch, (PointerBuffer) null,
                    (PointerBuffer) null) != CL_SUCCESS
                    || clEnqueueWriteBuffer(r.cola, r.bufRango, true, 0, r.hostRango, (PointerBuffer) null,
                    (PointerBuffer) null) != CL_SUCCESS
                    || clEnqueueWriteBuffer(r.cola, r.bufCoords, true, 0, r.hostCoords, (PointerBuffer) null,
                    (PointerBuffer) null) != CL_SUCCESS) {
                roto = true;
                CAIDAS.incrementAndGet();
                return null;
            }

            clSetKernelArg1p(r.kernel, 0, r.bufElip);
            clSetKernelArg1p(r.kernel, 1, r.bufAnch);
            clSetKernelArg1p(r.kernel, 2, r.bufRango);
            clSetKernelArg1p(r.kernel, 3, r.bufCoords);
            clSetKernelArg1p(r.kernel, 4, r.bufOut);
            clSetKernelArg1p(r.kernel, 5, r.bufCount);
            clSetKernelArg1i(r.kernel, 6, CAP);
            clSetKernelArg1i(r.kernel, 7, minY);
            clSetKernelArg1i(r.kernel, 8, genDepth);

            PointerBuffer gws = memCallocPointer(1);
            gws.put(0, nChunks);
            int e = clEnqueueNDRangeKernel(r.cola, r.kernel, 1, (PointerBuffer) null, gws,
                    (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null);
            memFree(gws);
            if (e != CL_SUCCESS || clFinish(r.cola) != CL_SUCCESS) {
                roto = true;
                CAIDAS.incrementAndGet();
                return null;
            }

            if (r.hostCount == null || r.hostCount.capacity() < tamCount) {
                r.hostCount = BufferUtils.createByteBuffer((int) tamCount);
            }
            if (clEnqueueReadBuffer(r.cola, r.bufCount, true, 0, r.hostCount, (PointerBuffer) null,
                    (PointerBuffer) null) != CL_SUCCESS) {
                roto = true;
                CAIDAS.incrementAndGet();
                return null;
            }
            IntBuffer counts = r.hostCount.asIntBuffer();
            int total = 0;
            for (int i = 0; i < nChunks; i++) {
                int c = counts.get(i);
                if (c > CAP || c < 0) {
                    DESBORDES.incrementAndGet();
                    return null;
                }
                total += c;
            }

            long[][] salida = new long[nChunks][];
            for (int i = 0; i < nChunks; i++) {
                int c = counts.get(i);
                long[] trozo = new long[c];
                if (c > 0) {
                    ByteBuffer buf = BufferUtils.createByteBuffer(c * 8);
                    if (clEnqueueReadBuffer(r.cola, r.bufOut, true, (long) i * CAP * 8L, buf,
                            (PointerBuffer) null, (PointerBuffer) null) != CL_SUCCESS) {
                        roto = true;
                        CAIDAS.incrementAndGet();
                        return null;
                    }
                    buf.asLongBuffer().get(trozo);
                }
                salida[i] = trozo;
            }
            LOTES.incrementAndGet();
            CHUNKS.addAndGet(nChunks);
            return salida;
        } catch (Throwable t) {
            roto = true;
            CAIDAS.incrementAndGet();
            return null;
        }
    }

    /** Host buffer de doubles reutilizado. (o_-) */
    private static ByteBuffer subir(ByteBuffer buf, double[] datos, long bytes) {
        if (buf == null || buf.capacity() < bytes) {
            buf = BufferUtils.createByteBuffer((int) bytes);
        }
        buf.clear();
        buf.asDoubleBuffer().put(datos);
        return buf;
    }

    private static ByteBuffer subirInt(ByteBuffer buf, int[] datos, long bytes) {
        if (buf == null || buf.capacity() < bytes) {
            buf = BufferUtils.createByteBuffer((int) bytes);
        }
        buf.clear();
        buf.asIntBuffer().put(datos);
        return buf;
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

    private static String logBuild(long prog, long device) {
        try {
            PointerBuffer tam = BufferUtils.createPointerBuffer(1);
            if (clGetProgramBuildInfo(prog, device, CL_PROGRAM_BUILD_LOG, (ByteBuffer) null, tam)
                    != CL_SUCCESS) {
                return "(sin log)";
            }
            int bytes = (int) tam.get(0);
            ByteBuffer buf = BufferUtils.createByteBuffer(Math.max(bytes, 1));
            if (clGetProgramBuildInfo(prog, device, CL_PROGRAM_BUILD_LOG, buf, null) != CL_SUCCESS) {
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