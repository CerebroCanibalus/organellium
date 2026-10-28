// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// E2 - DRIVER DEL KERNEL DE START (OpenCL). Un despacho por CELDA (256 chunks) y no por
// chunk: la latencia de despacho (~3,2 ms medidos en carvers) se amortiza sobre 1024
// work-items (L14: una unidad de despacho tiene que traer >= 8 unidades de trabajo).
//
// TODO despacho pasa por `OrganelliumGpuDispatcher` con carril de prioridad ESQUELETO:
// el START es prefetch, no ruta critica del cuadro (docs: arbitro-gpu).
//
// Contrato con el llamador: devuelve `null` si el device no esta, si la compilacion
// falla o si el despacho se cuelga. NUNCA tira: el mundo tiene que seguir generandose
// por la via CPU. (x_x)
package team.visceral.organellium.worldgen.estructuras;

import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDispatcher;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.system.MemoryUtil.memCallocPointer;
import static org.lwjgl.system.MemoryUtil.memFree;

public final class EstructurasStartGpu {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Estructuras");

    private static final String RECURSO = "/assets/organellium/gpu/estructuras_start.cl";

    private static volatile long programa;
    private static volatile boolean compilacionFallida;
    private static volatile String motivoFallo;

    public static final AtomicLong despachos = new AtomicLong();
    public static final AtomicLong registros = new AtomicLong();
    public static final AtomicLong descartados = new AtomicLong();
    public static final AtomicLong fallos = new AtomicLong();

    private EstructurasStartGpu() {
    }

    public static boolean disponible() {
        return !compilacionFallida;
    }

    public static String motivoFallo() {
        return motivoFallo;
    }

    /**
     * Produce la celda. @return el producto, o `null` si la GPU no puede (el llamador
     * debe usar `EstructurasStartCpu`). (o_-)
     */
    public static EstructurasProducto producir(EstructurasRegistro registro, int celdaChunkX,
                                               int celdaChunkZ, int lado, int halo) {
        if (!EstructurasFlags.gpuStart()) {
            return null;
        }
        return producirDirecto(registro, celdaChunkX, celdaChunkZ, lado, halo);
    }

    /**
     * Igual que `producir` pero SIN mirar la bandera: es el camino que usan el gate de
     * paridad y los tests, para poder comprobar el transporte GPU sin encender el
     * consumidor. (mu_mu)
     */
    public static EstructurasProducto producirDirecto(EstructurasRegistro registro, int celdaChunkX,
                                                      int celdaChunkZ, int lado, int halo) {
        if (registro.nSoportados() == 0) {
            return null;
        }
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (dev == null || !dev.isAvailable()) {
            return null;
        }
        int[] crudos = OrganelliumGpuDispatcher.ejecutar(OrganelliumGpuDispatcher.PRIO_ESQUELETO,
                () -> despachar(dev, registro, celdaChunkX, celdaChunkZ, lado, halo));
        if (crudos == null) {
            return null;
        }
        int n = crudos[0];
        int[] planos = new int[Math.max(1, n * EstructurasProducto.PASO)];
        if (n > 0) {
            System.arraycopy(crudos, 1, planos, 0, n * EstructurasProducto.PASO);
        }
        return EstructurasProducto.desdeRegistros(celdaChunkX, celdaChunkZ, lado, halo, planos, n);
    }

