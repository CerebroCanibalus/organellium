// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

/**
 * [DELTA] EL PIPELINE RESIDENTE DEL CORAL: el campo <b>nunca sale de la VRAM</b>.
 *
 * <p><b>POR QUE EXISTE</b> (medido el 2026-10-23): la cadena vieja movia el campo por PCIe
 * <b>cuatro veces por celda</b> y ademas <b>compilaba el programa de la corona y el de la monda en
 * CADA celda</b>:
 * <pre>
 *   medula  -&gt; readback 6,3 MB (float x 1,57 M)
 *   corona  -&gt; SUBE el campo otra vez 6,3 MB   (+ clBuildProgram por celda)
 *   monda   -&gt; SUBE el campo otra vez 6,3 MB   (+ clBuildProgram por celda)
 *   rinon   -&gt; SUBE el campo otra vez 6,3 MB
 *   componer (CPU, 1,57 M iteraciones)  +  topes (CPU, 1,57 M)  +  volcar (98.304 set/chunk)
 * </pre>
 * Eso son ~30 MB host-&gt;device y ~11 MB device-&gt;host por celda, mas tres compilaciones de
 * programa. <b>Nada de eso es "el coste de la GPU": es coste de mover y de recompilar.</b>
 *
 * <p>AHORA: UN solo programa (compilado UNA vez), los buffers de la celda se crean UNA vez por hilo
 * y se reusan, y la cadena entera corre en la GPU:
 * <pre>
 *   medula -&gt; corona -&gt; monda -&gt; rinon -&gt; componer -&gt; reglas -&gt; topes -&gt; empaquetar
 *                                                                          |
 *                                              READBACK: solo las SECCIONES empaquetadas
 * </pre>
 * La CPU recibe los {@code long[]} ya empaquetados (el formato exacto de
 * {@code SimpleBitStorage}) y hace <b>una asignacion por seccion</b> en vez de 4.096
 * {@code set}. <b>La CPU no toca un solo bloque.</b>
 *
 * <p><b>LO QUE ESTA CLASE NO PUEDE QUITAR</b> (declarado): {@code PalettedContainer} y
 * {@code LevelChunkSection} son objetos Java; la <i>instalacion</i> de la seccion es una llamada de
 * CPU. Pero es 1 por seccion (24 por chunk), no 98.304 por chunk.
 *
 * <p><b>EL ORDEN DE LOS LONG</b>: el de vanilla, comprobado en
 * {@code build/_extract/net/minecraft/util/SimpleBitStorage.java} y en
 * {@code PalettedContainer.Strategy.getIndex}:
 * <pre>
 *   indice de bloque en la seccion = (y &lt;&lt; 8) | (z &lt;&lt; 4) | x      (Strategy(4))
 *   long = indice / valoresPorLong,  desplazamiento = (indice % valoresPorLong) * bits
 * </pre>
 * <b>Si esto se cambia, el mundo sale con los bloques barajados</b> (y el test de seccion lo caza).
 */
public final class OrganelliumCoralGpu {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** [DELTA] Gate del pipeline residente (`organellium.coral.gpu.residente`). */
    public static final boolean RESIDENTE =
            !"false".equalsIgnoreCase(System.getProperty("organellium.coral.gpu.residente", "true"));

