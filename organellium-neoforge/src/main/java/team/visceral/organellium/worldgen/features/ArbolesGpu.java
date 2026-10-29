// [DELTA] (2026-10-28) - Module: neoforge
//
// B1 DEL PLAN: DRIVER DEL KERNEL DE ARBOLES.
//
// Un despacho por LOTE de arboles. La unidad es el ARBOL, no el bloque: un arbol es una funcion pura
// de (semilla, base, tipo), asi que cada work-item es independiente (L14: la concurrencia se compra
// en unidades de trabajo, no en hilos).
//
// Contrato con el llamador: devuelve `null` si el device no esta, si la compilacion falla o si el
// despacho se cuelga. NUNCA tira: el mundo tiene que seguir generandose por la via CPU. El fallback
// no es un extra, es el contrato (compatibilidad con mods y sin-GPU).
//
// La puerta es `difs=0` contra `ArbolGenerador` (el oraculo CPU), igual que EstructurasLcg. NO se
// compara contra vanilla: el arbol es nuestro. (^o^)
package team.visceral.organellium.worldgen.features;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.system.MemoryUtil.memCallocPointer;
import static org.lwjgl.system.MemoryUtil.memFree;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDispatcher;

public final class ArbolesGpu {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Arboles");

    private static final String RECURSO = "/assets/organellium/gpu/arboles.cl";

    /** 18 ints por arbol (ver cabecera del .cl). (o_-) */
    public static final int PASO_PARAMS = 18;

    /**
     * Bloques maximos por arbol. Configurable: una jungla con lianas pasa de 300.
     *
     * <p>NO se trunca: si un arbol lo supera, el kernel lo marca y la CPU lo RECALCULA con el
     * oraculo. Un arbol a medias es peor que un arbol lento. (mu_mu)</p>
     */
    public static final int MAX_POR_ARBOL =
            Math.max(64, Integer.getInteger("organellium.arboles.maxPorArbol", 512));

    private static volatile long programa;
    private static volatile boolean compilacionFallida;
    private static volatile String motivoFallo;

    /**
     * COLA PROPIA para los arboles (L20, corolario 3: la cola es un recurso COMPARTIDO).
     *
     * <p>Medido en G34: 728 despachos de arboles dentro de FEATURES costaban **+5,2 ms cada uno**
     * porque `clFinish` esperaba TODA la cola, incluida la produccion de celdas del coral. Con una
     * cola dedicada, `clFinish` espera solo lo nuestro. No elimina la espera (eso exige diferir el
     * despacho, que necesita prediccion), pero deja de pagar el trabajo de otro motor, que es la
     * parte que se midio. (x_x)</p>
     */
    private static volatile long colaPropia;
    private static volatile long colaPropiaPara = -1;

    private static long despachos;

    private ArbolesGpu() {
    }

    /** Una peticion: todo lo que la CPU sabe de un arbol antes de dibujarlo. (mu_mu) */
    public record Peticion(long semilla, int x, int y, int z, ArbolGenerador.Tipo tipo,
                           int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
    }

    public static boolean disponible() {
        return !compilacionFallida;
    }

    public static String motivoFallo() {
        return motivoFallo;
    }

    public static long despachos() {
        return despachos;
    }

    /**
     * Genera un lote. Devuelve una lista por arbol (vacia si el arbol no escribio nada) o `null` si
     * no hay device / fallo la compilacion. (^o^)
     */
    public static List<List<ArbolGenerador.Bloque>> producirDirecto(List<Peticion> peticiones) {
        if (peticiones == null || peticiones.isEmpty()) {
            return List.of();
        }
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (dev == null || !dev.isAvailable()) {
            return null;
        }
        return OrganelliumGpuDispatcher.ejecutar(OrganelliumGpuDispatcher.PRIO_ESQUELETO,
                () -> despachar(dev, peticiones));
    }

