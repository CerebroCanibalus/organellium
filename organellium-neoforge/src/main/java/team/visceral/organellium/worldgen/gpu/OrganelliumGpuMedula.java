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
         * [DELTA] La medula de una celda: mete el lattice (los fillers en el ORDEN de
         * {@code compiled.fillerOrder()}) y devuelve la densidad por bloque.
         *
         * @param lattices un array por filler, cada uno con {@code latSize} valores (el orden del
         *                 lattice: {@code i + nx*k + nx*nz*j})
         * @param nBlocks  el numero de bloques de la celda (blocksX*blocksY*blocksZ)
         */
        public double[] upsample(double[][] lattices, int nBlocks) {
            if (lattices.length != compiled.fillerOrder.size()) {
                throw new IllegalArgumentException("faltan fillers: espero "
                        + compiled.fillerOrder.size() + " y me pasan " + lattices.length);
            }
            int latSize = params.latSize();
            double[] packed = new double[lattices.length * latSize];
            for (int f = 0; f < lattices.length; f++) {
                if (lattices[f].length != latSize) {
                    throw new IllegalArgumentException("el filler " + f + " tiene "
                            + lattices[f].length + " valores (espero " + latSize + ")");
                }
                System.arraycopy(lattices[f], 0, packed, f * latSize, latSize);
            }
            ensureLatBuffer(packed.length);
            ensureOutBuffer(nBlocks);
            upload(bufLat, packed);

            CL10.clSetKernelArg1p(kernel, 0, bufLat);
            CL10.clSetKernelArg1p(kernel, 1, bufPerms);
            CL10.clSetKernelArg1p(kernel, 2, bufOxys);
            CL10.clSetKernelArg1p(kernel, 3, bufAmps);
            CL10.clSetKernelArg1p(kernel, 4, bufLeafParams);
            CL10.clSetKernelArg1i(kernel, 5, params.firstX());
            CL10.clSetKernelArg1i(kernel, 6, params.firstY());
            CL10.clSetKernelArg1i(kernel, 7, params.firstZ());
            CL10.clSetKernelArg1i(kernel, 8, params.blocksX());
            CL10.clSetKernelArg1i(kernel, 9, params.blocksY());
            CL10.clSetKernelArg1i(kernel, 10, params.blocksZ());
            CL10.clSetKernelArg1p(kernel, 11, bufOut);
            CL10.clSetKernelArg1i(kernel, 12, nBlocks);

            PointerBuffer gws = MemoryUtil.memCallocPointer(1);
            gws.put(0, nBlocks);
            PointerBuffer lws = MemoryUtil.memCallocPointer(1);
            lws.put(0, 64);
            CL10.clEnqueueNDRangeKernel(queue, kernel, 1, null, gws, lws, null, null);
            CL10.clFinish(queue);
            MemoryUtil.memFree(gws);
            MemoryUtil.memFree(lws);

            ByteBuffer out = BufferUtils.createByteBuffer(nBlocks * 8);
            CL10.clEnqueueReadBuffer(queue, bufOut, true, 0L, out.asDoubleBuffer(), null, null);
            double[] res = new double[nBlocks];
            out.asDoubleBuffer().get(res);
            return res;
        }

        /**
         * [DELTA] La medula con el lattice YA empaquetado (fillerCount lattices de latSize
         * valores, seguidos). Es la via que usa el coral: evita copiar 1,25 MB por llamada.
         */
        public double[] upsample(double[] packed, int fillerCount, int latSize, int nBlocks) {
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
            CL10.clSetKernelArg1i(kernel, 5, params.firstX());
            CL10.clSetKernelArg1i(kernel, 6, params.firstY());
            CL10.clSetKernelArg1i(kernel, 7, params.firstZ());
            CL10.clSetKernelArg1i(kernel, 8, params.blocksX());
            CL10.clSetKernelArg1i(kernel, 9, params.blocksY());
            CL10.clSetKernelArg1i(kernel, 10, params.blocksZ());
            CL10.clSetKernelArg1p(kernel, 11, bufOut);
            CL10.clSetKernelArg1i(kernel, 12, nBlocks);

            PointerBuffer gws = MemoryUtil.memCallocPointer(1);
            gws.put(0, nBlocks);
            PointerBuffer lws = MemoryUtil.memCallocPointer(1);
            lws.put(0, 64);
            CL10.clEnqueueNDRangeKernel(queue, kernel, 1, null, gws, lws, null, null);
            CL10.clFinish(queue);
            MemoryUtil.memFree(gws);
            MemoryUtil.memFree(lws);

            ByteBuffer out = BufferUtils.createByteBuffer(nBlocks * 8);
            CL10.clEnqueueReadBuffer(queue, bufOut, true, 0L, out.asDoubleBuffer(), null, null);
            double[] res = new double[nBlocks];
            out.asDoubleBuffer().get(res);
            return res;
        }

        private void ensureLatBuffer(int doubles) {
            if (bufLat != 0 && bufLatDoubles == doubles) {
                return;
            }
            if (bufLat != 0) {
                CL10.clReleaseMemObject(bufLat);
            }
            bufLat = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_READ_ONLY, (long) doubles * 8, null);
            bufLatDoubles = doubles;
        }

        private void ensureOutBuffer(int doubles) {
            if (bufOut != 0 && bufOutDoubles == doubles) {
                return;
            }
            if (bufOut != 0) {
                CL10.clReleaseMemObject(bufOut);
            }
            bufOut = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_WRITE_ONLY, (long) doubles * 8, null);
            bufOutDoubles = doubles;
        }

        private void upload(long buf, double[] data) {
            ByteBuffer bb = BufferUtils.createByteBuffer(data.length * 8);
            bb.asDoubleBuffer().put(data);
            CL10.clEnqueueWriteBuffer(queue, buf, true, 0L, bb.asDoubleBuffer(), null, null);
        }
    }
}