    /**
     * [DELTA] TODOS los kernels de la celda en UN programa (una sola {@code clBuildProgram}).
     *
     * <p>El de la medula, el del rinon y el de las reglas NO estan aqui: dependen de la fuente
     * compilada (el arbol, la barrera) y ya se cachean por identidad. Estos cinco son fijos.
     */
    private static final String SRC = """
            #pragma OPENCL FP_CONTRACT OFF

            // ---- LA CORONA: la iso-altura por columna (el primer y, de arriba abajo, con
            // sustancia > umbral). Identica a OrganelliumGpuCorona (alli esta la version con
            // readback, que es la puerta de paridad).
            __kernel void corona(__global const float *field,
                                 __global const float *beard,
                                 const int blocksX,
                                 const int blocksY,
                                 const int blocksZ,
                                 const float threshold,
                                 __global int *heights) {
                int col = get_global_id(0);
                if (col >= blocksX * blocksZ) { return; }
                int x = col % blocksX;
                int z = col / blocksX;
                int h = -1;
                for (int y = blocksY - 1; y >= 0; y--) {
                    float v = field[x + blocksX * (y + blocksY * z)];
                    if (beard != 0) { v += beard[x + blocksX * (y + blocksY * z)]; }
                    if (v > threshold) { h = y; break; }
                }
                heights[col] = h;
            }

            // ---- LA MONDA: roca (1) o aire (0). La banda coherente bajo la corona manda; por
            // debajo, la regla de vanilla (sustancia > umbral).
            __kernel void monda(__global const float *field,
                                __global const float *beard,
                                __global const int *heights,
                                const int blocksX,
                                const int blocksY,
                                const int blocksZ,
                                const int banda,
                                const float threshold,
                                __global uchar *mascara) {
                int idx = get_global_id(0);
                if (idx >= blocksX * blocksY * blocksZ) { return; }
                int x = idx % blocksX;
                int y = (idx / blocksX) % blocksY;
                int z = idx / (blocksX * blocksY);
                int h = heights[x + blocksX * z];
                uchar solido = 0;
                if (h >= 0) {
                    if (y > h) {
                        solido = 0;
                    } else if (y >= h - banda) {
                        solido = 1;
                    } else {
                        float v = field[idx];
                        if (beard != 0) { v += beard[idx]; }
                        solido = (v > threshold) ? (uchar)1 : (uchar)0;
                    }
                }
                mascara[idx] = solido;
            }

            // ---- LA BASE: la monda (roca/aire) + el rinon (agua/lava) => un id de paleta.
            // Era un bucle de 1,57 M en la CPU (`OrganelliumCoralEscritura.componer`).
            __kernel void componer(__global const uchar *roca,
                                   __global const uchar *fluido,
                                   __global uchar *ids,
                                   const int idAire,
                                   const int idRoca,
                                   const int idAgua,
                                   const int idLava,
                                   const int n) {
                int i = get_global_id(0);
                if (i >= n) { return; }
                uchar r = roca[i];
                if (r != (uchar)0) {
                    ids[i] = (uchar)idRoca;
                } else {
                    uchar f = fluido[i];
                    ids[i] = (uchar)((f == (uchar)1) ? idAgua : ((f == (uchar)2) ? idLava : idAire));
                }
            }

            // ---- LOS TOPES: el bloque mas alto no-aire por columna (el WORLD_SURFACE_WG que
            // pide la maquina de estados de las reglas). Era un bucle de 1,57 M en la CPU.
            __kernel void topes(__global const uchar *ids,
                                const int blocksX,
                                const int blocksY,
                                const int blocksZ,
                                const int idAire,
                                __global int *topes) {
                int col = get_global_id(0);
                if (col >= blocksX * blocksZ) { return; }
                int x = col % blocksX;
                int z = col / blocksX;
                int t = -1;
                for (int y = blocksY - 1; y >= 0; y--) {
                    if (ids[x + blocksX * (y + blocksY * z)] != (uchar)idAire) { t = y; break; }
                }
                topes[col] = t;
            }

            // ---- EL EMPAQUETADO: ids -> long[] con el layout EXACTO de SimpleBitStorage, mas
            // las cuentas que vanilla recalcula con 4.096 `get` por seccion (recalcBlockCounts).
            //
            // [DELTA] (2026-10-26) UN WORK-GROUP POR SECCION, UN `long` POR WORK-ITEM.
            //
            // POR QUE (medido): antes era UN work-item por SECCION => 384 work-items con lws=64
            // = 6 work-groups en una GPU de 10 SMs = **1,25 % de ocupacion**, y cada uno hacia un
            // bucle SERIAL de 4.096 bloques con read-modify-write a `longs` (12 bloques comparten
            // el mismo long). Medido: 135 ms de media y 751 de maximo para 2,6 MB de trafico real
            // (suelo fisico 0,014 ms).
            //
            // AHORA: el `long` lo posee ENTERO un work-item (se arma en un REGISTRO a partir de
            // `valoresPorLong` ids contiguos) => una escritura, sin RMW y sin atomicos. Los
            // contadores se reducen en `__local` (un write por seccion, no 131k).
            //
            // EL ORDEN ES `((cz * secX + cx) * secY + sy)`: se documenta en Empaquetado.seccion
            // y el test de la seccion lo comprueba seccion a seccion. Si esto se cambia, el
            // mundo sale con los trozos intercambiados (y sin ningun error). (o_O)
            __kernel void empaquetar(__global const uchar *ids,
                                     __global const int *tabVacio,
                                     __global const int *tabFluido,
                                     __global const int *tabTickBloque,
                                     __global const int *tabTickFluido,
                                     const int blocksX,
                                     const int blocksY,
                                     const int blocksZ,
                                     const int bits,
                                     const int valoresPorLong,
                                     const int longsPorSeccion,
                                     const int secY,
                                     const int secX,
                                     __global long *longs,
                                     __global int *uniforme,
                                     __global int *noAire,
                                     __global int *ticking,
                                     __global int *tickingFluido,
                                     __global int *fluidoCuenta) {
                // `__local` en el PRIMER nivel del kernel (OpenCL 1.2). Tamano fijo = LWS (128).
                __local int naL[128];
                __local int nfL[128];
                __local int tkL[128];
                __local int tkfL[128];
                __local int uniL[128];

                int sec = get_group_id(0);
                int tid = get_local_id(0);
                int lws = get_local_size(0);
                int total = (blocksX / 16) * (blocksY / 16) * (blocksZ / 16);
                // `sec` es el MISMO para todo el grupo => o salen todos o no sale ninguno, asi
                // que el `barrier` de abajo nunca queda a medias. (ok)
                if (sec >= total) { return; }

                int sy = sec % secY;
                int resto = sec / secY;
                int cx = resto % secX;
                int cz = resto / secX;
                int base = sec * longsPorSeccion;

                int na = 0;
                int nf = 0;
                int tk = 0;
                int tkf = 0;
                int primero = -2;        // -2 = este work-item no toco ningun bloque
                int uniformeItem = 1;

                // `li` recorre los longs con paso `lws`: tids CONSECUTIVOS escriben longs
                // CONSECUTIVOS => escritura coalescida.
                for (int li = tid; li < longsPorSeccion; li += lws) {
                    long v = 0L;
                    for (int k = 0; k < valoresPorLong; k++) {
                        int i = li * valoresPorLong + k;
                        if (i >= 4096) { break; }    // el ultimo long va a medias
                        int x = i & 15;
                        int z = (i >> 4) & 15;
                        int y = i >> 8;
                        int lx = cx * 16 + x;
                        int ly = sy * 16 + y;
                        int lz = cz * 16 + z;
                        int id = ids[lx + blocksX * (ly + blocksY * lz)];
                        v |= ((long)id) << (k * bits);
                        if (primero == -2) {
                            primero = id;
                        } else if (id != primero) {
                            uniformeItem = 0;
                        }
                        if (tabVacio[id] != 0) {
                            na++;
                            if (tabTickBloque[id] != 0) { tk++; }
                        }
                        if (tabFluido[id] != 0) {
                            na++;
                            nf++;
                            if (tabTickFluido[id] != 0) { tkf++; }
                        }
                    }
                    longs[base + li] = v;
                }

                naL[tid] = na;
                nfL[tid] = nf;
                tkL[tid] = tk;
                tkfL[tid] = tkf;
                uniL[tid] = (uniformeItem == 1) ? primero : -1;
                barrier(CLK_LOCAL_MEM_FENCE);
                if (tid == 0) {
                    int a = 0;
                    int f = 0;
                    int t = 0;
                    int tf = 0;
                    int uni = -2;
                    for (int w = 0; w < lws; w++) {
                        a += naL[w];
                        f += nfL[w];
                        t += tkL[w];
                        tf += tkfL[w];
                        int u = uniL[w];
                        if (u == -2) { continue; }      // work-item sin longs: neutro
                        if (u < 0) {
                            uni = -1;
                        } else if (uni == -2) {
                            uni = u;
                        } else if (uni != u) {
                            uni = -1;
                        }
                    }
                    uniforme[sec] = (uni == -2) ? -1 : uni;
                    noAire[sec] = a;
                    ticking[sec] = t;
                    tickingFluido[sec] = tf;
                    fluidoCuenta[sec] = f;
                }
            }
            """;

    // ---- los programas (una vez por proceso) ----

    private static long prog;
    private static long kCorona;
    private static long kMonda;
    private static long kComponer;
    private static long kTopes;
    private static long kEmpaquetar;
    // [DELTA] (2026-10-26) SUB-MEDICION DEL HOST EN `empaquetar` (ver `empaquetarEncolar`).
    // La ventana entera no distingue "crear tablas" de "leer de vuelta": estos tres la parten.
    private static final java.util.concurrent.atomic.AtomicLong EMP_TABLAS_NS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong EMP_DISPATCH_NS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong EMP_READS_NS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong EMP_N =
            new java.util.concurrent.atomic.AtomicLong();

    private OrganelliumCoralGpu() {
    }

    private static void asegurarPrograma(OrganelliumGpuDevice dev) {
        if (prog != 0) {
            return;
        }
        synchronized (OrganelliumCoralGpu.class) {
            if (prog != 0) {
                return;
            }
            IntBuffer err = BufferUtils.createIntBuffer(1);
            long p = CL10.clCreateProgramWithSource(dev.context(), new CharSequence[]{SRC}, err);
            if (p == 0 || err.get(0) != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clCreateProgramWithSource(coral gpu) fallo (err="
                        + err.get(0) + ")");
            }
            PointerBuffer devs = MemoryUtil.memCallocPointer(1);
            devs.put(0, dev.device());
            int buildErr = CL10.clBuildProgram(p, devs, "", null, 0);
            MemoryUtil.memFree(devs);
            if (buildErr != CL10.CL_SUCCESS) {
                dev.logBuildError(p, buildErr);
                throw new IllegalStateException("clBuildProgram(coral gpu) fallo (err="
                        + buildErr + ")");
            }
            IntBuffer kErr = BufferUtils.createIntBuffer(1);
            kCorona = CL10.clCreateKernel(p, "corona", kErr);
            kMonda = CL10.clCreateKernel(p, "monda", kErr);
            kComponer = CL10.clCreateKernel(p, "componer", kErr);
            kTopes = CL10.clCreateKernel(p, "topes", kErr);
            kEmpaquetar = CL10.clCreateKernel(p, "empaquetar", kErr);
            if (kCorona == 0 || kMonda == 0 || kComponer == 0 || kTopes == 0 || kEmpaquetar == 0) {
                throw new IllegalStateException("clCreateKernel(coral gpu) fallo (err="
                        + kErr.get(0) + ")");
            }
            LOGGER.info("[W-GPU coral] pipeline residente compilado ({} chars, 5 kernels)",
                    SRC.length());
            prog = p;
        }
    }