    /** Corre en el hilo del DESPACHADOR (una cola, un consumidor). Devuelve [n, registros...]. */
    private static int[] despachar(OrganelliumGpuDevice dev, EstructurasRegistro registro,
                                   int celdaChunkX, int celdaChunkZ, int lado, int halo) {
        long prog = programa(dev);
        if (prog == 0) {
            return null;
        }
        int ladoReticula = lado + 2 * halo;
        int nSets = registro.nSoportados();
        int maxRegistros = ladoReticula * ladoReticula * nSets;
        if (maxRegistros <= 0) {
            return null;
        }

        long cola = dev.colaHilo();
        IntBuffer err = BufferUtils.createIntBuffer(1);

        ByteBuffer paramsBuf = BufferUtils.createByteBuffer(nSets * EstructurasRegistro.PASO * 4);
        paramsBuf.asIntBuffer().put(registro.params(), 0, nSets * EstructurasRegistro.PASO);
        ByteBuffer contadorBuf = BufferUtils.createByteBuffer(2 * 4);
        contadorBuf.asIntBuffer().put(new int[]{0, 0});

        long bufParams = 0;
        long bufSalida = 0;
        long bufContador = 0;
        long kernel = 0;
        try {
            bufParams = clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR,
                    paramsBuf, err);
            bufSalida = clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY,
                    (long) maxRegistros * EstructurasProducto.PASO * 4L, err);
            bufContador = clCreateBuffer(dev.context(), (long) CL_MEM_READ_WRITE | (long) CL_MEM_COPY_HOST_PTR,
                    contadorBuf, err);
            if (bufParams == 0 || bufSalida == 0 || bufContador == 0 || err.get(0) != CL_SUCCESS) {
                fallar("createBuffer", err.get(0), null);
                return null;
            }

            kernel = clCreateKernel(prog, "estructuras_start", err);
            if (kernel == 0 || err.get(0) != CL_SUCCESS) {
                fallar("createKernel", err.get(0), null);
                return null;
            }

            clSetKernelArg1p(kernel, 0, bufParams);
            clSetKernelArg1i(kernel, 1, nSets);
            clSetKernelArg1l(kernel, 2, registro.semilla());
            clSetKernelArg1i(kernel, 3, celdaChunkX - halo);
            clSetKernelArg1i(kernel, 4, celdaChunkZ - halo);
            clSetKernelArg1i(kernel, 5, ladoReticula);
            clSetKernelArg1i(kernel, 6, maxRegistros);
            clSetKernelArg1p(kernel, 7, bufSalida);
            clSetKernelArg1p(kernel, 8, bufContador);

