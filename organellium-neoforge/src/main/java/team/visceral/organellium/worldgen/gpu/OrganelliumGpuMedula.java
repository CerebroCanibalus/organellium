// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.IntBuffer;

/**
 * [DELTA] LA MEDULA (el coral): el <b>campo de densidad por bloque</b>, calculado en la GPU.
 *
 * <p>QUE ES: el coral (el fill en la GPU) tiene tres capas: el <b>esqueleto</b> (el lattice de
 * las esquinas, que la GPU ya calcula por region) -> <b>la medula</b> (este archivo: interpolar
 * el lattice a cada bloque y combinar los fillers con el arbol) -> la <b>corona</b> (la
 * iso-altura por columna) -> el <b>rinon</b> (el acufiero) -> la <b>escritura</b>.
 *
 * <p>POR QUE EXISTE (el problema que resolvio): antes, la hoja interpolada se evaluaba EN EL
 * PUNTO (ocho evaluaciones del ruido por bloque) => el camino GPU era <b>10x mas lento</b> que la
 * CPU (medido: 60,6 -> 6,1 ch/s). Con el modo "slots" del {@link OrganelliumDfClCompiler}, la hoja
 * interpolada se <b>lee del lattice</b> (ocho lecturas por bloque) => el trabajo de ruido se
 * paga UNA vez por region y aqui solo se interpola.
 *
 * <p>LA INTERPOLACION ES LA DE VANILLA, BIT A BIT: {@code Mth.lerp3} con las esquinas en el orden
 * n000, n100, n010, n110, n001, n101, n011, n111. Verificado por
 * {@code Lerp3BitExactTest} (200.000 muestras, 0 desajustes, fp64 y fp32).
 *
 * <p>LA GEOMETRIA: el lattice de una region cubre la celda exacta (celdas de {@code cellWidth}
 * bloques en X/Z y {@code cellHeight} en Y) y el indice es {@code i + nx*k + nx*nz*j} (i=X, k=Z,
 * j=Y) — el mismo que usa {@code OrganelliumGpuRegionProducer.Lattice}.
 */
public final class OrganelliumGpuMedula {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    private OrganelliumGpuMedula() {
    }

    /**
     * [DELTA] (2026-10-27) LA SESION TAMBIEN POR COLA (necesario para el LATIDO PLURAL): el
     * `queue` se hornea con el hilo que construye y `bufLat/bufOut` son mutables por sesion; con
     * UNA sesion por arbol, dos latidos encolarian en la cola del primero (OpenCL: una cola es
     * mono-hilo) y pisarian el lattice ajeno. La clave pasa a ser (arbol, cola-del-hilo): el
     * programa caro sigue siendo Uno Por Arbol Por Hilo (coste de arranque: build extra por
     * latido, en el prewarm, ⊘ en el beat).
     */
    private static final java.util.Map<OrganelliumDfClCompiler.Compiled,
            java.util.Map<Long, Session>> COMPARTIDAS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** [DELTA] La sesion compartida del arbol (se construye UNA vez: el programa es caro). */
    public static Session compartida(OrganelliumDfClCompiler.Compiled compiled,
                                     OrganelliumDfClCompiler.SlotParams geometria) {
        final long q = OrganelliumGpuDevice.get().queue();
        return COMPARTIDAS.computeIfAbsent(compiled, k ->
                        new java.util.concurrent.ConcurrentHashMap<>())
                .computeIfAbsent(q, k -> new Session(compiled, geometria));
    }

    /**
     * [DELTA] Una sesion de la medula: el programa CL (compilado una vez por arbol), el kernel
     * y los buffers fijos (perms/oxys/amps/leafParams). El lattice se reenvia por llamada (cambia
     * por celda), asi que su buffer se recrea si cambia de tamano.
     */
    public static final class Session {
        private final OrganelliumDfClCompiler.Compiled compiled;
        private final OrganelliumDfClCompiler.SlotParams params;
        private final long ctx;
        private final long queue;
        private long program;
        private long kernel;
        private long bufPerms;
        private long bufOxys;
        private long bufAmps;
        private long bufLeafParams;
        private long bufLat;
        private int bufLatDoubles;
        private long bufOut;
        private int bufOutDoubles;

        public Session(OrganelliumDfClCompiler.Compiled compiled,
                       OrganelliumDfClCompiler.SlotParams params) {
            this.compiled = compiled;
            this.params = params;
            var dev = OrganelliumGpuDevice.get();
            if (!dev.isAvailable()) {
                throw new IllegalStateException("GPU no disponible: la medula no puede correr");
            }
            this.ctx = dev.context();
            this.queue = dev.queue();
            buildProgram();
            buildStaticBuffers();
        }

