// [DELTA] Organellium (2026-10-22) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.Compiled;

/**
 * [DELTA] P1 (`docs/plans/p1p2-fill-a-la-gpu.md`): LOS RUIDOS DE COLUMNA EN LA GPU.
 *
 * <p><b>EL PROBLEMA MEDIDO</b>: la fase de REGLAS del cuadro cuesta 79-316 ms por celda y su
 * coste es, por columna (4.096 por celda): `surfaceNoise` y `surfaceSecondaryNoise` del
 * `SurfaceSystem` + un ruido por nodo de las reglas de superficie. Todos son
 * {@link NormalNoise#getValue}, o sea <b>exactamente la hoja que el compilador de densidad ya
 * empaqueta y evalua</b> (`leaf_eval`, bit-exacta contra Java desde 2026-08).
 *
 * <p><b>LA IDEA</b>: no se inventa un kernel nuevo. Se envuelve el {@link NormalNoise} en un
 * `DensityFunctions.Noise` (el mismo camino que usa el test de paridad) y se compila con
 * {@link OrganelliumDfClCompiler}. Una llamada = un dispatch de N columnas.
 *
 * <p><b>LO QUE NO SE MUEVE</b>: el BIOMA (registro/datapack) y el PRNG posicional del jitter de
 * `getSurfaceDepth` â€” los dos se quedan en CPU (ver el plan).
 */
public final class OrganelliumCoralRuidosGpu {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** [DELTA] Un programa por ruido (identidad del objeto: los NormalNoise del mundo son estables). */
    private static final java.util.Map<NormalNoise, Compiled> PROGRAMAS =
            new java.util.IdentityHashMap<>();

    /** [DELTA] P2: un programa por ARBOL DE DENSIDAD (la superficie del acuifero). */
    private static final java.util.Map<DensityFunction, Compiled> PROGRAMAS_DF =
            new java.util.IdentityHashMap<>();