    /**
     * [DELTA] LOS BUFFERS DE UNA CELDA, POR HILO Y REUSADOS.
     *
     * <p>POR QUE POR HILO: dos celdas pueden estar en vuelo a la vez (el latido del Corazon y la
     * produccion a demanda del hilo de worldgen). Compartir un buffer de 6,3 MB entre las dos
     * mezclaria los dos campos. Antes la sesion de la medula compartia `bufLat`/`bufOut` entre
     * TODAS las celdas: era una carrera latente.
     *
     * <p>POR QUE REUSADOS: `clCreateBuffer` es una llamada al driver; siete por celda eran siete
     * llamadas y siete asignaciones de VRAM por celda.
     */
    public static final class Construccion implements AutoCloseable {
        private final int nBlocks;
        private final int nCols;
        private final int secX;
        private final int secY;
        private final int secZ;
        private final int bits;
        private final int longsPorSec;

        // device
        private long bufField;
        private long bufLat;
        private int bufLatFloats;
        /** [DELTA] (2026-10-26) la barba de la celda (0 = sin estructuras cerca). */
        private long bufBeard;
        private int bufBeardFloats;
        private long bufHeights;
        /** [DELTA] (2026-10-26) Bytes de VRAM de esta construccion (para {@link GpuTelemetria}). */
        private long vramBytes;
        private long bufRoca;
        private long bufFluido;
        private long bufIds;
        private long bufTopes;
        private long bufLongs;
        private long bufUniforme;
        private long bufNoAire;
        private long bufTicking;
        private long bufTickingFluido;
        private long bufFluidoCuenta;
        private boolean cerrado;

        // host (los que la CPU necesita de verdad)
        public final int[] alturas;
        public final int[] topes;
        public final int[] uniforme;
        public final int[] noAire;
        public final int[] ticking;
        public final int[] tickingFluido;
        public final int[] fluidoCuenta;
        public final long[] longs;

        public long bufFluido() {
            return this.bufFluido;
        }

        /** [DELTA] El buffer del lattice (fillerCount x latSize floats), reusado por celda. */
        public long bufLat(int floats) {
            if (this.bufLat != 0 && this.bufLatFloats == floats) {
                return this.bufLat;
            }
            if (this.bufLat != 0) {
                CL10.clReleaseMemObject(this.bufLat);
            }
            this.bufLat = CL10.clCreateBuffer(OrganelliumGpuDevice.get().context(),
                    (long) CL10.CL_MEM_READ_ONLY, (long) floats * 4L, null);
            this.bufLatFloats = floats;
            if (this.bufLat == 0) {
                throw new IllegalStateException("clCreateBuffer(lattice) fallo: " + floats
                        + " floats (o_O)");
            }
            return this.bufLat;
        }

        public long bufRoca() {
            return this.bufRoca;
        }

        /**
         * [DELTA] (2026-10-26) EL BUFFER DE LA BARBA (o 0 = sin barba).
         *
         * <p>Los kernels `corona`/`monda` ya la suman (`if (beard != 0) v += beard[...]`), asi que
         * basta con subirla. Se reusa entre celdas, como el lattice. Solo se crea cuando hay
         * estructura cerca (~4 % de las celdas), y con {@code null} devuelve 0 => el kernel toma
         * la rama sin barba, que es la que llevaba hasta hoy. (o_O)
         */
        public long bufBeard(float[] beard) {
            if (beard == null) {
                return 0L;
            }
            if (this.bufBeard == 0 || this.bufBeardFloats != beard.length) {
                if (this.bufBeard != 0) {
                    CL10.clReleaseMemObject(this.bufBeard);
                }
                this.bufBeard = CL10.clCreateBuffer(OrganelliumGpuDevice.get().context(),
                        (long) CL10.CL_MEM_READ_ONLY, (long) beard.length * 4L, null);
                this.bufBeardFloats = beard.length;
                if (this.bufBeard == 0) {
                    throw new IllegalStateException("clCreateBuffer(barba) fallo: "
                            + beard.length + " floats (o_O)");
                }
            }
            java.nio.FloatBuffer fb = org.lwjgl.BufferUtils.createFloatBuffer(beard.length);
            fb.put(beard).flip();
            int e = CL10.clEnqueueWriteBuffer(OrganelliumGpuDevice.get().queue(), this.bufBeard,
                    true, 0L, fb, (org.lwjgl.PointerBuffer) null, (org.lwjgl.PointerBuffer) null);
            if (e != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clEnqueueWriteBuffer(barba) fallo (err=" + e + ")");
            }
            return this.bufBeard;
        }

        Construccion(OrganelliumGpuDevice dev, int blocksX, int blocksY, int blocksZ, int bits) {
            this.nBlocks = blocksX * blocksY * blocksZ;
            this.nCols = blocksX * blocksZ;
            this.secX = blocksX / 16;
            this.secY = blocksY / 16;
            this.secZ = blocksZ / 16;
            this.bits = bits;
            this.longsPorSec = (4096 + (64 / bits) - 1) / (64 / bits);
            long ctx = dev.context();
            this.bufField = CL10.clCreateBuffer(ctx, CL10.CL_MEM_READ_WRITE,
                    (long) this.nBlocks * 4L, null);
            this.bufHeights = CL10.clCreateBuffer(ctx, CL10.CL_MEM_READ_WRITE,
                    (long) this.nCols * 4L, null);
            this.bufRoca = CL10.clCreateBuffer(ctx, CL10.CL_MEM_READ_WRITE, (long) this.nBlocks, null);
            this.bufFluido = CL10.clCreateBuffer(ctx, CL10.CL_MEM_READ_WRITE, (long) this.nBlocks, null);
            this.bufIds = CL10.clCreateBuffer(ctx, CL10.CL_MEM_READ_WRITE, (long) this.nBlocks, null);
            this.bufTopes = CL10.clCreateBuffer(ctx, CL10.CL_MEM_READ_WRITE,
                    (long) this.nCols * 4L, null);
            int secTotal = this.secX * this.secY * this.secZ;
            this.bufLongs = CL10.clCreateBuffer(ctx, CL10.CL_MEM_READ_WRITE,
                    (long) secTotal * this.longsPorSec * 8L, null);
            this.bufUniforme = CL10.clCreateBuffer(ctx, CL10.CL_MEM_READ_WRITE,
                    (long) secTotal * 4L, null);
            this.bufNoAire = CL10.clCreateBuffer(ctx, CL10.CL_MEM_READ_WRITE,
                    (long) secTotal * 4L, null);
            this.bufTicking = CL10.clCreateBuffer(ctx, CL10.CL_MEM_READ_WRITE,
                    (long) secTotal * 4L, null);
            this.bufTickingFluido = CL10.clCreateBuffer(ctx, CL10.CL_MEM_READ_WRITE,
                    (long) secTotal * 4L, null);
            this.bufFluidoCuenta = CL10.clCreateBuffer(ctx, CL10.CL_MEM_READ_WRITE,
                    (long) secTotal * 4L, null);
            this.alturas = new int[this.nCols];
            this.topes = new int[this.nCols];
            this.uniforme = new int[secTotal];
            this.noAire = new int[secTotal];
            this.ticking = new int[secTotal];
            this.tickingFluido = new int[secTotal];
            this.fluidoCuenta = new int[secTotal];
            this.longs = new long[secTotal * this.longsPorSec];
            // [DELTA] (2026-10-26) TELEMETRIA: la VRAM de ESTA construccion (una celda). Es la
            // cifra que hay que vigilar: con el pipeline de dos celdas y el pool de staging, el
            // total es ~2x esto + staging. Si `vramPico` se acerca a la VRAM de la tarjeta, se
            // bajan las celdas en vuelo, no se adivina.
            this.vramBytes = (long) this.nBlocks * 7L            // field(4) + roca + fluido + ids
                    + (long) this.nCols * 8L                        // heights(4) + topes(4)
                    + (long) secTotal * ((long) this.longsPorSec * 8L + 20L);   // longs + 5 x int
            GpuTelemetria.vramAlta(this.vramBytes);
            if (this.bufField == 0 || this.bufLongs == 0 || this.bufIds == 0) {
                throw new IllegalStateException("clCreateBuffer(coral gpu) fallo: la VRAM no "
                        + "alcanza para la celda (" + this.nBlocks + " bloques) (o_O)");
            }
        }