            PointerBuffer gws = memCallocPointer(1);
            int unidades = ladoReticula * ladoReticula;
            gws.put(0, unidades);
            try {
                int e = clEnqueueNDRangeKernel(cola, kernel, 1, (PointerBuffer) null, gws,
                        (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null);
                if (e != CL_SUCCESS) {
                    fallar("NDRange", e, null);
                    return null;
                }
                // L25: la lectura es BLOQUEANTE porque el dato ya esta (aplazar si, leer sin bloquear no)
                e = clFinish(cola);
                if (e != CL_SUCCESS) {
                    fallar("finish", e, null);
                    return null;
                }
            } finally {
                memFree(gws);
            }

            ByteBuffer cuentaLeida = BufferUtils.createByteBuffer(2 * 4);
            int e = clEnqueueReadBuffer(cola, bufContador, true, 0L, cuentaLeida,
                    (PointerBuffer) null, (PointerBuffer) null);
            if (e != CL_SUCCESS) {
                fallar("read contador", e, null);
                return null;
            }
            IntBuffer cuenta = cuentaLeida.asIntBuffer();
            int n = Math.min(cuenta.get(0), maxRegistros);
            int descartes = cuenta.get(1);

            int[] salida = new int[1 + n * EstructurasProducto.PASO];
            salida[0] = n;
            if (n > 0) {
                ByteBuffer datos = BufferUtils.createByteBuffer(n * EstructurasProducto.PASO * 4);
                e = clEnqueueReadBuffer(cola, bufSalida, true, 0L, datos,
                        (PointerBuffer) null, (PointerBuffer) null);
                if (e != CL_SUCCESS) {
                    fallar("read salida", e, null);
                    return null;
                }
                datos.asIntBuffer().get(salida, 1, n * EstructurasProducto.PASO);
            }

            despachos.incrementAndGet();
            registros.addAndGet(n);
            if (descartes > 0) {
                descartados.addAndGet(descartes);
            }
            long d = despachos.get();
            if (d == 1 || d % 64 == 0) {
                LOGGER.info("[estructuras] gpu start despachos={} registros={} descartados={} unidades={}"
                                + " conjuntos={}",
                        d, registros.get(), descartados.get(), unidades, nSets);
            }
            return salida;
        } catch (Throwable t) {
            fallar("excepcion", 0, t);
            return null;
        } finally {
            if (kernel != 0) {
                clReleaseKernel(kernel);
            }
            if (bufParams != 0) {
                clReleaseMemObject(bufParams);
            }
            if (bufSalida != 0) {
                clReleaseMemObject(bufSalida);
            }
            if (bufContador != 0) {
                clReleaseMemObject(bufContador);
            }
        }
    }

    private static void fallar(String que, int err, Throwable t) {
        long f = fallos.incrementAndGet();
        if (f <= 3) {
            LOGGER.warn("[estructuras] gpu start: fallo en {} (err={}) {}. Se cae a CPU", que, err,
                    t == null ? "" : t.toString());
        }
    }

    /**
     * Vuelca el log del compilador de OpenCL en DOS PASOS (pedir tamano y luego leer): con
     * un buffer fijo, un log grande devuelve CL_INVALID_VALUE y el mensaje sale VACIO, que
     * es el modo de fallo que ya costo horas en el motor de densidad. (x_x)
     */
    private static void volcarLogDeCompilacion(OrganelliumGpuDevice dev, long prog) {
        try {
            long tam = 0L;
            PointerBuffer req = memCallocPointer(1);
            try {
                int e = clGetProgramBuildInfo(prog, dev.device(), CL_PROGRAM_BUILD_LOG,
                        (ByteBuffer) null, req);
                tam = (e == CL_SUCCESS) ? req.get(0) : 0L;
            } finally {
                memFree(req);
            }
            int cap = (int) Math.max(1024L, Math.min(tam + 1L, 4L * 1024L * 1024L));
            ByteBuffer log = BufferUtils.createByteBuffer(cap);
            PointerBuffer ret = memCallocPointer(1);
            try {
                clGetProgramBuildInfo(prog, dev.device(), CL_PROGRAM_BUILD_LOG, log, ret);
                byte[] bytes = new byte[(int) Math.min(ret.get(0), cap)];
                log.get(bytes);
                LOGGER.error("[estructuras] build log: {}", new String(bytes,
                        java.nio.charset.StandardCharsets.UTF_8));
            } finally {
                memFree(ret);
            }
        } catch (Throwable t) {
            LOGGER.error("[estructuras] no se pudo leer el build log: {}", t.toString());
        }
    }

    /** Compila el programa una vez por proceso (el device es unico). Devuelve 0 si no se puede. (mu_mu) */
    private static synchronized long programa(OrganelliumGpuDevice dev) {
        if (programa != 0) {
            return programa;
        }
        if (compilacionFallida) {
            return 0;
        }
        try (var in = EstructurasStartGpu.class.getResourceAsStream(RECURSO)) {
            if (in == null) {
                compilacionFallida = true;
                motivoFallo = "recurso " + RECURSO + " ausente";
                LOGGER.error("[estructuras] {}", motivoFallo);
                return 0;
            }
            String src = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            IntBuffer err = BufferUtils.createIntBuffer(1);
            long prog = clCreateProgramWithSource(dev.context(), new CharSequence[]{src}, err);
            if (prog == 0 || err.get(0) != CL_SUCCESS) {
                compilacionFallida = true;
                motivoFallo = "createProgramWithSource err=" + err.get(0);
                LOGGER.error("[estructuras] {}", motivoFallo);
                return 0;
            }
            PointerBuffer devBuf = memCallocPointer(1);
            devBuf.put(0, dev.device());
            int e = clBuildProgram(prog, devBuf, "", null, 0);
            memFree(devBuf);
            if (e != CL_SUCCESS) {
                volcarLogDeCompilacion(dev, prog);
                clReleaseProgram(prog);
                compilacionFallida = true;
                motivoFallo = "buildProgram err=" + e;
                LOGGER.error("[estructuras] {}", motivoFallo);
                return 0;
            }
            programa = prog;
            LOGGER.info("[estructuras] kernel de START compilado OK en {}", dev.nombreDispositivo());
            return prog;
        } catch (Throwable t) {
            compilacionFallida = true;
            motivoFallo = t.toString();
            LOGGER.error("[estructuras] compilacion fallo: {}", t.toString());
            return 0;
        }
    }
}