    /**
     * [DELTA] P2 (`docs/plans/p1p2-fill-a-la-gpu.md`): evalua un ARBOL DE DENSIDAD en N puntos
     * arbitrarios (x,y,z) en UN dispatch.
     *
     * <p><b>POR QUE</b>: el acuifero pregunta la superficie de una columna bajando por Y hasta
     * cruzar el umbral: hasta 48 evaluaciones de `router.initialDensityWithoutJaggedness()` por
     * columna-quart => ~14.000 por celda (354 ms medidos, el mayor trozo del cuadro).
     *
     * @return los N valores, o {@code null} si la GPU no esta (el llamador sigue en CPU)
     */
    public static double[] densidad(DensityFunction df, int[] xs, int[] ys, int[] zs) {
        if (df == null || xs.length == 0 || !disponible()) {
            return null;
        }
        Compiled comp = programaDe(df);
        if (comp == null) {
            return null;
        }
        try {
            OrganelliumGpuDfKernels.prepare(comp);
            double[] r = OrganelliumGpuDfKernels.evalTree(comp, xs, ys, zs);
            if (r == null && AVISO_GUARD.compareAndSet(false, true)) {
                LOGGER.warn("[W-GPU coral] P2: evalTree devolvio null para el lote de densidad;"
                        + " se cae a CPU");
            }
            return r;
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU coral] P2: la GPU fallo en el lote de densidad ({})", t.toString());
            return null;
        }
    }

    /**
     * [DELTA] (2026-10-26) FASE 1a: VIA DIRECTA (`organellium.coral.batch.direct`, default ON
     * con kill-switch). Misma compilacion, mismo kernel, sin la cola Java del despachador
     * (ver `evalDirecto` para el por que y el riesgo). `volatile` a proposito: los tests
     * alternan los dos caminos en el mismo JVM.
     */
    public static volatile boolean DIRECTO = !"false".equalsIgnoreCase(
            System.getProperty("organellium.coral.batch.direct", "true"));

    /** [DELTA] (2026-10-26) El lote de densidad por la via directa (mismo contrato que `densidad`). */
    public static double[] densidadDirecta(DensityFunction df, int[] xs, int[] ys, int[] zs) {
        if (df == null || xs.length == 0 || !disponible()) {
            return null;
        }
        Compiled comp = programaDe(df);
        if (comp == null) {
            return null;
        }
        try {
            OrganelliumGpuDfKernels.prepare(comp);
            return OrganelliumGpuDfKernels.evalDirecto(comp, xs, ys, zs, 0, 0, 4, 0);
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU coral] P2d: la via directa fallo ({}); se cae a CPU", t.toString());
            return null;
        }
    }

    /**
     * [DELTA] (2026-10-26) F3': ONDA de N arboles con las MISMAS coordenadas (1 upload, N
     * enqueues, 1 finish, N readbacks). Mismo contrato que N llamadas a `loteDensidad` pero
     * sin N-1 uploads ni N-1 esperas. Null = el llamador usa el camino por lote (siempre
     * correcto). Hilo actual, cola principal (via `evalTreesManyDirecto`, que toma
     * `GPU_LOCK` como `dispatch`: misma seguridad, sin la cola Java del despachador).
     */
    static java.util.List<double[]> onda(java.util.List<DensityFunction> dfs,
                                         int[] xs, int[] ys, int[] zs) {
        if (dfs == null || dfs.isEmpty() || xs.length == 0 || !disponible()) {
            return null;
        }
        java.util.List<Compiled> comps = new java.util.ArrayList<>(dfs.size());
        for (DensityFunction df : dfs) {
            Compiled comp = programaDe(df);
            if (comp == null) {
                return null;
            }
            comps.add(comp);
        }
        try {
            for (Compiled comp : comps) {
                OrganelliumGpuDfKernels.prepare(comp);
            }
            return OrganelliumGpuDfKernels.evalTreesManyDirecto(comps, xs, ys, zs, 0, 0, 4, 0);
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU coral] F3: la onda fallo ({}); se cae a lotes", t.toString());
            return null;
        }
    }

    /** [DELTA] (2026-10-26) La compilacion cacheada (comun a las dos vias). */
    private static Compiled programaDe(DensityFunction df) {
        synchronized (PROGRAMAS_DF) {
            Compiled comp = PROGRAMAS_DF.get(df);
            if (comp == null) {
                try {
                    // [DELTA] (2026-10-22) EN FP32: el coral es f32 por regla del General, y el
                    // build del driver es mucho mas rapido (el arbol de la superficie del
                    // acuifero tardaba 5,4 s en fp64). La precision ya es la declarada del coral.
                    comp = OrganelliumDfClCompiler.compile(df, null, true);
                } catch (Throwable t) {
                    LOGGER.warn("[W-GPU coral] P2: no se pudo compilar el arbol de densidad ({})",
                            t.toString());
                    return null;
                }
                PROGRAMAS_DF.put(df, comp);
            }
            return comp;
        }
    }

    /** Las dos reflexiones, resueltas una vez (el compilador ya reflexiona en NormalNoise). */
    private static final java.lang.reflect.Constructor<?> CTOR_HOLDER;
    private static final java.lang.reflect.Constructor<?> CTOR_NOISE;
    private static final java.lang.reflect.Field F_PARAMS;

    static {
        java.lang.reflect.Constructor<?> h = null;
        java.lang.reflect.Constructor<?> n = null;
        java.lang.reflect.Field f = null;
        try {
            h = DensityFunction.NoiseHolder.class.getDeclaredConstructor(
                    Holder.class, NormalNoise.class);
            h.setAccessible(true);
            n = DensityFunctions.Noise.class.getDeclaredConstructor(
                    DensityFunction.NoiseHolder.class, double.class, double.class);
            n.setAccessible(true);
            f = NormalNoise.class.getDeclaredField("parameters");
            f.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            LOGGER.error("[W-GPU coral] P1: no se pudo preparar el puente NormalNoise->"
                    + "DensityFunctions.Noise ({}); los ruidos de columna se quedan en CPU",
                    e.toString());
        }
        CTOR_HOLDER = h;
        CTOR_NOISE = n;
        F_PARAMS = f;
    }

    private OrganelliumCoralRuidosGpu() {
    }

    /** [DELTA] Si el puente esta disponible (si no, el llamador sigue en CPU). */
    public static boolean disponible() {
        return ACTIVO && CTOR_HOLDER != null && CTOR_NOISE != null && F_PARAMS != null;
    }

    /** [DELTA] Kill-switch de P1 (`-Dorganellium.coral.ruidosGpu=false` lo devuelve a CPU). */
    private static final boolean ACTIVO =
            !"false".equalsIgnoreCase(System.getProperty("organellium.coral.ruidosGpu", "true"));

    // [DELTA] Los tres campos de `SurfaceSystem` que hacen el trabajo por columna (privados).
    private static java.lang.reflect.Field fSup, fSupSec, fRand;

    private static synchronized boolean resolverSurfaceSystem() {
        if (fSup != null) {
            return true;
        }
        if (intentado) {
            return false;
        }
        intentado = true;
        try {
            Class<?> c = net.minecraft.world.level.levelgen.SurfaceSystem.class;
            fSup = c.getDeclaredField("surfaceNoise");
            fSupSec = c.getDeclaredField("surfaceSecondaryNoise");
            fRand = c.getDeclaredField("noiseRandom");
            fSup.setAccessible(true);
            fSupSec.setAccessible(true);
            fRand.setAccessible(true);
            LOGGER.info("[W-GPU coral] P1: ruidos de columna -> GPU (SurfaceSystem.{} leidos)",
                    c.getName());
            return true;
        } catch (Throwable e) {
            LOGGER.error("[W-GPU coral] P1: no se pudieron leer los ruidos de SurfaceSystem ({}:"
                    + " {}); la fase de reglas se queda en CPU", e.getClass().getName(),
                    e.getMessage());
            return false;
        }
    }

    /** [DELTA] Una sola tentativa: si falla, no se reintenta en cada celda. */
    private static volatile boolean intentado;

    /** [DELTA] `SurfaceSystem.surfaceNoise` (o null si no se pudo leer). */
    public static NormalNoise superficie(Object surfaceSystem) {
        return leer(0, surfaceSystem);
    }

    /** [DELTA] `SurfaceSystem.surfaceSecondaryNoise`. */
    public static NormalNoise secundaria(Object surfaceSystem) {
        return leer(1, surfaceSystem);
    }

    /**
     * [DELTA] `SurfaceSystem.noiseRandom`: el PRNG posicional del jitter de `getSurfaceDepth`.
     * NO es un ruido (es un hash), asi que se queda en CPU (ver el plan).
     */
    public static net.minecraft.world.level.levelgen.PositionalRandomFactory azar(Object surfaceSystem) {
        if (!resolverSurfaceSystem()) {
            return null;
        }
        try {
            return (net.minecraft.world.level.levelgen.PositionalRandomFactory) fRand.get(surfaceSystem);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    /**
     * [DELTA] (2026-10-22) A3: COMPILA Y PREPARA un arbol de densidad FUERA del camino critico.
     *
     * <p>POR QUE: el primer `densidad(...)` de un arbol grande (el del acuifero,
     * `initialDensityWithoutJaggedness`) costaba <b>5,4 s</b> de build del driver y caia en la
     * PRIMERA celda (el primer chunk de un mundo nuevo). Se llama al cargar el mundo en su propio
     * hilo; cuando la primera celda llega, el programa ya esta.
     *
     * @return los ms que costo (0 = ya estaba, -1 = no se pudo)
     */
    public static long precargar(DensityFunction df) {
        if (df == null || !disponible()) {
            return -1L;
        }
        synchronized (PROGRAMAS_DF) {
            if (PROGRAMAS_DF.containsKey(df)) {
                return 0L;
            }
        }
        long t0 = System.nanoTime();
        try {
            Compiled comp = OrganelliumDfClCompiler.compile(df, null, true);
            OrganelliumGpuDfKernels.prepare(comp);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            synchronized (PROGRAMAS_DF) {
                PROGRAMAS_DF.put(df, comp);
            }
            LOGGER.info("[W-GPU coral] A3: arbol de densidad precargado en {} ms ({} chars)",
                    ms, comp.kernelSource.length());
            return ms;
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU coral] A3: no se pudo precargar el arbol ({}); se compilara en la"
                    + " primera celda", t.toString());
            return -1L;
        }
    }

    private static NormalNoise leer(int cual, Object ss) {
        if (ss == null || !resolverSurfaceSystem()) {
            return null;
        }
        try {
            java.lang.reflect.Field f = cual == 0 ? fSup : fSupSec;
            return (NormalNoise) f.get(ss);
        } catch (Throwable t) {
            if (AVISO.compareAndSet(false, true)) {
                LOGGER.warn("[W-GPU coral] P1: no se pudo leer SurfaceSystem.{} de {}: {} ({})",
                        cual == 0 ? "surfaceNoise" : "surfaceSecondaryNoise",
                        ss.getClass().getName(), t.toString(), t.getClass().getName());
            }
            return null;
        }
    }

    /** [DELTA] Un aviso por proceso (el error de reflexion es el mismo en cada celda). */
    private static final java.util.concurrent.atomic.AtomicBoolean AVISO =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * [DELTA] Evalua UN ruido en N columnas (y = 0, que es donde vanilla muestrea la superficie).
     *
     * @return {@code N} valores en el ORDEN de {@code xs}/{@code zs}, o {@code null} si la GPU no
     *         esta (el llamador cae a CPU: nunca se rompe el worldgen)
     */
    public static double[] columnas(NormalNoise ruido, int[] xs, int[] zs) {
        if (ruido == null || xs.length == 0 || !disponible()) {
            return null;
        }
        Compiled comp;
        synchronized (PROGRAMAS) {
            comp = PROGRAMAS.get(ruido);
            if (comp == null) {
                DensityFunction df = envolver(ruido);
                if (df == null) {
                    return null;
                }
                comp = OrganelliumDfClCompiler.compile(df);
                PROGRAMAS.put(ruido, comp);
            }
        }
        try {
            OrganelliumGpuDfKernels.prepare(comp);   // idempotente (PREPARADOS): compila una vez
            // y = 0: es donde vanilla muestrea la superficie (getSurfaceDepth/Secondary usan y=0).
            double[] r = OrganelliumGpuDfKernels.evalTree(comp, xs, new int[xs.length], zs);
            if (r == null && AVISO_GUARD.compareAndSet(false, true)) {
                LOGGER.warn("[W-GPU coral] P1: evalTree devolvio null para los ruidos de columna"
                        + " (programa de {} chars); se cae a CPU", comp.kernelSource.length());
            }
            return r;
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU coral] P1: la GPU fallo en los ruidos de columna ({})",
                    t.toString());
            return null;
        }
    }

    /**
     * [DELTA] (2026-10-26) UN DRENAJE PARA TODA LA CELDA (piezas 2 y 3 del modelo de concurrencia).
     *
     * <p>POR QUE: el acuifero pedia sus 5 valores por celda en una onda de 3 (mismas coordenadas)
     * mas `spread` y `lava` SUELTAS y encadenadas por un `== null` que solo servia para caer a
     * CPU. Son independientes: con esta llamada la celda paga **un** `clFinish` y no tres.
     *
     * <p>CONTRATO: {@code dfs[i]} se evalua en {@code xss[i]/yss[i]/zss[i]}; devuelve un
     * {@code double[]} por arbol en el mismo orden, o {@code null} si la GPU no puede (el llamador
     * sigue por el camino de siempre).
     */
    public static java.util.List<double[]> lotes(java.util.List<DensityFunction> dfs,
                                                 java.util.List<int[]> xss,
                                                 java.util.List<int[]> yss,
                                                 java.util.List<int[]> zss) {
        if (dfs == null || dfs.isEmpty() || !disponible()) {
            return null;
        }
        java.util.List<Compiled> comps = new java.util.ArrayList<>(dfs.size());
        for (DensityFunction df : dfs) {
            Compiled comp = programaDe(df);
            if (comp == null) {
                return null;
            }
            OrganelliumGpuDfKernels.prepare(comp);
            comps.add(comp);
        }
        try {
            return OrganelliumGpuDfKernels.evalLotes(comps, xss, yss, zss, 0, 0, 4, 0);
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU coral] lote de celda fallo ({}); se cae al camino por lotes",
                    t.toString());
            return null;
        }
    }

    /**
     * [DELTA] (2026-10-22) TODOS LOS RUIDOS DE COLUMNA EN UNA PASADA.
     *
     * <p>POR QUE (medido en el desglose `reglas`): con `columnas()` por ruido, la fase `tablas`
     * costaba 35-101 ms y el bioma solo 6-9 => el resto eran N dispatches SERIALIZADOS (uno por
     * ruido, cada uno con su upload y su clFinish) dentro del lock de GPU. Aqui se suben las
     * coordenadas una vez y se encolan todos los kernels de ruido con UN finish.
     *
     * @return un double[] por ruido, en el mismo orden; null si la GPU no puede (se cae a CPU)
     */
    public static java.util.List<double[]> columnasVarias(java.util.List<NormalNoise> ruidos,
                                                          int[] xs, int[] zs) {
        if (ruidos == null || ruidos.isEmpty() || xs.length == 0 || !disponible()) {
            return null;
        }
        java.util.List<Compiled> comps = new java.util.ArrayList<>(ruidos.size());
        synchronized (PROGRAMAS) {
            for (NormalNoise ruido : ruidos) {
                if (ruido == null) {
                    return null;
                }
                Compiled comp = PROGRAMAS.get(ruido);
                if (comp == null) {
                    DensityFunction df = envolver(ruido);
                    if (df == null) {
                        return null;
                    }
                    comp = OrganelliumDfClCompiler.compile(df);
                    PROGRAMAS.put(ruido, comp);
                }
                comps.add(comp);
            }
        }
        try {
            for (Compiled comp : comps) {
                OrganelliumGpuDfKernels.prepare(comp); // idempotente (PREPARADOS)
            }
            // y = 0: es donde vanilla muestrea la superficie (getSurfaceDepth/Secondary).
            int[] ceros = new int[xs.length];
            return OrganelliumGpuDfKernels.evalTreesMany(comps, xs, ceros, zs, 0, 0, 4, 0);
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU coral] P1: la GPU fallo en los ruidos de columna ({})", t.toString());
            return null;
        }
    }

    /**
     * [DELTA] (2026-10-28, ADR-0027 E3) LOS RUIDOS DE COLUMNA SIN LEER: mismo trabajo que
     * `columnasVarias`, pero devuelve el lote en vuelo. Quien llama hace su trabajo de CPU y
     * recoge despues con {@link OrganelliumGpuDfKernels#recogerLote}.
     */
    public static OrganelliumGpuDfKernels.Lote columnasVariasEncolar(
            java.util.List<NormalNoise> ruidos, int[] xs, int[] zs) {
        return columnasVariasEncolar(ruidos, xs, zs, false);
    }

    /**
     * [DELTA] (2026-11-01) El mismo lote, con `big` PROPIO ({@code bigPropio}) cuando el que llama
     * NO va a leerlo: el kernel de reglas lo consume en VRAM y solo espera al EVENTO de la ultima
     * copia. Es la pieza que quita el readback de `esperaRuidosCol` (~19 ms/celda). (o_-)
     */
    public static OrganelliumGpuDfKernels.Lote columnasVariasEncolar(
            java.util.List<NormalNoise> ruidos, int[] xs, int[] zs, boolean bigPropio) {
        // [DELTA] (2026-11-01) `bigPropio` habilita el encolado POR SI SOLO: el camino de VRAM no
        // necesita `lote.async` (ese flag decide si el lote se LEE despues, y aqui no se lee).
        // Si se dejara la puerta solo en `LOTE_ASYNC`, `ruidos.vram=true` con `lote.async=false`
        // caeria al camino bloqueante sin decirlo: el flag encendido y el camino sin correr. (x_x)
        if ((!OrganelliumGpuDfKernels.LOTE_ASYNC && !bigPropio) || ruidos == null
                || ruidos.isEmpty() || xs.length == 0 || !disponible()) {
            return null;
        }
        java.util.List<Compiled> comps = new java.util.ArrayList<>(ruidos.size());
        synchronized (PROGRAMAS) {
            for (NormalNoise ruido : ruidos) {
                if (ruido == null) {
                    return null;
                }
                Compiled comp = PROGRAMAS.get(ruido);
                if (comp == null) {
                    DensityFunction df = envolver(ruido);
                    if (df == null) {
                        return null;
                    }
                    comp = OrganelliumDfClCompiler.compile(df);
                    PROGRAMAS.put(ruido, comp);
                }
                comps.add(comp);
            }
        }
        try {
            for (Compiled comp : comps) {
                OrganelliumGpuDfKernels.prepare(comp); // idempotente (PREPARADOS)
            }
            int[] ceros = new int[xs.length];
            long tLote = GpuPeajes.t0();   // [DELTA] 28/10: total del encolado del lote (x_x)
            try {
                return OrganelliumGpuDfKernels.evalTreesManyEncolar(comps, xs, ceros, zs, 0, 0, 4, 0,
                        bigPropio);
            } finally {
                GpuPeajes.hito(GpuPeajes.LOTE_COLA, tLote);
            }
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU coral] P1: encolar los ruidos de columna fallo ({})", t.toString());
            return null;
        }
    }

    /** [DELTA] Un aviso por proceso (el fallo es el mismo en cada celda). */
    private static final java.util.concurrent.atomic.AtomicBoolean AVISO_GUARD =
            new java.util.concurrent.atomic.AtomicBoolean();

    private static DensityFunction envolver(NormalNoise ruido) {
        try {
            Object params = F_PARAMS.get(ruido);
            Object holder = CTOR_HOLDER.newInstance(Holder.direct(params), ruido);
            return (DensityFunction) CTOR_NOISE.newInstance(holder, 1.0, 0.0);
        } catch (ReflectiveOperationException e) {
            LOGGER.warn("[W-GPU coral] P1: no se pudo envolver el ruido ({})", e.toString());
            return null;
        }
    }
}