        public long bufField() {
            return this.bufField;
        }

        public long bufIds() {
            return this.bufIds;
        }

        public long bufTopes() {
            return this.bufTopes;
        }

        /**
         * [DELTA] (2026-10-26) El buffer de ALTURAS de la corona (bx*bz ints). Lo escribe `corona`
         * y lo lee el cull del `rinon`: no cuesta ninguna subida extra.
         */
        public long bufHeights() {
            return this.bufHeights;
        }

        public int bits() {
            return this.bits;
        }

        /** [DELTA] (2026-10-26) Secciones totales de la celda (secX * secY * secZ). */
        public int secTotal() {
            return this.secX * this.secY * this.secZ;
        }

        /**
         * [DELTA] (2026-10-26) LAS 4 TABLAS DE CUENTAS, UNA VEZ POR CONSTRUCCION.
         *
         * <p>POR QUE: `empaquetarEncolar` creaba y liberaba **4 `clCreateBuffer` POR CELDA** para
         * unas tablas que solo dependen de la PALETA (constante del mundo). `clCreateBuffer` no es
         * gratis y el driver puede sincronizar con la cola — justo cuando el pipeline va por
         * delante y mas caro sale. Medido: la ventana de `empaquetar` es 26-40 ms en el lattice
         * normal y 53-101 en el grueso, con el kernel aislado en 3 ms => casi todo es host, no GPU.
         *
         * <p>`hashTablas` identifica el CONTENIDO de las tablas (no la identidad de los arrays, que
         * se recrean por celda): si cambia la paleta, se rehacen. (μ_μ)
         */
        private long bVacio;
        private long bFluido;
        private long bTk;
        private long bTkf;
        private long hashTablas;

        private static long hashDe(int[] a, int[] b, int[] c, int[] d) {
            long h = 1125899906842597L;
            for (int[] x : new int[][]{a, b, c, d}) {
                for (int v : x) {
                    h = 31L * h + v;
                }
            }
            return h == 0L ? 1L : h;
        }

        /** [DELTA] Las 4 tablas en VRAM, creadas la primera vez y reusadas en cada celda. */
        long[] tablasEnDevice(OrganelliumGpuDevice dev, int[] vacio, int[] fluido,
                              int[] tickBloque, int[] tickFluido) {
            long h = hashDe(vacio, fluido, tickBloque, tickFluido);
            if (this.bVacio != 0 && this.hashTablas == h) {
                return new long[]{this.bVacio, this.bFluido, this.bTk, this.bTkf};
            }
            for (long b : new long[]{this.bVacio, this.bFluido, this.bTk, this.bTkf}) {
                if (b != 0) {
                    CL10.clReleaseMemObject(b);
                }
            }
            IntBuffer err = BufferUtils.createIntBuffer(1);
            this.bVacio = ints(dev.context(), vacio, err);
            this.bFluido = ints(dev.context(), fluido, err);
            this.bTk = ints(dev.context(), tickBloque, err);
            this.bTkf = ints(dev.context(), tickFluido, err);
            this.hashTablas = h;
            if (this.bVacio == 0 || this.bFluido == 0 || this.bTk == 0 || this.bTkf == 0) {
                throw new IllegalStateException("clCreateBuffer(tablas de cuentas) fallo (o_O)");
            }
            return new long[]{this.bVacio, this.bFluido, this.bTk, this.bTkf};
        }

        @Override
        public void close() {
            if (this.cerrado) {
                return;
            }
            this.cerrado = true;
            GpuTelemetria.vramBaja(this.vramBytes);
            for (long b : new long[]{this.bVacio, this.bFluido, this.bTk, this.bTkf}) {
                if (b != 0) {
                    CL10.clReleaseMemObject(b);
                }
            }
            this.bVacio = 0;
            this.bFluido = 0;
            this.bTk = 0;
            this.bTkf = 0;
            this.hashTablas = 0;
            for (long b : new long[]{this.bufField, this.bufLat, this.bufHeights, this.bufRoca,
                    this.bufFluido, this.bufIds, this.bufTopes, this.bufLongs, this.bufUniforme,
                    this.bufNoAire, this.bufTicking, this.bufTickingFluido, this.bufFluidoCuenta,
                    this.bufBeard}) {
                if (b != 0) {
                    CL10.clReleaseMemObject(b);
                }
            }
            this.bufField = 0;
            this.bufLat = 0;
            this.bufLatFloats = 0;
            this.bufHeights = 0;
            this.bufRoca = 0;
            this.bufFluido = 0;
            this.bufIds = 0;
            this.bufTopes = 0;
            this.bufLongs = 0;
            this.bufUniforme = 0;
            this.bufNoAire = 0;
            this.bufTicking = 0;
            this.bufTickingFluido = 0;
            this.bufFluidoCuenta = 0;
            this.bufBeard = 0;
            this.bufBeardFloats = 0;
        }
    }

    /** [DELTA] El valor por defecto de `valoresPorLong` con 8 bits (el ancho del atlas interno). */
    private static final ThreadLocal<Construccion> POR_HILO = new ThreadLocal<>();

    /**
     * [DELTA] (2026-10-23) EL SEGUNDO JUEGO DE BUFFERS (el doble buffer del pipeline de dos celdas).
     *
     * <p><b>POR QUE HACEN FALTA DOS</b> (leido en `ensamblarResidente`): las 8 etapas de una celda son
     * DEPENDIENTES, asi que el unico solapamiento posible es ENTRE CELDAS: mientras la celda N ocupa
     * el juego A (la GPU trabaja en ella), la N+1 llena el B. Con un solo juego, la N+1 no puede
     * empezar hasta que la N suelte el campo.
     *
     * <p><b>LA LANDMINE QUE ESTO EVITA</b>: el `Empaquetado` ya tuvo un bug de aliasing (arrays
     * compartidos entre celdas). Dos juegos SEPARADOS, y un test que comprueba que los handles no se
     * solapan, es la unica forma de que el pipeline no se pise.
     */
    private static final ThreadLocal<Construccion> POR_HILO_B = new ThreadLocal<>();

    /**
     * [DELTA] La construccion de este hilo, dimensionada para la celda (se reusa).
     *
     * <p>El ANCHO DE BITS entra aqui porque decide el largo de la seccion empaquetada
     * ({@code (4096 + vpl - 1) / vpl} longs): con 4 bits son 256 longs y con 8 son 512. Si cambia
     * (otra paleta: otro mundo), la construccion se rehace.
     */
    public static Construccion construccion(OrganelliumGpuDevice dev, int bx, int by, int bz,
                                            int bits) {
        Construccion c = POR_HILO.get();
        if (c != null && c.nBlocks == bx * by * bz && c.bits == bits) {
            return c;
        }
        if (c != null) {
            // [DELTA] (2026-10-30) CERRAR LA ANTERIOR ANTES DE REEMPLAZARLA, Y SACARLA DEL
            // ThreadLocal. `close()` libera los buffers de OpenCL de la celda; si se hace
            // `POR_HILO.set(nueva)` sin cerrar, la vieja se tira con sus ~10 MB dentro (la fuga
            // medida: el proceso moria a los ~100 s con 3 GB nativos). Y si se cierra pero NO se
            // remueve, `POR_HILO.get()` devuelve el objeto YA CERRADO y el siguiente `close()` lo
            // libera otra vez => EXCEPTION_ACCESS_VIOLATION en clReleaseMemObject (landmine 44). (x_x)
            c.close();
            POR_HILO.remove();
        }
        c = new Construccion(dev, bx, by, bz, bits);
        POR_HILO.set(c);
        return c;
    }