        private void buildProgram() {
            IntBuffer err = BufferUtils.createIntBuffer(1);
            program = CL10.clCreateProgramWithSource(ctx,
                    new CharSequence[]{compiled.kernelSource}, err);
            if (program == 0 || err.get(0) != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clCreateProgramWithSource fallo (err="
                        + err.get(0) + ")");
            }
            PointerBuffer devs = MemoryUtil.memCallocPointer(1);
            devs.put(0, OrganelliumGpuDevice.get().device());
            int buildErr = CL10.clBuildProgram(program, devs, "", null, 0);
            MemoryUtil.memFree(devs);
            if (buildErr != CL10.CL_SUCCESS) {
                // El log del compilador es imprescindible: sin el, "err=-11" no dice nada.
                OrganelliumGpuDevice.get().logBuildError(program, buildErr);
                throw new IllegalStateException("clBuildProgram fallo (err=" + buildErr
                        + "): mira el log [W-GPU] build fallo");
            }
            IntBuffer kErr = BufferUtils.createIntBuffer(1);
            kernel = CL10.clCreateKernel(program, "upsample", kErr);
            if (kernel == 0 || kErr.get(0) != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clCreateKernel(upsample) fallo (err="
                        + kErr.get(0) + ")");
            }
            LOGGER.info("[W-GPU medula] sesion lista: fillers={} latSize={} celda={}x{}x{}",
                    compiled.fillerOrder.size(), params.latSize(),
                    params.blocksX(), params.blocksY(), params.blocksZ());
        }

        private void buildStaticBuffers() {
            bufPerms = createBuffer(compiled.perms);
            bufOxys = createBuffer(compiled.oxys);
            bufAmps = createBuffer(compiled.amps);
            bufLeafParams = createBuffer(compiled.leafParams);
        }

