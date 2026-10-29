// [DELTA] (2026-10-29) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryUtil;

import java.nio.IntBuffer;

/**
 * [DELTA] V2 - OCEANOS PROFUNDOS (plan vivo: docs/plans/visuales-vigente.md S4).
 *
 * <p>QUE HACE: el lecho marino baja varios bloques donde el bioma es oceanico, con transicion
 * suave hacia la costa. NO toca el campo de densidad y NO post-procesa bloques: se desplaza la
 * ALTURA del corona por columna ANTES de la monda, el rinon y las reglas:
 *
 * <pre>
 *   desp(x,z) = -profundidad * oceano(wx,wz) * rampaCosta(wx,wz)   (bloques enteros)
 *   oceano  = bilinear de la mascara de bioma oceanico a resolucion de quart (4x4)
 *   rampa   = clamp((nivelAgua - superficiePreliminar) / transicion, 0, 1)
 *   alturas[col] += desp, acotado a >= 0 solo si el corona encontro superficie
 * </pre>
 *
 * <p>POR QUE EN LAS ALTURAS Y NO EN EL CAMPO (hallazgo de la puerta, 2026-10-29): el campo vive en
 * ~[-1,+1]; un sesgo de -8 blocks lo deja TODO negativo => el corona (barrido desde arriba con
 * {@code field > threshold}) no encuentra superficie (h = -1), la monda deja TODA la columna en
 * aire y el rinon la llena de agua hasta el nivel del mar => "oceano profundo" = agua hasta el
 * fondo del mundo. Mientras que un sesgo en unidades de densidad tampoco sirve: para bajar el
 * lecho N blocks hay que adivinar la pendiente vertical del campo por columna. La corona ES la
 * superficie de la columna: desplazarla N blocks es exactamente lo que pide el plan, con gobernos
 * y sin efectos segundos. Y la cuenta es entera (Math.round EN HOST) => los dos caminos (kernel
 * VRAM y Java) aplican EL MISMO entero, sin redondeo doble.
 *
 * <p>POR QUE ASI: {@code oceano} decide DONDE aplica (mascara de bioma, vanilla al pie de la
 * letra: {@code #minecraft:is_ocean}); {@code rampa} hace la caida suave en la costa con la MISMA
 * superficie preliminar que el rinon y las reglas ya usan (cuando la columna queda por encima del
 * nivel de agua, rampa = 0 y el terreno no se toca). Solo depende de (x,z) y de la semilla del
 * mundo: misma semilla = mismo mundo (determinismo estricto).
 *
 * <p>EL CONTRATO DE LOS DOS CAMINOS: la GPU aplica el desplazamiento entero con el kernel
 * {@code bajarAltura} sobre {@code cons.bufHeights} (que es donde la monda y el rinon leen las
 * alturas en la cadena residente); el espejo de CPU y el camino por bloques lo aplican con
 * {@link #bajarEnAlturas} sobre el mismo {@code int[]}. Mismo entero por columna => los dos
 * motores dan lo mismo, y lo prueban {@code OceanoParidadTest} / {@code OceanoResidenteTest}.
 *
 * <p>COSTE REAL: con el sesgo encendido se pierde {@code coronaAsync} (la copia en vuelo de
 * ADR-0027: la copia de la baja espera el evento del corona SIN ver el kernel del sesgo, asi que
 * hijackaria alturas SIN sesgo). Cada celda con sesgo paga el corona + el sesgo SINCRONOS. La
 * regla es: default APAGADO y se enciende a proposito.
 *
 * <p>Bandera (default APAGADO: cambia el terreno a proposito y no se enciende sin medir):
 * <ul>
 *   <li>{@code -Dorganellium.oceanos.profundidad} - int en bloques, se pide 8..24, 0 = APAGADO.</li>
 *   <li>{@code -Dorganellium.oceanos.transicion} - int en bloques, default 64.</li>
 * </ul>
 *
 * <p>RIESGO DECLARADO (plan S4): cambia el terreno (ese es el objetivo). Los chunks ya generados
 * no se reescriben. La superficie preliminar del rinon (acuifero/beardifier) queda SIN sesgo:
 * el barrido de densidad sigue viendo el terreno "sin hundir". La piel (reglas) se pinta desde
 * la altura DESPLAZADA (cons.alturas), asi que el lecho oceano sale con piel de playa/grava
 * segun el bioma y la profundidad. (o_O)
 */