    /**
     * [DELTA] (2026-10-23) EL JUEGO B del doble buffer (ver {@link #POR_HILO_B}).
     *
     * <p>Misma cache por hilo y mismas dimensiones que {@link #construccion}, pero en OTROS buffers.
     * El pipeline de dos celdas usa A para la celda en curso y B para la siguiente.
     */
    public static Construccion construccionB(OrganelliumGpuDevice dev, int bx, int by, int bz,
                                             int bits) {
        Construccion c = POR_HILO_B.get();
        if (c != null && c.nBlocks == bx * by * bz && c.bits == bits) {
            return c;
        }
        if (c != null) {
            // [DELTA] (2026-10-30) Idem para el juego B: cerrar Y sacar del ThreadLocal, o el
            // siguiente `close()` libera el mismo handle dos veces. (x_x)
            c.close();
            POR_HILO_B.remove();
        }
        c = new Construccion(dev, bx, by, bz, bits);
        POR_HILO_B.set(c);
        return c;
    }

    // ---- LAS ETAPAS (todas escriben en VRAM; ninguna vuelve a la CPU) ----

    /**
     * [DELTA] Sube los ids de una celda (lo usa la PUERTA de la seccion empaquetada y el camino
     * de respaldo; en produccion los ids los produce {@code componer} + {@code reglas} en la GPU).
     */
    public static void subirIds(OrganelliumGpuDevice dev, Construccion cons, byte[] ids) {
        ByteBuffer bb = BufferUtils.createByteBuffer(cons.nBlocks);
        bb.put(ids);
        bb.flip();
        CL10.clEnqueueWriteBuffer(dev.queue(), cons.bufIds, true, 0L, bb, null, null);
    }

    /** [DELTA] Sube el CAMPO de una celda (lo usa la PUERTA de paridad del camino residente). */
    public static void subirCampo(OrganelliumGpuDevice dev, Construccion cons, float[] campo) {
        ByteBuffer bb = BufferUtils.createByteBuffer(cons.nBlocks * 4);
        bb.asFloatBuffer().put(campo);
        CL10.clEnqueueWriteBuffer(dev.queue(), cons.bufField, true, 0L, bb, null, null);
    }

    /** [DELTA] corona: escribe las alturas en la VRAM ({@code cons.alturas} es la copia del host). */
    public static void corona(OrganelliumGpuDevice dev, Construccion cons, long bufBeard,
                              int bx, int by, int bz, float threshold) {
        asegurarPrograma(dev);
        CL10.clSetKernelArg1p(kCorona, 0, cons.bufField);
        CL10.clSetKernelArg1p(kCorona, 1, bufBeard);
        CL10.clSetKernelArg1i(kCorona, 2, bx);
        CL10.clSetKernelArg1i(kCorona, 3, by);
        CL10.clSetKernelArg1i(kCorona, 4, bz);
        CL10.clSetKernelArg1f(kCorona, 5, threshold);
        CL10.clSetKernelArg1p(kCorona, 6, cons.bufHeights);
        dispatch(dev, kCorona, cons.nCols, "corona");
        IntBuffer out = BufferUtils.createIntBuffer(cons.nCols);
        // [DELTA] (2026-10-26) TELEMETRIA: LA PRIMERA lectura de la cadena. En una cola in-order
        // esta espera absorbe TODO lo que se haya encolado antes (la medula, por ejemplo) => su
        // latencia no dice "cuanto tarda corona", dice "cuanto tarda todo lo anterior".
        long tLectura = System.nanoTime();
        CL10.clEnqueueReadBuffer(dev.queue(), cons.bufHeights, true, 0L, out, null, null);
        GpuTelemetria.lectura(cons.nCols * 4L, System.nanoTime() - tLectura);
        // [DELTA] 28/10 peaje: EL readback bloqueante de la cadena (drena todo lo anterior). (x_x)
        GpuPeajes.lectura(cons.nCols * 4L, tLectura);
        out.get(cons.alturas);
    }

    /**
     * [DELTA] (2026-10-28, ADR-0027 D1) UNA COPIA DE ALTURAS EN VUELO: destino + evento de la
     * copia. El que la recibe la consume cuando el HOST necesita las alturas, no antes. (x_x)
     */
    public static final class CopiaAlturas {
        private final IntBuffer dst;
        private final PointerBuffer evento;

        CopiaAlturas(IntBuffer dst, PointerBuffer evento) {
            this.dst = dst;
            this.evento = evento;
        }
    }

    /**
     * [DELTA] (2026-10-28) `corona` SIN BLOQUEAR (ADR-0027 D1): el kernel se encola con su evento y
     * la copia va a la COLA DE DESCARGA con `event_wait_list` = ese kernel, `blocking=false`.
     *
     * <p>Devuelve {@code null} si el flag esta apagado o algo falla: el llamador usa `corona`, la
     * de siempre. Nunca cambia el resultado, solo CUANDO se espera.
     */
    public static CopiaAlturas coronaAsync(OrganelliumGpuDevice dev, Construccion cons,
                                           long bufBeard, int bx, int by, int bz, float threshold) {
        if (!OrganelliumGpuDevice.DESCARGA_ASYNC) {
            return null;
        }
        asegurarPrograma(dev);
        CL10.clSetKernelArg1p(kCorona, 0, cons.bufField);
        CL10.clSetKernelArg1p(kCorona, 1, bufBeard);
        CL10.clSetKernelArg1i(kCorona, 2, bx);
        CL10.clSetKernelArg1i(kCorona, 3, by);
        CL10.clSetKernelArg1i(kCorona, 4, bz);
        CL10.clSetKernelArg1f(kCorona, 5, threshold);
        CL10.clSetKernelArg1p(kCorona, 6, cons.bufHeights);
        PointerBuffer evK = MemoryUtil.memAllocPointer(1);
        PointerBuffer gws = MemoryUtil.memCallocPointer(1);
        gws.put(0, ((long) cons.nCols + 63L) / 64L * 64L);
        PointerBuffer lws = MemoryUtil.memCallocPointer(1);
        lws.put(0, 64);
        long tEnq = GpuPeajes.t0();
        int e = CL10.clEnqueueNDRangeKernel(dev.queue(), kCorona, 1, null, gws, lws, null, evK);
        GpuPeajes.encolar(tEnq);
        MemoryUtil.memFree(gws);
        MemoryUtil.memFree(lws);
        if (e != CL10.CL_SUCCESS) {
            MemoryUtil.memFree(evK);
            return null;
        }
        IntBuffer out = BufferUtils.createIntBuffer(cons.nCols);
        PointerBuffer evC = MemoryUtil.memAllocPointer(1);
        // LA COPIA: otra cola, dependencia SOLO del kernel de la corona. (o_-)
        int r = CL10.clEnqueueReadBuffer(dev.colaBajada(), cons.bufHeights, false, 0L, out, evK, evC);
        MemoryUtil.memFree(evK);
        if (r != CL10.CL_SUCCESS) {
            MemoryUtil.memFree(evC);
            return null;
        }
        GpuPeajes.lectura(cons.nCols * 4L, 0L);
        return new CopiaAlturas(out, evC);
    }