        /** Buffer de bytes (los perms de las permutaciones). */
        private long createBuffer(byte[] data) {
            ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(1, data.length));
            bb.put(data);
            // OJO: `put` avanza la posicion => el buffer quedaba con 0 bytes disponibles
            // => CL_INVALID_BUFFER_SIZE (-61). Hay que rebobinar.
            bb.position(0);
            IntBuffer err = BufferUtils.createIntBuffer(1);
            long buf = CL10.clCreateBuffer(ctx,
                    (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
            if (buf == 0 || err.get(0) != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clCreateBuffer(perms) fallo (err="
                        + err.get(0) + ")");
            }
            return buf;
        }

        private long createBuffer(double[] data) {
            ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(8, data.length * 8));
            DoubleBuffer db = bb.asDoubleBuffer();
            db.put(data);
            IntBuffer err = BufferUtils.createIntBuffer(1);
            long buf = CL10.clCreateBuffer(ctx,
                    (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
            if (buf == 0 || err.get(0) != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clCreateBuffer fallo (err=" + err.get(0) + ")");
            }
            return buf;
        }

        /**
         * [DELTA] La medula de una celda a partir de los lattices sueltos (un array por filler).
         *
         * @param lattices un array por filler, cada uno con {@code latSize} valores
         * @param nBlocks  el numero de bloques de la celda
         */
        public float[] upsample(float[][] lattices, int nBlocks) {
            if (lattices.length != compiled.fillerOrder.size()) {
                throw new IllegalArgumentException("faltan fillers: espero "
                        + compiled.fillerOrder.size() + " y me pasan " + lattices.length);
            }
            int latSize = params.latSize();
            float[] packed = new float[lattices.length * latSize];
            for (int f = 0; f < lattices.length; f++) {
                if (lattices[f].length != latSize) {
                    throw new IllegalArgumentException("el filler " + f + " tiene "
                            + lattices[f].length + " valores (espero " + latSize + ")");
                }
                System.arraycopy(lattices[f], 0, packed, f * latSize, latSize);
            }
            return upsample(packed, lattices.length, latSize, nBlocks);
        }

        /**
         * [DELTA] La medula con el lattice YA empaquetado (fillerCount lattices de latSize
         * valores, seguidos). Es la via que usa el coral: evita copiar 1,25 MB por llamada.
         *
         * <p>REGLA: el coral es GPU f32 =&gt; el campo sale en {@code float[]} (el kernel escribe
         * floats: el programa de slots se compila en fp32).
         */
        public float[] upsample(float[] packed, int fillerCount, int latSize, int nBlocks) {
            return upsample(packed, fillerCount, latSize, nBlocks, this.params);
        }

        /**
         * [DELTA] (2026-10-23) EL UPSAMPLE SIN READBACK: escribe el campo en {@code bufSalida}
         * (de la VRAM) y NO lo lee. Los buffers los pone el llamador ({@code bufLat} cambia con la
         * celda: compartirlo entre celdas era una carrera latente).
         *
         * @return el mismo {@code bufSalida} (para encadenar)
         */
        public long upsampleEn(long bufLat, long bufSalida, float[] packedEnviar, int fillerCount,
                               int latSize, int nBlocks, OrganelliumDfClCompiler.SlotParams origen) {
            if (fillerCount != compiled.fillerOrder.size()) {
                throw new IllegalArgumentException("faltan fillers: espero "
                        + compiled.fillerOrder.size() + " y me pasan " + fillerCount);
            }
            if (packedEnviar.length < fillerCount * latSize) {
                throw new IllegalArgumentException("el lattice empaquetado no llega: "
                        + packedEnviar.length + " < " + (fillerCount * latSize));
            }
            // [DELTA] (2026-10-26) EL KERNEL ES COMPARTIDO Y `clSetKernelArg` NO ES THREAD-SAFE.
            // `compartida(compiled, ...)` cachea UNA sesion por ARBOL, y el arbol es el mismo para
            // todas las celdas; el coral tiene varias celdas en vuelo (ping-pong + pool). Sin este
            // candado, dos celdas ponian sus argumentos en el MISMO `cl_kernel` y una enqueueaba
            // con el `bufLat` y el `bufSalida` de la otra => el campo de una celda se calculaba con
            // la reticula de otra. Sintomas que explica: muros LOCALES (solo las celdas que pierden
            // la carrera), irreproducibles en el test (monohilo), y distintos entre corridas con la
            // misma semilla. La cola de OpenCL SI es thread-safe; los ARGUMENTOS no. (o_O)
            synchronized (this) {
                upload(bufLat, packedEnviar);

                CL10.clSetKernelArg1p(kernel, 0, bufLat);
                CL10.clSetKernelArg1p(kernel, 1, bufPerms);
                CL10.clSetKernelArg1p(kernel, 2, bufOxys);
                CL10.clSetKernelArg1p(kernel, 3, bufAmps);
                CL10.clSetKernelArg1p(kernel, 4, bufLeafParams);
                CL10.clSetKernelArg1i(kernel, 5, origen.firstX());
                CL10.clSetKernelArg1i(kernel, 6, origen.firstY());
                CL10.clSetKernelArg1i(kernel, 7, origen.firstZ());
                CL10.clSetKernelArg1i(kernel, 8, origen.blocksX());
                CL10.clSetKernelArg1i(kernel, 9, origen.blocksY());
                CL10.clSetKernelArg1i(kernel, 10, origen.blocksZ());
                CL10.clSetKernelArg1p(kernel, 11, bufSalida);
                CL10.clSetKernelArg1i(kernel, 12, nBlocks);

                PointerBuffer gws = MemoryUtil.memCallocPointer(3);
                gws.put(0, origen.blocksX());
                gws.put(1, origen.blocksY());
                gws.put(2, origen.blocksZ());
                // [DELTA] (2026-10-26) 3D con `lws` EXPLICITO (ver `ejecutarRinon`: con null el
                // driver elige y puede elegir mal).
                PointerBuffer lws = MemoryUtil.memCallocPointer(3);
                lws.put(0, OrganelliumCoralGpu.lwsPara(origen.blocksX()));
                lws.put(1, 1);
                lws.put(2, 1);
                CL10.clEnqueueNDRangeKernel(queue, kernel, 3, null, gws, lws, null, null);
                MemoryUtil.memFree(lws);
                MemoryUtil.memFree(gws);
            }
            long tF = System.nanoTime();   // [DELTA] 28/10 peaje: finish POR CELDA (x_x)
            CL10.clFinish(queue);
            GpuPeajes.finish(tF);
            return bufSalida;
        }

        /**
         * [DELTA] (2026-10-23) CON EL ORIGEN DE OTRA CELDA: el programa NO cuece el origen (va en
         * los argumentos 5/6/7 del kernel) =&gt; UNA sesion sirve a TODAS las celdas de la misma
         * geometria. Sin esto se construia un programa CL por celda (medido: el pregen pasaba de
         * 36,5 a 7,3 ch/s).
         */
        public float[] upsample(float[] packed, int fillerCount, int latSize, int nBlocks,
                                OrganelliumDfClCompiler.SlotParams origen) {
            if (packed.length < fillerCount * latSize) {
                throw new IllegalArgumentException("el lattice empaquetado no llega: "
                        + packed.length + " < " + (fillerCount * latSize));
            }
            if (fillerCount != compiled.fillerOrder.size()) {
                throw new IllegalArgumentException("faltan fillers: espero "
                        + compiled.fillerOrder.size() + " y me pasan " + fillerCount);
            }
            ensureLatBuffer(packed.length);
            ensureOutBuffer(nBlocks);
            upload(bufLat, packed);

            CL10.clSetKernelArg1p(kernel, 0, bufLat);
            CL10.clSetKernelArg1p(kernel, 1, bufPerms);
            CL10.clSetKernelArg1p(kernel, 2, bufOxys);
            CL10.clSetKernelArg1p(kernel, 3, bufAmps);
            CL10.clSetKernelArg1p(kernel, 4, bufLeafParams);
            CL10.clSetKernelArg1i(kernel, 5, origen.firstX());
            CL10.clSetKernelArg1i(kernel, 6, origen.firstY());
            CL10.clSetKernelArg1i(kernel, 7, origen.firstZ());
            CL10.clSetKernelArg1i(kernel, 8, origen.blocksX());
            CL10.clSetKernelArg1i(kernel, 9, origen.blocksY());
            CL10.clSetKernelArg1i(kernel, 10, origen.blocksZ());
            CL10.clSetKernelArg1p(kernel, 11, bufOut);
            CL10.clSetKernelArg1i(kernel, 12, nBlocks);

            // [DELTA] (2026-10-26) 3D tambien AQUI: el kernel paso a 3D y este camino (con
            // readback, el de los tests) seguia despachando 1D => `get_global_id(1/2)` = 0 y solo
            // se calculaba la primera fila. Lo cazo `MedulaSlotsTest`. `lws` explicito.
            PointerBuffer gws = MemoryUtil.memCallocPointer(3);
            gws.put(0, origen.blocksX());
            gws.put(1, origen.blocksY());
            gws.put(2, origen.blocksZ());
            PointerBuffer lws = MemoryUtil.memCallocPointer(3);
            lws.put(0, OrganelliumCoralGpu.lwsPara(origen.blocksX()));
            lws.put(1, 1);
            lws.put(2, 1);
            CL10.clEnqueueNDRangeKernel(queue, kernel, 3, null, gws, lws, null, null);
            CL10.clFinish(queue);
            MemoryUtil.memFree(lws);
            MemoryUtil.memFree(gws);

            ByteBuffer out = BufferUtils.createByteBuffer(nBlocks * 4);
            CL10.clEnqueueReadBuffer(queue, bufOut, true, 0L, out.asFloatBuffer(), null, null);
            float[] res = new float[nBlocks];
            out.asFloatBuffer().get(res);
            return res;
        }

        private void ensureLatBuffer(int floats) {
            if (bufLat != 0 && bufLatDoubles == floats) {
                return;
            }
            if (bufLat != 0) {
                CL10.clReleaseMemObject(bufLat);
            }
            // REGLA: el coral es fp32 => el lattice tambien (el puntero del kernel es float*).
            bufLat = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_READ_ONLY, (long) floats * 4, null);
            bufLatDoubles = floats;
        }

        private void ensureOutBuffer(int floats) {
            if (bufOut != 0 && bufOutDoubles == floats) {
                return;
            }
            if (bufOut != 0) {
                CL10.clReleaseMemObject(bufOut);
            }
            // REGLA: el coral es fp32 => el buffer de salida son floats (4 bytes), no doubles.
            bufOut = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_WRITE_ONLY, (long) floats * 4, null);
            bufOutDoubles = floats;
        }

        private void upload(long buf, float[] data) {
            ByteBuffer bb = BufferUtils.createByteBuffer(data.length * 4);
            bb.asFloatBuffer().put(data);
            // [DELTA] 28/10 peaje: ESCRITURA BLOQUEANTE del lattice, por celda. Cuando el lattice
            // viva en VRAM (hojas -> ensamblar encadenados) esto desaparece. (x_x)
            CL10.clEnqueueWriteBuffer(queue, buf, true, 0L, bb.asFloatBuffer(), null, null);
            GpuPeajes.escritura((long) data.length * 4L);
        }
    }
}