    private static List<List<ArbolGenerador.Bloque>> despachar(OrganelliumGpuDevice dev,
                                                               List<Peticion> peticiones) {
        long prog = programa(dev);
        if (prog == 0) {
            return null;
        }
        int n = peticiones.size();
        int maxTotal = n * MAX_POR_ARBOL;

        long cola = colaPropia(dev);
        IntBuffer err = BufferUtils.createIntBuffer(1);

        ByteBuffer paramsBuf = BufferUtils.createByteBuffer(n * PASO_PARAMS * 4);
        IntBuffer pv = paramsBuf.asIntBuffer();
        for (Peticion p : peticiones) {
            pv.put((int) (p.semilla() >>> 32));
            pv.put((int) p.semilla());
            pv.put(p.x());
            pv.put(p.y());
            pv.put(p.z());
            pv.put(p.tipo().alturaMin());
            pv.put(p.tipo().alturaMax());
            pv.put(p.tipo().radioCopa());
            pv.put(p.tipo().copaDesde());
            pv.put(p.tipo().estadoTronco());
            pv.put(p.tipo().estadoHoja());
            pv.put(p.minX());
            pv.put(p.minY());
            pv.put(p.minZ());
            pv.put(p.maxX());
            pv.put(p.maxY());
            pv.put(p.maxZ());
            pv.put(0);
        }
        pv.flip();

        ByteBuffer contadorBuf = BufferUtils.createByteBuffer(4 * 4);
        contadorBuf.asIntBuffer().put(new int[]{0, 0, 0, 0});

        long bufParams = 0;
        long bufSalida = 0;
        long bufContador = 0;
        long bufCuenta = 0;
        long kernel = 0;
        try {
            bufParams = clCreateBuffer(dev.context(),
                    (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, paramsBuf, err);
            bufSalida = clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY,
                    (long) maxTotal * 5L * 4L, err);
            bufContador = clCreateBuffer(dev.context(),
                    (long) CL_MEM_READ_WRITE | (long) CL_MEM_COPY_HOST_PTR, contadorBuf, err);
            bufCuenta = clCreateBuffer(dev.context(), (long) CL_MEM_READ_WRITE,
                    (long) n * 4L, err);
            if (bufParams == 0 || bufSalida == 0 || bufContador == 0 || bufCuenta == 0
                    || err.get(0) != CL_SUCCESS) {
                fallar("createBuffer", err.get(0));
                return null;
            }
            kernel = clCreateKernel(prog, "arboles", err);
            if (kernel == 0 || err.get(0) != CL_SUCCESS) {
                fallar("createKernel", err.get(0));
                return null;
            }
            clSetKernelArg1p(kernel, 0, bufParams);
            clSetKernelArg1i(kernel, 1, n);
            clSetKernelArg1p(kernel, 2, bufSalida);
            clSetKernelArg1p(kernel, 3, bufContador);
            clSetKernelArg1p(kernel, 4, bufCuenta);
            clSetKernelArg1i(kernel, 5, maxTotal);
            clSetKernelArg1i(kernel, 6, MAX_POR_ARBOL);

            PointerBuffer gws = memCallocPointer(1);
            gws.put(0, n);
            try {
                int e = clEnqueueNDRangeKernel(cola, kernel, 1, (PointerBuffer) null, gws,
                        (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null);
                if (e != CL_SUCCESS) {
                    fallar("NDRange", e);
                    return null;
                }
                e = clFinish(cola); // L25: el dato ya esta; leer bloqueante
                if (e != CL_SUCCESS) {
                    fallar("finish", e);
                    return null;
                }
            } finally {
                memFree(gws);
            }

            ByteBuffer cuentaLeida = BufferUtils.createByteBuffer(4 * 4);
            int e = clEnqueueReadBuffer(cola, bufContador, true, 0L, cuentaLeida,
                    (PointerBuffer) null, (PointerBuffer) null);
            if (e != CL_SUCCESS) {
                fallar("read contador", e);
                return null;
            }
            IntBuffer cuenta = cuentaLeida.asIntBuffer();
            int escritos = Math.min(cuenta.get(0), maxTotal);
            int desbordes = cuenta.get(1);
            int recortados = cuenta.get(2);
            if (desbordes > 0) {
                LOGGER.warn("[arboles] {} bloques descartados por desborde del buffer", desbordes);
            }

            ByteBuffer datos = BufferUtils.createByteBuffer(Math.max(1, escritos) * 5 * 4);
            if (escritos > 0) {
                e = clEnqueueReadBuffer(cola, bufSalida, true, 0L, datos,
                        (PointerBuffer) null, (PointerBuffer) null);
                if (e != CL_SUCCESS) {
                    fallar("read salida", e);
                    return null;
                }
            }
            IntBuffer crudos = datos.asIntBuffer();

            // El DUENO viene del kernel: se agrupa directo, sin recorrer las peticiones por bloque.
            List<List<ArbolGenerador.Bloque>> salida = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                salida.add(new ArrayList<>(64));
            }
            for (int k = 0; k < escritos; k++) {
                int x = crudos.get(k * 5);
                int y = crudos.get(k * 5 + 1);
                int z = crudos.get(k * 5 + 2);
                int estado = crudos.get(k * 5 + 3);
                int dueno = crudos.get(k * 5 + 4);
                if (dueno >= 0 && dueno < n) {
                    salida.get(dueno).add(
                            new ArbolGenerador.Bloque(ArbolGenerador.empaquetar(x, y, z), estado));
                }
            }

            // ARBOLES QUE DESBORDARON: se recalculan en CPU. Nunca se trunca en silencio.
            ByteBuffer cuentasLeidas = BufferUtils.createByteBuffer(n * 4);
            e = clEnqueueReadBuffer(cola, bufCuenta, true, 0L, cuentasLeidas,
                    (PointerBuffer) null, (PointerBuffer) null);
            if (e == CL_SUCCESS) {
                IntBuffer cuentas = cuentasLeidas.asIntBuffer();
                int recalculados = 0;
                for (int i = 0; i < n; i++) {
                    if (cuentas.get(i) > MAX_POR_ARBOL) {
                        ArbolesGpu.Peticion p = peticiones.get(i);
                        ArbolGenerador.Salida cpu = ArbolGenerador.generar(p.semilla(), p.x(), p.y(),
                                p.z(), p.tipo(), p.minX(), p.minY(), p.minZ(), p.maxX(), p.maxY(), p.maxZ());
                        salida.set(i, cpu.bloques());
                        recalculados++;
                    }
                }
                if (recalculados > 0) {
                    LOGGER.info("[arboles] {} arboles recalculados en CPU por pasar de {} bloques",
                            recalculados, MAX_POR_ARBOL);
                }
            }

            despachos++;
            return salida;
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


    /** Cola DEDICADA del device (una por device, creada una vez). Devuelve 0 si no se puede. (o_-) */
    private static long colaPropia(OrganelliumGpuDevice dev) {
        long dispositivo = dev.device();
        if (colaPropia != 0 && colaPropiaPara == dispositivo) {
            return colaPropia;
        }
        synchronized (ArbolesGpu.class) {
            if (colaPropia != 0 && colaPropiaPara == dispositivo) {
                return colaPropia;
            }
            IntBuffer err = BufferUtils.createIntBuffer(1);
            long c = org.lwjgl.opencl.CL10.clCreateCommandQueue(dev.context(), dispositivo, 0L, err);
            if (c == 0 || err.get(0) != CL_SUCCESS) {
                LOGGER.warn("[arboles] sin cola propia (CL={}), se usa la del hilo", err.get(0));
                return dev.colaHilo();
            }
            colaPropia = c;
            colaPropiaPara = dispositivo;
            LOGGER.info("[arboles] cola DEDICADA creada: la espera ya no paga el trabajo del coral");
            return c;
        }
    }

    private static void fallar(String donde, int codigo) {
        LOGGER.warn("[arboles] fallo en {} (CL={})", donde, codigo);
    }

    /** Compila el programa una vez. Devuelve 0 si no se puede. (x_x) */
    private static long programa(OrganelliumGpuDevice dev) {
        if (programa != 0) {
            return programa;
        }
        if (compilacionFallida) {
            return 0;
        }
        synchronized (ArbolesGpu.class) {
            if (programa != 0) {
                return programa;
            }
            if (compilacionFallida) {
                return 0;
            }
            try (var in = ArbolesGpu.class.getResourceAsStream(RECURSO)) {
                if (in == null) {
                    compilacionFallida = true;
                    motivoFallo = "recurso " + RECURSO + " ausente";
                    return 0;
                }
                String fuente = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                IntBuffer err = BufferUtils.createIntBuffer(1);
                long prog = clCreateProgramWithSource(dev.context(), fuente, err);
                if (prog == 0 || err.get(0) != CL_SUCCESS) {
                    compilacionFallida = true;
                    motivoFallo = "createProgram CL=" + err.get(0);
                    return 0;
                }
                PointerBuffer devBuf = memCallocPointer(1);
                devBuf.put(0, dev.device());
                int e;
                try {
                    e = clBuildProgram(prog, devBuf, "", null, 0);
                } finally {
                    memFree(devBuf);
                }
                if (e != CL_SUCCESS) {
                    String log = logDe(dev, prog);
                    compilacionFallida = true;
                    motivoFallo = "build CL=" + e + " :: " + log;
                    LOGGER.error("[arboles] no compila: {}", motivoFallo);
                    clReleaseProgram(prog);
                    return 0;
                }
                programa = prog;
                LOGGER.info("[arboles] kernel compilado OK en {}", dev.nombreDispositivo());
                return prog;
            } catch (Throwable t) {
                compilacionFallida = true;
                motivoFallo = t.toString();
                return 0;
            }
        }
    }

    /** El log del compilador en DOS PASOS (con buffer fijo un log grande sale VACIO). (x_x) */
    private static String logDe(OrganelliumGpuDevice dev, long prog) {
        try {
            PointerBuffer req = memCallocPointer(1);
            long tam;
            try {
                int e = clGetProgramBuildInfo(prog, dev.device(), CL_PROGRAM_BUILD_LOG,
                        (ByteBuffer) null, req);
                tam = (e == CL_SUCCESS) ? req.get(0) : 0L;
            } finally {
                memFree(req);
            }
            if (tam <= 0) {
                return "(sin log)";
            }
            ByteBuffer buf = BufferUtils.createByteBuffer((int) Math.min(tam + 1L, 4L * 1024L * 1024L));
            PointerBuffer ign = memCallocPointer(1);
            int e;
            try {
                e = clGetProgramBuildInfo(prog, dev.device(), CL_PROGRAM_BUILD_LOG, buf, ign);
            } finally {
                memFree(ign);
            }
            if (e != CL_SUCCESS) {
                return "(log ilegible CL=" + e + ")";
            }
            int fin = 0;
            while (fin < buf.capacity() && buf.get(fin) != 0) {
                fin++;
            }
            return new String(buf.array(), 0, fin, java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return "(log fallo: " + t + ")";
        }
    }
}