    /** [DELTA] (2026-10-28) Espera la copia y deja `cons.alturas` listo (la UNICA espera de D1). */
    public static void recogerAlturas(Construccion cons, CopiaAlturas p) {
        long t = System.nanoTime();
        CL10.clWaitForEvents(p.evento);
        GpuPeajes.espera(t);
        p.dst.get(cons.alturas);
        MemoryUtil.memFree(p.evento);
    }

    /** [DELTA] monda: la mascara de roca en la VRAM. */
    public static void monda(OrganelliumGpuDevice dev, Construccion cons, long bufBeard,
                             int bx, int by, int bz, int banda, float threshold) {
        asegurarPrograma(dev);
        CL10.clSetKernelArg1p(kMonda, 0, cons.bufField);
        CL10.clSetKernelArg1p(kMonda, 1, bufBeard);
        CL10.clSetKernelArg1p(kMonda, 2, cons.bufHeights);
        CL10.clSetKernelArg1i(kMonda, 3, bx);
        CL10.clSetKernelArg1i(kMonda, 4, by);
        CL10.clSetKernelArg1i(kMonda, 5, bz);
        CL10.clSetKernelArg1i(kMonda, 6, banda);
        CL10.clSetKernelArg1f(kMonda, 7, threshold);
        CL10.clSetKernelArg1p(kMonda, 8, cons.bufRoca);
        dispatch(dev, kMonda, cons.nBlocks, "monda");
    }

    /** [DELTA] componer: roca + fluido =&gt; ids (en la VRAM). */
    public static void componer(OrganelliumGpuDevice dev, Construccion cons,
                                int idAire, int idRoca, int idAgua, int idLava) {
        asegurarPrograma(dev);
        CL10.clSetKernelArg1p(kComponer, 0, cons.bufRoca);
        CL10.clSetKernelArg1p(kComponer, 1, cons.bufFluido);
        CL10.clSetKernelArg1p(kComponer, 2, cons.bufIds);
        CL10.clSetKernelArg1i(kComponer, 3, idAire);
        CL10.clSetKernelArg1i(kComponer, 4, idRoca);
        CL10.clSetKernelArg1i(kComponer, 5, idAgua);
        CL10.clSetKernelArg1i(kComponer, 6, idLava);
        CL10.clSetKernelArg1i(kComponer, 7, cons.nBlocks);
        dispatch(dev, kComponer, cons.nBlocks, "componer");
    }

    /** [DELTA] topes: el ultimo bloque no-aire por columna (a la VRAM y al host, 4.096 ints). */
    public static void topes(OrganelliumGpuDevice dev, Construccion cons, int bx, int by, int bz,
                             int idAire) {
        asegurarPrograma(dev);
        CL10.clSetKernelArg1p(kTopes, 0, cons.bufIds);
        CL10.clSetKernelArg1i(kTopes, 1, bx);
        CL10.clSetKernelArg1i(kTopes, 2, by);
        CL10.clSetKernelArg1i(kTopes, 3, bz);
        CL10.clSetKernelArg1i(kTopes, 4, idAire);
        CL10.clSetKernelArg1p(kTopes, 5, cons.bufTopes);
        dispatch(dev, kTopes, cons.nCols, "topes");
        // [DELTA] (2026-10-23) SIN READBACK: el consumidor (`aplicarEn`) lee el BUFFER de la GPU.
        // La copia al host de 4.096 ints era un viaje de PCIe (y un stall) que nadie usaba.
    }