public final class OrganelliumOceano {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** [DELTA] El kernel: una columna por work-item, baja la altura UN entero si hay superficie.
     *  El clamp a &gt;= 0 es EL MISMO que hace el espejo de Java en {@link #bajarEnAlturas}. */
    private static final String SRC = """
            #pragma OPENCL FP_CONTRACT OFF
            __kernel void bajarAltura(__global int *alturas,
                                      __global const int *despl,
                                      const int nCols) {
                int col = get_global_id(0);
                if (col >= nCols) { return; }
                int d = despl[col];
                if (d == 0) { return; }
                int h = alturas[col];
                if (h < 0) { return; }
                int h2 = h + d;
                alturas[col] = (h2 < 0) ? 0 : h2;
            }
            """;

    /** [DELTA] El programa cacheado (una clBuildProgram por proceso, no por celda). */
    private static volatile long[] PROG = null;
    /** [DELTA] El contexto con el que se construyo el programa (si cambia, se recompila). */
    private static volatile long PROG_CTX = 0L;

    /** [DELTA] {prog, kern} del kernel del desplazamiento, construido UNA vez por contexto. */
    private static synchronized long[] programa(OrganelliumGpuDevice dev) {
        long ctx = dev.context();
        long[] ya = PROG;
        if (ya != null && ya[0] != 0L && PROG_CTX == ctx) {
            return ya;
        }
        if (ya != null && ya[0] != 0L) {
            CL10.clReleaseMemObject(ya[0]);
            CL10.clReleaseMemObject(ya[1]);
        }
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long prog = CL10.clCreateProgramWithSource(ctx, new CharSequence[]{SRC}, err);
        if (prog == 0L || err.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException(
                    "clCreateProgramWithSource(bajarAltura) fallo (err=" + err.get(0) + ")");
        }
        PointerBuffer devs = MemoryUtil.memCallocPointer(1);
        devs.put(0, dev.device());
        int buildErr = CL10.clBuildProgram(prog, devs, "", null, 0);
        MemoryUtil.memFree(devs);
        if (buildErr != CL10.CL_SUCCESS) {
            dev.logBuildError(prog, buildErr);
            throw new IllegalStateException(
                    "clBuildProgram(bajarAltura) fallo (err=" + buildErr + ")");
        }
        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = CL10.clCreateKernel(prog, "bajarAltura", kErr);
        if (kern == 0L || kErr.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException(
                    "clCreateKernel(bajarAltura) fallo (err=" + kErr.get(0) + ")");
        }
        long[] out = new long[]{prog, kern};
        PROG = out;
        PROG_CTX = ctx;
        return out;
    }

    private OrganelliumOceano() {
    }

    /**
     * [DELTA] @return la profundidad pedida en bloques (clampada 0..24); 0 = APAGADO.
     *
     * <p>Se lee EN CADA llamada (sin static final) para que los tests puedan encenderla en
     * runtime; el coste es una consulta de propiedad por celda, no por columna. (^o^)
     */
    public static int profundidad() {
        int v = Integer.getInteger("organellium.oceanos.profundidad", 0);
        return Math.max(0, Math.min(24, v));
    }

    /** [DELTA] La transicion de la costa en bloques (minimo 1; por defecto 64). */
    public static int transicion() {
        return Math.max(1, Integer.getInteger("organellium.oceanos.transicion", 64));
    }

    /** [DELTA] @return true si la pieza esta encendida (profundidad &gt; 0). */
    public static boolean encendido() {
        return profundidad() > 0;
    }

    /**
     * [DELTA] El desplazamiento por columna: {@code desp(x,z)} en [ -profundidad .. 0 ], ENTERO
     * (bytes de altura).
     *
     * @param baseX el X de mundo de la esquina (0,0) de la celda
     * @param baseZ el Z de mundo de la esquina (0,0) de la celda
     * @param bx    bloques en X (tiene que ser multiplo de 4)
     * @param bz    bloques en Z (tiene que ser multiplo de 4)
     * @param a     los ajustes (mundo): bioma, memoria, router, nivel de agua
     * @return {@code bx*bz} desplazamientos (indice {@code x + bx*z}), o {@code null} si esta
     *         apagado o el bioma no esta disponible (con null la altura no se toca)
     */
    public static int[] pesos(int baseX, int baseZ, int bx, int bz,
                              OrganelliumCoralCuadro.Ajustes a) {
        int prof = profundidad();
        if (prof <= 0 || a.bioma() == null || bx <= 0 || bz <= 0 || bx % 4 != 0 || bz % 4 != 0) {
            return null;
        }
        // [DELTA] LA RETICULA DE NODOS: un nodo de quart (= bloque real de vanilla) por quart,
        // con un halo de UN nodo por lado. El nodo q esta en el bloque baseZ + (q-1)*4 de forma
        // que el quart cero de la celda es el nodo 1, y el bilinear en la columna x muestrea en
        // fq = x/4 + 1 (en unidades de nodo): x=0 cae exacto en el nodo 1 (el propio quart de la
        // columna) y la frontera del quart se cruza en medio columna. (.u.)
        int nxQ = bx / 4;
        int nzQ = bz / 4;
        int nivelAgua = a.global().nivelAgua();
        int trans = transicion();
        long t0 = System.nanoTime();
        OrganelliumCoralRinon.Parametros params =
                new OrganelliumCoralRinon.Parametros(a.global(), a.minY(), a.altura(),
                        a.cellHeight());

        // 1) LA MASCARA OCEANICA + LA SUPERFICIE PRELIMINAR, POR NODO DE QUART.
        int nxN = nxQ + 2;
        int nzN = nzQ + 2;
        byte[] mask = new byte[nxN * nzN];
        int[] sup = new int[nxN * nzN];
        for (int qz = 0; qz < nzN; qz++) {
            for (int qx = 0; qx < nxN; qx++) {
                int wx = baseX + (qx - 1) * 4;
                int wz = baseZ + (qz - 1) * 4;
                int nodo = qx + nxN * qz;
                // [DELTA] La resolucion del bioma es LO CARO (20-30 us); a nodos de quart son
                // (nxQ+2)*(nzQ+2) = 342 consultas para una celda de 64x64 (7-10 ms), no 4.096.
                if (a.bioma().en(wx, wz, nivelAgua).is(
                        net.minecraft.tags.BiomeTags.IS_OCEAN)) {
                    mask[nodo] = 1;
                }
                // [DELTA] La MISMA superficie preliminar que ya usan el rinon y las reglas
                // (vanilla: barrido de 8 en 8 del umbral, cacheada por quart EN LA MEMORIA del
                // mundo). Con ella la rampa de costa cuadra con lo que ya se pinta alrededor.
                sup[nodo] = OrganelliumCoralRinon.superficie(wx, wz, a.router(), params,
                        a.memoria());
            }
        }

        // 2) EL DESPLAZAMIENTO POR COLUMNA: bilinear de la mascara y de la superficie, y
        //    redondeo de UNA vez en host: el kernel y el espejo de Java reciben el MISMO entero.
        int profClamp = Math.max(1, prof);
        int[] desp = new int[bx * bz];
        for (int z = 0; z < bz; z++) {
            for (int x = 0; x < bx; x++) {
                int col = x + bx * z;
                // Coordenadas de nodo del centro de la columna (ver la reticula de arriba).
                double fx = x * 0.25 + 1.0;
                double fz = z * 0.25 + 1.0;
                double o = bilinear(mask, nxN, nzN, fx, fz);
                double sN = bilinearEntero(sup, nxN, nzN, fx, fz);
                double r = (sN <= Integer.MIN_VALUE + 1 || sN >= Integer.MAX_VALUE - 1)
                        ? 0.0
                        : (nivelAgua - sN) / Math.max(1, trans);
                if (r < 0.0) {
                    r = 0.0;
                } else if (r > 1.0) {
                    r = 1.0;
                }
                if (o > 0.0 && r > 0.0) {
                    int d = (int) Math.round(-profClamp * o * r);
                    // [DELTA] El clampsito de la cuenta (el kernel clampsito a >= 0 va EN LA
                    // ALTURA, ahi no puede quedar un h + d &lt; 0): el desplazamiento SI puede
                    // valer 0 (columna que no se toca) y es inofensivo. (^o^)
                    if (d > 0) {
                        d = 0;
                    }
                    desp[col] = d;
                }
            }
        }
        // [DELTA] (2026-10-29) Sonda del sesgo, EN EL PUNTO DE LLAMADA de la regla del plan: sin
        // numero no existe. Solo primeras celdas y solo con profiling (L5: la sonda nace con su
        // bandera, mismo commit). (o_-)
        if (Boolean.getBoolean("organellium.gpu.profiling")
                && SESGO_LOG.incrementAndGet() <= 4) {
            int no = 0;
            int mn = 0;
            for (int d : desp) {
                if (d != 0) {
                    no++;
                    if (d < mn) {
                        mn = d;
                    }
                }
            }
            LOGGER.info("[W-GPU oceano] celda({},{}) columnas={} prof={} trans={} min={} ({} ms)",
                    baseX, baseZ, no, prof, trans, mn, (System.nanoTime() - t0) / 1_000_000L);
        }
        return desp;
    }

    /** [DELTA] Sonda del sesgo: bandera propia y contada en el punto de llamada. */
    private static final java.util.concurrent.atomic.AtomicInteger SESGO_LOG =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * [DELTA] Bilinear del byte (la mascara) sobre nodos de quart. {@code fx}/{@code fz} van en
     * unidades de nodo y pueden aplanar fuera de rango: se acotan a [0, n-1].
     */
    private static double bilinear(byte[] nodos, int nx, int nz, double fx, double fz) {
        double cx = Math.max(0.0, Math.min(nx - 1.0, fx));
        double cz = Math.max(0.0, Math.min(nz - 1.0, fz));
        int x0 = (int) cx;
        int z0 = (int) cz;
        int x1 = Math.min(nx - 1, x0 + 1);
        int z1 = Math.min(nz - 1, z0 + 1);
        double tx = cx - x0;
        double tz = cz - z0;
        double a = nodos[x0 + nx * z0] + tx * (nodos[x1 + nx * z0] - nodos[x0 + nx * z0]);
        double b = nodos[x0 + nx * z1] + tx * (nodos[x1 + nx * z1] - nodos[x0 + nx * z1]);
        return a + tz * (b - a);
    }

    /**
     * [DELTA] Bilinear de la superficie (int por nodo, con centinelas): un nodo sin dato
     * ({@code MIN_VALUE}/{@code MAX_VALUE}) anula su esquina del bilinear (a 0) para que la
     * rampa no invente terreno en columnas de las que no se sabe nada.
     */
    private static double bilinearEntero(int[] nodos, int nx, int nz, double fx, double fz) {
        double cx = Math.max(0.0, Math.min(nx - 1.0, fx));
        double cz = Math.max(0.0, Math.min(nz - 1.0, fz));
        int x0 = (int) cx;
        int z0 = (int) cz;
        int x1 = Math.min(nx - 1, x0 + 1);
        int z1 = Math.min(nz - 1, z0 + 1);
        double tx = cx - x0;
        double tz = cz - z0;
        double s00 = dato(nodos[x0 + nx * z0]);
        double s10 = dato(nodos[x1 + nx * z0]);
        double s01 = dato(nodos[x0 + nx * z1]);
        double s11 = dato(nodos[x1 + nx * z1]);
        double a = s00 + tx * (s10 - s00);
        double b = s01 + tx * (s11 - s01);
        return a + tz * (b - a);
    }

    /** [DELTA] 0 si el nodo no tiene dato (sin barrido); real en otro caso. */
    private static double dato(int v) {
        return (v <= Integer.MIN_VALUE + 1 || v >= Integer.MAX_VALUE - 1) ? 0.0 : v;
    }

    /**
     * [DELTA] El espejo de Java: aplica el desplazamiento entero a las alturas del corona
     * (mutation EN LA COPIA que el llamador consume a continuacion: monda, rinon y reglas leen
     * ESTE mismo array ys el bufer VRAM lo cobra con el kernel). Columna sin corona (h &lt; 0)
     * y desplazamiento 0 no se tocan; el resultado se acota a &gt;= 0 IGUAL que el kernel.
     */
    public static void bajarEnAlturas(int[] alturas, int[] desp) {
        if (alturas == null || desp == null) {
            return;
        }
        int n = Math.min(alturas.length, desp.length);
        for (int col = 0; col < n; col++) {
            int d = desp[col];
            if (d == 0) {
                continue;
            }
            int h = alturas[col];
            if (h < 0) {
                continue;
            }
            int h2 = h + d;
            alturas[col] = (h2 < 0) ? 0 : h2;
        }
    }

    /**
     * [DELTA] El camino RESIDENTE: aplica el desplazamiento a las alturas YA EN VRAM
     * ({@code cons.bufHeights}, el buffer donde la monda y el rinon LEEN) con el kernel
     * {@code bajarAltura}. La cola del device es en orden: si se encola DESPUES del corona y
     * ANTES de la monda, los que consumen ya leen el otro. La llamada Cierra con {@code clFinish}
     * porque la copia de host ({@code cons.alturas}) la hace el kernel sync de la corona: UNA
     * espera por celda SOLO con el sesgo encendido (ver el coste en el Javadoc de la clase).
     *
     * @return true si se encolo el kernel (el llamador aplica {@link #bajarEnAlturas} a
     *         {@code cons.alturas} con el mismo desplazamiento).
     */
    public static boolean bajarEnVram(OrganelliumGpuDevice dev,
                                      OrganelliumCoralGpu.Construccion cons,
                                      int[] desp) {
        if (desp == null || cons == null) {
            return false;
        }
        long[] pk = programa(dev);
        long kern = pk[1];
        long ctx = dev.context();
        IntBuffer err = BufferUtils.createIntBuffer(1);
        IntBuffer bd = BufferUtils.createIntBuffer(Math.max(4, desp.length));
        bd.put(desp).rewind();
        long bufDesp = CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bd, err);
        if (bufDesp == 0L || err.get(0) != CL10.CL_SUCCESS) {
            return false;
        }
        try {
            CL10.clSetKernelArg1p(kern, 0, cons.bufHeights());
            CL10.clSetKernelArg1p(kern, 1, bufDesp);
            CL10.clSetKernelArg1i(kern, 2, desp.length);
            PointerBuffer gws = MemoryUtil.memCallocPointer(1);
            gws.put(0, ((long) desp.length + 63L) / 64L * 64L);
            PointerBuffer lws = MemoryUtil.memCallocPointer(1);
            lws.put(0, 64);
            long tEnq = System.nanoTime();
            CL10.clEnqueueNDRangeKernel(dev.queue(), kern, 1, null, gws, lws, null,
                    GpuPerfil.evento("bajarAltura"));
            MemoryUtil.memFree(gws);
            MemoryUtil.memFree(lws);
            CL10.clFinish(dev.queue());
            GpuPeajes.lectura((long) desp.length * 4L, System.nanoTime() - tEnq);
            return true;
        } finally {
            CL10.clReleaseMemObject(bufDesp);
        }
    }
}