    /**
     * [DELTA] EL EMPAQUETADO: la ultima etapa. Devuelve la seccion ya en el formato de
     * {@code SimpleBitStorage} y las cuentas de vanilla.
     */
    /**
     * [DELTA] (2026-10-26) <b>ENCOLAR `empaquetar` SIN ESPERAR.</b> Devuelve el `cl_event` de la
     * ultima lectura (la de `bufLongs`).
     *
     * <p>POR QUE: el productor hacia `empaquetar` + esperar, y esa espera incluye TODO el trabajo
     * GPU de la celda (cola in-order). Con el split, el productor encola la celda N, y mientras la
     * GPU la hace, atiende la N+1; la espera se paga **cuando ya esta cumplida**.
     *
     * <p>Las 4 tablas de cuentas se liberan al volver: OpenCL **retiene** el objeto hasta que el
     * comando encolado termina, asi que liberar aqui es seguro (spec: la liberacion se difiere).
     */
    public static long empaquetarEncolar(OrganelliumGpuDevice dev, Construccion cons,
                                         int bx, int by, int bz,
                                         int[] tabVacio, int[] tabFluido, int[] tabTickBloque,
                                         int[] tabTickFluido,
                                         ByteBuffer staging, IntBuffer[] cuentas) {
        asegurarPrograma(dev);
        int bits = cons.bits;
        int valoresPorLong = 64 / bits;
        int longsPorSec = cons.longsPorSec;
        if (longsPorSec != (4096 + valoresPorLong - 1) / valoresPorLong) {
            throw new IllegalStateException("la construccion del coral no cuadra con sus bits ("
                    + bits + ") (o_O)");
        }
        long tTab0 = System.nanoTime();
        long[] tab = cons.tablasEnDevice(dev, tabVacio, tabFluido, tabTickBloque, tabTickFluido);
        long bVacio = tab[0];
        long bFluido = tab[1];
        long bTk = tab[2];
        long bTkf = tab[3];
        long tTab = System.nanoTime() - tTab0;
        {
            CL10.clSetKernelArg1p(kEmpaquetar, 0, cons.bufIds);
            CL10.clSetKernelArg1p(kEmpaquetar, 1, bVacio);
            CL10.clSetKernelArg1p(kEmpaquetar, 2, bFluido);
            CL10.clSetKernelArg1p(kEmpaquetar, 3, bTk);
            CL10.clSetKernelArg1p(kEmpaquetar, 4, bTkf);
            CL10.clSetKernelArg1i(kEmpaquetar, 5, bx);
            CL10.clSetKernelArg1i(kEmpaquetar, 6, by);
            CL10.clSetKernelArg1i(kEmpaquetar, 7, bz);
            CL10.clSetKernelArg1i(kEmpaquetar, 8, bits);
            CL10.clSetKernelArg1i(kEmpaquetar, 9, valoresPorLong);
            CL10.clSetKernelArg1i(kEmpaquetar, 10, longsPorSec);
            CL10.clSetKernelArg1i(kEmpaquetar, 11, cons.secY);
            CL10.clSetKernelArg1i(kEmpaquetar, 12, cons.secX);
            CL10.clSetKernelArg1p(kEmpaquetar, 13, cons.bufLongs);
            CL10.clSetKernelArg1p(kEmpaquetar, 14, cons.bufUniforme);
            CL10.clSetKernelArg1p(kEmpaquetar, 15, cons.bufNoAire);
            CL10.clSetKernelArg1p(kEmpaquetar, 16, cons.bufTicking);
            CL10.clSetKernelArg1p(kEmpaquetar, 17, cons.bufTickingFluido);
            CL10.clSetKernelArg1p(kEmpaquetar, 18, cons.bufFluidoCuenta);
            int secTotal = cons.secX * cons.secY * cons.secZ;
            long tDis0 = System.nanoTime();
            dispatchLws(dev, kEmpaquetar, (long) secTotal * 128L, 128, "empaquetar");
            long tDis = System.nanoTime() - tDis0;

            long tRd0 = System.nanoTime();
            long[] bufs = {cons.bufUniforme, cons.bufNoAire, cons.bufTicking,
                    cons.bufTickingFluido, cons.bufFluidoCuenta};
            for (int i = 0; i < bufs.length; i++) {
                CL10.clEnqueueReadBuffer(dev.queue(), bufs[i], false, 0L, cuentas[i], null, null);
            }
            // [DELTA] 28/10 peaje: 5 lecturas no bloqueantes; la espera se paga en el evento. (x_x)
            GpuPeajes.lectura((long) bufs.length * cons.secTotal() * 4L, 0L);
            PointerBuffer ev = MemoryUtil.memAllocPointer(1);
            long leido;
            try {
                CL10.clEnqueueReadBuffer(dev.queue(), cons.bufLongs, false, 0L, staging, null, ev);
                leido = ev.get(0);
                GpuPeajes.lectura((long) cons.longs.length * 8L, 0L);   // [DELTA] 28/10 peaje (x_x)
            } finally {
                MemoryUtil.memFree(ev);
            }
            long tRd = System.nanoTime() - tRd0;
            // [DELTA] (2026-10-26) LA VENTANA DE `empaquetar` ERA UNA CAJA NEGRA. Se medía entera
            // (26-40 ms en el lattice normal, 53-101 en el grueso) con el kernel aislado en 3 ms,
            // asi que el host se lleva casi todo — pero sin saber QUE del host. Estos tres
            // contadores lo parten: tablas / dispatch / readbacks. (o_O)
            EMP_TABLAS_NS.addAndGet(tTab);
            EMP_DISPATCH_NS.addAndGet(tDis);
            EMP_READS_NS.addAndGet(tRd);
            long n = EMP_N.incrementAndGet();
            if ((n & 31L) == 0L) {
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU empaquetar] host medio en {} celdas: tablas={}us dispatch={}us"
                                + " readbacks={}us (kernel aparte)",
                        n, EMP_TABLAS_NS.get() / n / 1000L, EMP_DISPATCH_NS.get() / n / 1000L,
                        EMP_READS_NS.get() / n / 1000L);
            }
            return leido;
        }
    }

    /**
     * [DELTA] (2026-10-26) ESPERAR el evento de {@link #empaquetarEncolar} y construir el
     * {@code Empaquetado}. Si el evento ya se cumplio (lo normal con el pipeline), esto no espera.
     */
    public static OrganelliumCoralEscritura.Empaquetado empaquetarCosechar(
            Construccion cons, ByteBuffer staging, long evento, IntBuffer[] cuentas) {
        int secTotal = cons.secX * cons.secY * cons.secZ;
        long t = System.nanoTime();
        // [DELTA] MEMORIA (2026-12-12): el evento va en el STACK, no en un malloc nativo por celda
        // (`memAllocPointer` + `memFree`). Un puntero de 8 B por celda es ruido en bytes, pero es
        // malloc/free en el hilo caliente del worldgen sin ninguna razon. (o_-)
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer ev = stack.mallocPointer(1);
            ev.put(0, evento);
            CL10.clWaitForEvents(ev);
            GpuPeajes.espera(t);   // [DELTA] 28/10 peaje: la espera del empaquetado (x_x)
        }
        // [DELTA] (2026-10-23) LOS ARRAYS QUE SE DEVUELVEN SON NUEVOS, POR CELDA.
        // POR QUE: el `Empaquetado` se guarda en la cache de cuadros mientras sus chunks se
        // sirven, y la siguiente celda reusa los buffers de la construccion => devolver los
        // arrays reusados instalaria LOS BLOQUES DE OTRA CELDA (medido en live: 282 celdas y
        // ~2.500 chunks servidos desde la cache). (o_O)
        // [DELTA] MEMORIA (2026-12-14): LOS LONGS SE GUARDAN PARTIDOS POR CHUNK (`longs[cz*secX+cx]`),
        // no en un array de la celda entera: el que sirve un chunk suelta SU trozo y la celda viva
        // deja de retener lo ya volcado. Medido: solo el 23 % de la memoria viva estaba servida. (o_-)
        int porChunk = cons.secY * cons.longsPorSec;
        long[][] longs = new long[cons.secX * cons.secZ][];
        java.nio.LongBuffer lb = staging.asLongBuffer();
        for (int c = 0; c < longs.length; c++) {
            longs[c] = new long[porChunk];
            lb.get(longs[c]);
        }
        int[] uniforme = new int[secTotal];
        int[] noAire = new int[secTotal];
        int[] ticking = new int[secTotal];
        int[] tickingFluido = new int[secTotal];
        int[] fluidoCuenta = new int[secTotal];
        cuentas[0].get(uniforme);
        cuentas[1].get(noAire);
        cuentas[2].get(ticking);
        cuentas[3].get(tickingFluido);
        cuentas[4].get(fluidoCuenta);
        GpuTelemetria.lectura(cons.longs.length * 8L + (long) secTotal * 20L,
                System.nanoTime() - t);
        return new OrganelliumCoralEscritura.Empaquetado(cons.secX, cons.secY, cons.secZ,
                cons.bits, cons.longsPorSec, longs, uniforme, noAire, ticking, tickingFluido,
                fluidoCuenta);
    }

    /** [DELTA] El camino de siempre: encolar + cosechar (identico a lo de antes). */
    public static OrganelliumCoralEscritura.Empaquetado empaquetar(
            OrganelliumGpuDevice dev, Construccion cons,
            int bx, int by, int bz,
            int[] tabVacio, int[] tabFluido, int[] tabTickBloque, int[] tabTickFluido) {
        int secTotal = cons.secX * cons.secY * cons.secZ;
        ByteBuffer staging = BufferUtils.createByteBuffer(cons.longs.length * 8);
        IntBuffer[] cuentas = new IntBuffer[5];
        for (int i = 0; i < cuentas.length; i++) {
            cuentas[i] = BufferUtils.createIntBuffer(secTotal);
        }
        long evento = empaquetarEncolar(dev, cons, bx, by, bz,
                tabVacio, tabFluido, tabTickBloque, tabTickFluido, staging, cuentas);
        return empaquetarCosechar(cons, staging, evento, cuentas);
    }

    // ---- infraestructura ----

    // [DELTA] (2026-10-24) Splits del funnel compartido (corona/monda/topes/reglas/...):
    // el `topes=16-19 ms` estable con device 0,13 ms tiene que salir aqui (enqueue vs finish).
    public static final java.util.concurrent.atomic.AtomicLong GPU_ENQ_NS =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong GPU_FIN_NS =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong GPU_OPS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong GPU_SLOW =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] (2026-10-26) DRENAJE UNICO (`organellium.coral.unaCola`, default ON con
     * kill-switch): los kernels de la celda se ENCOLAN sin `clFinish` y se esperan UNA vez, al
     * final, cuando alguien LEE del device.
     *
     * <p>POR QUE: la cola es in-order (creada sin CL_QUEUE_OUT_OF_ORDER), asi que el orden ya lo
     * garantiza el driver; el `clFinish` por etapa solo servia para MEDIR. Medido: con el
     * finish por etapa cada etapa pagaba el trabajo de las anteriores (`topes` 18-31 ms para
     * 4.096 work-items que no llegan a 1 ms de device). Los readbacks son bloqueantes =>
     * esperan solos.
     *
     * <p>[DELTA] (2026-10-26) **DEFAULT ON desde el 2026-10-26**. Cuando se midio NEUTRAL
     * (`bloque3`) la razon era la cola COMPARTIDA: el drenaje no desaparecia, se mudaba al
     * `clEnqueueNDRangeKernel`, que bloquea con la cola hundida. Ahora que cada hilo tiene SU cola
     * (`COLA_HILO`, default ON), el enqueue no espera backlog ajeno y las 9 esperas por celda se
     * quedan en UNA. Es la optimizacion que ataca directamente `rinon=18-27 ms` con un kernel de
     * 0,3 ms: puro tiempo de espera, no computo.
     * </span>
     */
    public static final boolean SIN_DRENES =
            !"false".equalsIgnoreCase(System.getProperty("organellium.coral.unaCola", "true"));

    /**
     * [DELTA] (2026-10-26) Tamano local 1D VALIDO para un rango de {@code n}: OpenCL exige
     * {@code global % local == 0}, asi que se baja de 64 en potencias de 2 hasta que divida.
     * Con celdas de 64 da 64; con las de los tests (16, 8...) da 16, 8...
     *
     * <p>POR QUE EXISTE: al pasar `rinon`/`upsample` a 3D se puso `lws = null` (el driver elige)
     * y la cola empeoro (p95 47,8 -> 55,1, p99 77,5 -> 99,0). Con `lws` fijo a 64 los tests con
     * celdas pequenas fallan con `CL_INVALID_WORK_GROUP_SIZE`. Esta es la forma correcta.
     */
    public static int lwsPara(int n) {
        int l = 64;
        while (l > 1 && n > 0 && (n % l) != 0) {
            l >>= 1;
        }
        return Math.max(1, l);
    }

    private static void dispatch(OrganelliumGpuDevice dev, long kern, int n, String etapa) {
        dispatchLws(dev, kern, ((long) n + 63L) / 64L * 64L, 64, etapa);
    }

    /**
     * [DELTA] (2026-10-26) Dispatch con `gws`/`lws` EXPLICITOS. Lo necesita `empaquetar`, que
     * trabaja **un work-group por seccion** (la reduccion de contadores es por grupo: el reparto
     * no puede ser un `n` redondeado).
     */
    private static void dispatchLws(OrganelliumGpuDevice dev, long kern, long gwsTotal, int lwsValor,
                                    String etapa) {
        PointerBuffer gws = MemoryUtil.memCallocPointer(1);
        gws.put(0, gwsTotal);
        PointerBuffer lws = MemoryUtil.memCallocPointer(1);
        lws.put(0, lwsValor);
        long tEnq0 = System.nanoTime();
        CL10.clEnqueueNDRangeKernel(dev.queue(), kern, 1, null, gws, lws, null,
                GpuPerfil.evento(etapa));
        long tFin0 = System.nanoTime();
        GpuPeajes.encolar(tEnq0);   // [DELTA] 28/10 peaje: coste del encolado en el HOST (x_x)
        long msEnq = (tFin0 - tEnq0) / 1_000_000L;
        if (SIN_DRENES) {
            GPU_ENQ_NS.addAndGet(tFin0 - tEnq0);
            GPU_OPS.incrementAndGet();
            MemoryUtil.memFree(gws);
            MemoryUtil.memFree(lws);
            return;   // el que lea del device espera (readback bloqueante / finish final)
        }
        CL10.clFinish(dev.queue());
        GpuPeajes.finish(tFin0);   // [DELTA] 28/10 peaje: la barrera del drenaje (x_x)
        long finNs = System.nanoTime() - tFin0;
        long msFin = finNs / 1_000_000L;
        GPU_ENQ_NS.addAndGet(tFin0 - tEnq0);
        GPU_FIN_NS.addAndGet(finNs);
        GPU_OPS.incrementAndGet();
        if (msEnq + msFin >= 10 && GPU_SLOW.incrementAndGet() <= 8) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU coral] etapa LENTA: {} n={} enq={}ms fin={}ms"
                            + " (medias: enq={}us fin={}us en {} ops)",
                    etapa, gwsTotal, msEnq, msFin,
                    GPU_ENQ_NS.get() / Math.max(1, GPU_OPS.get()) / 1000L,
                    GPU_FIN_NS.get() / Math.max(1, GPU_OPS.get()) / 1000L, GPU_OPS.get());
        }
        MemoryUtil.memFree(gws);
        MemoryUtil.memFree(lws);
    }

    /**
     * [DELTA] (2026-10-26) LAS 5 CUENTAS EN **UNA** ESPERA. Antes eran 5 `leerInts` bloqueantes
     * seguidos = 5 round-trips, cada uno con su latencia (y en cola in-order, cada uno espera a
     * todo lo anterior). Ahora: 5 lecturas NO bloqueantes + UN `clFinish`. Mismos datos, una
     * espera.
     */
    private static void leerIntsEnLote(OrganelliumGpuDevice dev, long[] bufs, int[][] dsts) {
        IntBuffer[] outs = new IntBuffer[bufs.length];
        long t = System.nanoTime();
        for (int i = 0; i < bufs.length; i++) {
            outs[i] = BufferUtils.createIntBuffer(dsts[i].length);
            CL10.clEnqueueReadBuffer(dev.queue(), bufs[i], false, 0L, outs[i], null, null);
        }
        CL10.clFinish(dev.queue());
        long bytes = 0L;
        for (int i = 0; i < bufs.length; i++) {
            outs[i].get(dsts[i]);
            bytes += dsts[i].length * 4L;
        }
        GpuTelemetria.lectura(bytes, System.nanoTime() - t);
    }

    private static void leerInts(OrganelliumGpuDevice dev, long buf, int[] dst) {
        IntBuffer out = BufferUtils.createIntBuffer(dst.length);
        // [DELTA] (2026-10-26) TELEMETRIA: cada `leerInts` es un ROUND-TRIP BLOQUEANTE. Y se llama
        // 5 veces por celda (uniforme, noAire, ticking, tickingFluido, fluidoCuenta). Son 5 esperas
        // mas por celda, ademas de la de `bufLongs`.
        long t = System.nanoTime();
        CL10.clEnqueueReadBuffer(dev.queue(), buf, true, 0L, out, null, null);
        GpuTelemetria.lectura(dst.length * 4L, System.nanoTime() - t);
        out.get(dst);
    }

    private static long ints(long ctx, int[] arr, IntBuffer err) {
        ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(4, arr.length * 4));
        bb.asIntBuffer().put(arr);
        return CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
    }

    private static void liberar(long buf) {
        if (buf != 0) {
            CL10.clReleaseMemObject(buf);
        }
    }

    /**
     * [DELTA] El ancho en bits de la paleta: el MISMO que vanilla usaria para serializar la
     * seccion (0 = valor unico, 4 = lineal, 5..8 = hashmap). No es `ceil(log2)` libre: un ancho
     * que vanilla no espere corrompe el chunk al leerlo.
     */
    public static int bitsDe(int estados) {
        return OrganelliumCoralEscritura.bitsDe(estados);
    }

    /**
     * [DELTA] LAS TABLAS POR ID DE PALETA que necesita el empaquetado: son las cuentas de
     * {@code LevelChunkSection.recalcBlockCounts} llevadas a tablas (una vez por celda, no 4.096
     * veces por seccion).
     */
    public static int[][] tablasDeCuentas(java.util.List<net.minecraft.world.level.block.state.BlockState> estados) {
        int n = estados.size();
        int[] vacio = new int[n];
        int[] fluido = new int[n];
        int[] tickBloque = new int[n];
        int[] tickFluido = new int[n];
        for (int i = 0; i < n; i++) {
            net.minecraft.world.level.block.state.BlockState st = estados.get(i);
            net.minecraft.world.level.material.FluidState fs = st.getFluidState();
            vacio[i] = st.isEmpty() ? 0 : 1;
            fluido[i] = fs.isEmpty() ? 0 : 1;
            tickBloque[i] = st.isRandomlyTicking() ? 1 : 0;
            tickFluido[i] = fs.isRandomlyTicking() ? 1 : 0;
        }
        return new int[][]{vacio, fluido, tickBloque, tickFluido};
    }
}
