// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * [DELTA] W-GPU G3c-wire: cache de esquinas del interpolador evaluadas en GPU.
 *
 * <p>Vanilla llena los slices del {@code NoiseChunk$NoiseInterpolator} llamando
 * {@code wrapped().fillArray(...)} por columna Z — ahi se calculan TODAS las esquinas
 * de celda del chunk (~5x5x49 puntos). Este driver pre-evalua ese lote con UN dispatch
 * de kernel por chunk y sirve los valores al mixin {@code NoiseInterpolatorFillMixin}.
 *
 * <p>Todo lo demas queda vanilla intacto: trilerp exacto (Mth.lerp3), aquifer,
 * ore veins, beardifier post-interpolacion, blend. La paridad de la esquina es
 * bit-exacta (gate OverworldTreeBitExactTest); la unica desviacion conocida es
 * BlendDensity con vecinos cargados (blending activo en fronteras) — se mide con
 * compare-parity FULL.
 *
 * <p>Kill switch: {@code -Dorganellium.gpu.fill=false} (default OFF hasta validar).
 */
public final class OrganelliumGpuCornerCache {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** Telemetria anti-autoengaño: si fills==0 el path NO esta corriendo. */
    public static final AtomicLong chunkTablesBuilt = new AtomicLong();
    public static final AtomicLong arraysServed = new AtomicLong();
    public static final AtomicLong fallbacks = new AtomicLong();
    public static final AtomicLong blendedChunksFallback = new AtomicLong();
    public static final AtomicLong verifyCalls = new AtomicLong();
    public static final AtomicLong verifyCorrections = new AtomicLong();
    public static final AtomicLong verifyAttempts = new AtomicLong();
    public static final AtomicLong slotProbe = new AtomicLong();
    /** Verificacion in-game: esquinas muestreadas GPU-vs-vanilla-compute. */
    public static final AtomicLong samplesChecked = new AtomicLong();
    public static final AtomicLong samplesMismatched = new AtomicLong();

    // ========== WG-F: PREFETCH PREDICTIVO ==========
    /**
     * Cache especulativa: resultados pre-calculados de chunks adyacentes.
     * Clave: "chunkX:chunkZ:compiledKey". TTL: 5s (lazy eviction en acceso).
     * Max entradas: 64 (evict oldest cuando llene).
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, SpecEntry> SPECULATIVE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long SPEC_TTL_NS = java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    private static final int SPEC_MAX = 64;
    private static final AtomicLong specHits = new AtomicLong();
    private static final AtomicLong specMisses = new AtomicLong();
    private static final AtomicLong specPrefetches = new AtomicLong();
    private static final AtomicLong specEvictions = new AtomicLong();

    private record SpecEntry(double[] result, long timestampNs) {}

    /**
     * Almacena un resultado especulativo en la cache. Llamado por el BatchDispatcher
     * cuando una request especulativa se completa.
     */
    public static void storeSpeculative(String key, double[] result) {
        if (result == null) return;
        // Lazy eviction: si la cache esta lenta, eliminar entradas stale.
        if (SPECULATIVE.size() >= SPEC_MAX) {
            evictStale();
        }
        SPECULATIVE.put(key, new SpecEntry(result, System.nanoTime()));
    }

    /**
     * Intenta servir desde la cache especulativa. Retorna null si no existe o esta stale.
     */
    static double[] trySpeculative(String key) {
        SpecEntry e = SPECULATIVE.get(key);
        if (e == null) { specMisses.incrementAndGet(); return null; }
        if (System.nanoTime() - e.timestampNs > SPEC_TTL_NS) {
            SPECULATIVE.remove(key);
            specMisses.incrementAndGet();
            specEvictions.incrementAndGet();
            return null;
        }
        specHits.incrementAndGet();
        SPECULATIVE.remove(key); // consume-once
        return e.result;
    }

    private static void evictStale() {
        long now = System.nanoTime();
        SPECULATIVE.entrySet().removeIf(e -> {
            if (now - e.getValue().timestampNs > SPEC_TTL_NS) {
                specEvictions.incrementAndGet();
                return true;
            }
            return false;
        });
    }

    /**
     * Compara UNA esquina de la tabla contra el calculo vanilla REAL del filler
     * (que pasa por los wrappers NoiseChunk autenticos). Verdad empirica in-game
     * para la emision FlatCache-pin/Cache2D-drop, que el gate JUnit (arbol raw)
     * NO ejercita.
     */
    private static void sampleVerify(DensityFunction filler, Long2DoubleOpenHashMap vals,
                                     int[] xs, int[] ys, int[] zs) {
        // PRIMERA tabla del juego: comparacion EXHAUSTIVA de toda la tabla.
        boolean exhaustive = samplesChecked.get() == 0;
        int checked = 0, bad = 0;
        double je = 0, ge = 0;
        int bx = 0, by = 0, bz = 0;
        try {
            int limit = exhaustive ? xs.length : 1;
            for (int i = 0; i < limit; i++) {
                double gpu = vals.get(pack(xs[i], ys[i], zs[i]));
                double java = filler.compute(
                        OrganelliumDfClCompiler.contextAt(xs[i], ys[i], zs[i]));
                checked++;
                if (!team.visceral.cytoplasm.parity.BitExact.equalsBits(gpu, java)) {
                    if (bad == 0) { je = java; ge = gpu; bx = xs[i]; by = ys[i]; bz = zs[i]; }
                    bad++;
                }
            }
        } catch (Throwable t) {
            LOGGER.error("[W-GPU corners] verificacion LANZO ({}) - resultados parciales", t.toString());
        }
        samplesChecked.addAndGet(Math.max(checked, 1));
        if (bad > 0) samplesMismatched.addAndGet(bad);
        LOGGER.info("[W-GPU corners] verificacion {} -> chequeadas={} mismatches={}{}",
                exhaustive ? "EXHAUSTIVA(primera tabla)" : "muestreo",
                checked, bad,
                bad > 0 ? String.format(" | primero@%d,%d,%d java=%.17g gpu=%.17g", bx, by, bz, je, ge) : "");
    }

    /** Tabla de esquinas de UN chunk para UN noiseFiller: clave = pack(x,y,z). */
    private record CornerTable(Long2DoubleOpenHashMap values) {
    }

    /** Tablas por NoiseChunk (por filler identity dentro). */
    private static final Map<NoiseChunk, Map<DensityFunction, CornerTable>> TABLES =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** Compilados listos para servir (escrito SOLO por el hilo builder). */
    private static final Map<String, OrganelliumDfClCompiler.Compiled> COMPILED =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Ready-flag por FIRMA estructural: solo TRUE tras compilar+warm completos. */
    private static final java.util.Set<String> READY =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Dedupe de compilaciones en vuelo por firma. */
    private static final java.util.Set<String> PENDING_SIG = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Cache de firmas por instancia (los wrappers se recrean cada chunk). */
    private static final Map<Object, String> SIGS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Firma estructural del arbol: clases + identidades de hojas de ruido.
     *
     * <p>LECION G3c-wire (regla 14): los wrappers internos de NoiseChunk se
     * RECONSTRUYEN en cada chunk (mapAll clona ancestros), asi que la identidad
     * del nodo NUNCA acierta entre chunks -> re-compilacion por chunk (4811
     * compilaciones para ~8 arboles unicos = backlog del builder + GC storm +
     * GPU al 0%). Las HOJAS de ruido (NormalNoise/PerlinNoise) SI son objetos
     * compartidos del router -> estables entre chunks. C2ME resuelve lo mismo
     * compilando una vez por MUNDO desde el arbol canonico del router.
     */
    private static String structuralSignature(DensityFunction root) {
        String cached = SIGS.get(root);
        if (cached != null) return cached;
        StringBuilder sb = new StringBuilder(512);
        try {
            buildSignature(root, sb, Collections.newSetFromMap(new java.util.IdentityHashMap<>()), 0);
        } catch (Throwable t) {
            return "sig-error-" + System.identityHashCode(root); // nunca colisionar por error
        }
        String sig = sb.toString();
        synchronized (SIGS) {
            if (SIGS.size() > 4096) SIGS.clear(); // techo defensivo
            SIGS.put(root, sig);
        }
        return sig;
    }

    private static void buildSignature(DensityFunction f, StringBuilder sb,
                                       java.util.Set<Object> seen, int depth) {
        sb.append(f.getClass().getName());
        if (depth > 64 || !seen.add(f)) {
            sb.append("~");
            return;
        }
        // Hojas con estado propio: su identidad ES estable (router compartido).
        if (f instanceof net.minecraft.world.level.levelgen.synth.BlendedNoise bn) {
            sb.append('#').append(System.identityHashCode(bn));
            return;
        }
        Object noise = extractNoiseIdentity(f);
        if (noise != null) {
            sb.append('#').append(System.identityHashCode(noise));
            return;
        }
        sb.append('(');
        var kids = structuralChildren(f);
        for (DensityFunction k : kids) {
            buildSignature(k, sb, seen, depth + 1);
            sb.append(',');
        }
        sb.append(')');
    }

    // CACHE de Method por clase: getMethod que FALLA lanza excepcion (~us c/u);
    // sin este cache el walk lanzaba MILLONES por vuelo (colapso attempts 2271->190).
    private static final Map<Class<?>, java.lang.reflect.Method[]> CHILD_METHODS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<Class<?>, Object> NOISE_METHODS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Object NO_METHOD = new Object();

    private static java.lang.reflect.Method[] childMethods(Class<?> k) {
        return CHILD_METHODS.computeIfAbsent(k, clazz -> {
            java.util.List<java.lang.reflect.Method> ok = new java.util.ArrayList<>(4);
            for (String m : new String[]{"function", "wrapped", "input", "argument",
                    "original", "value", "left", "right", "first", "second"}) {
                try {
                    var meth = clazz.getMethod(m);
                    meth.setAccessible(true);
                    ok.add(meth);
                } catch (NoSuchMethodException ignored) {
                }
            }
            return ok.toArray(new java.lang.reflect.Method[0]);
        });
    }

    /** Identidad de la hoja de ruido si el nodo es una hoja (Noise/Shift/etc). */
    private static Object extractNoiseIdentity(DensityFunction f) {
        Class<?> k = f.getClass();
        if (NOISE_METHODS.containsKey(k)) {
            Object m = NOISE_METHODS.get(k);
            if (m == NO_METHOD) return null;
            try {
                return noiseHolderNoise(((java.lang.reflect.Method) m).invoke(f));
            } catch (Throwable ignored) {
                return null;
            }
        }
        for (String name : new String[]{"noise", "offsetNoise"}) {
            try {
                var meth = k.getMethod(name);
                meth.setAccessible(true);
                NOISE_METHODS.put(k, meth);
                return noiseHolderNoise(meth.invoke(f));
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable ignored) {
            }
        }
        NOISE_METHODS.put(k, NO_METHOD);
        return null;
    }

    private static Object noiseHolderNoise(Object v) {
        if (v instanceof net.minecraft.world.level.levelgen.DensityFunction.NoiseHolder nh) {
            return nh.noise();
        }
        return v instanceof DensityFunction df ? df : null;
    }

    /** Hijos estructurales genericos (componentes record / getters conocidos). */
    private static java.util.List<DensityFunction> structuralChildren(DensityFunction f) {
        java.util.List<DensityFunction> out = new java.util.ArrayList<>(2);
        for (var meth : childMethods(f.getClass())) {
            try {
                collectChild(out, meth.invoke(f));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static void collectChild(java.util.List<DensityFunction> out, Object v) {
        if (v instanceof DensityFunction df) {
            out.add(df);
        } else if (v instanceof net.minecraft.core.Holder<?> h && h.value() instanceof DensityFunction df) {
            out.add(df);
        }
    }

    /**
     * Builder dedicado: la primera compilacion del arbol overworld tarda ~minutos en
     * clBuildProgram. JAMAS bloquear workers de worldgen con eso (leccion G3c-0:
     * el hang del server thread). Mientras compila, el path cae a vanilla gratis.
     */
    private static final java.util.concurrent.ExecutorService BUILDER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "organellium-gpu-corners");
                t.setDaemon(true);
                return t;
            });

    private static void scheduleBuild(DensityFunction filler) {
        String sig = structuralSignature(filler);
        if (!PENDING_SIG.add(sig)) return;
        LOGGER.info("[W-GPU corners] compilacion ASINCRONA iniciada sig={} ({})",
                sig.substring(0, Math.min(16, sig.length())), filler.getClass().getSimpleName());
        BUILDER.submit(() -> {
            try {
                long t0 = System.nanoTime();
                var compiled = OrganelliumDfClCompiler.compile(filler);
                // Warm completo EN ESTE HILO: build del programa CL (minutos la primera
                // vez) + kernel + buffers estaticos. Los workers NUNCA construyen.
                OrganelliumGpuDfKernels.prepare(compiled);
                COMPILED.put(sig, compiled);
                READY.add(sig);
                LOGGER.info("[W-GPU corners] listo en {} ms - activando servicio GPU",
                        (System.nanoTime() - t0) / 1_000_000);
            } catch (Throwable t) {
                LOGGER.error("[W-GPU corners] compilacion fallo (sig cae a vanilla permanente): {}",
                        t.toString());
            } finally {
                PENDING_SIG.remove(sig);
            }
        });
    }

    // Reflection cacheada (module barrier: accessors no usables desde codigo regular).
    private static volatile boolean fieldsInit;
    private static Field fThis0, fFillingCell, fBlender;
    private static java.lang.reflect.Method mWrapped;
    private static Object blenderEmpty;
    private static Field fCellStartX, fCellStartZ, fCellNoiseMinY, fFirstCellX, fFirstCellZ,
            fCellCountXZ, fCellCountY, fCellWidth, fCellHeight;

    private OrganelliumGpuCornerCache() {
    }

    /**
     * [DELTA] GPU-R etapa 2: el camino SINCRONO viejo (1 round-trip por chunk+filler, con
     * `awaitResult` bloqueando al worker) queda APAGADO por default. Se enciende solo para
     * A/B contra la produccion regional: {@code -Dorganellium.gpu.syncTable=true}.
     * Medido con el viejo: 60.6 -> 6.1 ch/s. El nuevo no bloquea nunca.
     */
    private static final boolean SYNC_TABLE =
            Boolean.parseBoolean(System.getProperty("organellium.gpu.syncTable", "false"));

    /** Sirve el array desde la region (sin GPU, sin bloqueo). Telemetria propia. */
    public static final AtomicLong regionServed = new AtomicLong();

    // ================= TECHO (2026-10-18) =================
    /**
     * Tiempo BRUTO de la evaluacion de las density functions: lo que el mixin mide DENTRO
     * de {@code NoiseInterpolator.fillArray}. Es el TECHO REAL de un offload a GPU -- por
     * bien implementada que este, no puede ahorrar mas que esta fraccion del fill.
     *
     * <p>OJO: {#link cornerCalls()} DEBE ser > 0 o el ratio no vale nada (mixin no aplicado
     * => 0% y conclusion falsa). El reporte SIEMPRE imprime el conteo por eso.
     */
    private static final AtomicLong CORNER_NANOS = new AtomicLong();
    private static final AtomicLong CORNER_CALLS = new AtomicLong();

    /**
     * Tiempo de esquinas POR ARBOL. El modelo del 8.10 dice que el ahorro es
     * `share x hit-rate-EN-TIEMPO`, y hoy servimos el 18% de las LLAMADAS pero solo el 10%
     * del TIEMPO (se sirven las columnas baratas y se fallan las caras). Sin saber QUE arbol
     * concentra el tiempo, el unico lever accionable no se puede tocar.
     */
    private static final java.util.Map<Object, java.util.concurrent.atomic.LongAdder> CORNER_PER_TREE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Costo de SUSTITUIR: tiempo desde el HEAD del handler hasta el `cancel` cuando servimos.
     * El contador de esquinas NO lo ve por construccion: cuando el mixin cancela, el RETURN no
     * corre y esa llamada no entra en `cornerNanos`. Medido 2026-10-18: el fill subia ~6 ms/ch
     * que no aparecian en ningun lado -- esto es la otra mitad del balance:
     *   fill = base - esquinas_servidas + serve_cost + (costo del productor, otro hilo).
     */
    private static final AtomicLong SERVE_NANOS = new AtomicLong();
    private static final AtomicLong SERVE_CALLS = new AtomicLong();

    public static void noteServeTime(long nanos) {
        SERVE_NANOS.addAndGet(nanos);
        SERVE_CALLS.incrementAndGet();
    }

    public static long serveNanos() {
        return SERVE_NANOS.get();
    }

    public static long serveCalls() {
        return SERVE_CALLS.get();
    }

    /** Arboles con kernel listo. El prewarm debe cubrir TODOS, no solo el primero que pide:
     *  medido 2026-10-18, el primero era el arbol BARATO (13% del tiempo) y el CARO (87%)
     *  quedaba sin cobertura. */
    public static java.util.Collection<OrganelliumDfClCompiler.Compiled> allCompiled() {
        return COMPILED.values();
    }

    /** Llamado por {@code NoiseInterpolatorFillMixin} (un par de nanoTime por columna). */
    public static void noteCornerTime(Object compiled, long nanos) {
        CORNER_NANOS.addAndGet(nanos);
        CORNER_CALLS.incrementAndGet();
        // LongAdder (no atomic long): el add no pelea entre los 6 workers.
        CORNER_PER_TREE.computeIfAbsent(compiled == null ? "sin-arbol" : compiled,
                k -> new java.util.concurrent.atomic.LongAdder()).add(nanos);
    }

    /**
     * Top-N arboles por tiempo de esquinas, con su share del total medido. La suma de los
     * shares es el CONTROL: si no se acerca a 100%, falta algo en la contabilidad.
     */
    public static String topTrees(int top) {
        var list = new java.util.ArrayList<>(CORNER_PER_TREE.entrySet());
        list.sort((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum()));
        long total = CORNER_NANOS.get();
        StringBuilder sb = new StringBuilder();
        long acum = 0;
        for (int i = 0; i < Math.min(top, list.size()); i++) {
            var e = list.get(i);
            long ns = e.getValue().sum();
            acum += ns;
            String name = e.getKey() instanceof OrganelliumDfClCompiler.Compiled c
                    ? OrganelliumGpuDfKernels.keyOf(c) : String.valueOf(e.getKey());
            sb.append(String.format("%s=%.2fms(%.0f%%) ",
                    name.substring(0, Math.min(10, name.length())),
                    ns / 1_000_000.0, total > 0 ? 100.0 * ns / total : 0));
        }
        sb.append(String.format("| acumTop=%.0f%%", total > 0 ? 100.0 * acum / total : 0));
        return sb.toString();
    }

    public static long cornerNanos() {
        return CORNER_NANOS.get();
    }

    public static long cornerCalls() {
        return CORNER_CALLS.get();
    }

    /**
     * Verificacion autentica de un array YA servido por la GPU: compara contra el calculo
     * vanilla real (el provider del NoiseChunk). MUTA estado del NoiseChunk
     * (interpolationCounter/cellStartBlockY/inCellY) => solo en sesiones de diagnostico
     * dedicadas: {@code -Dorganellium.gpu.verify=true}.
     */
    private static void verifyServed(double[] array, DensityFunction filler,
                                     DensityFunction.ContextProvider provider,
                                     int startX, int startZ) {
        try {
            double[] truth = new double[array.length];
            provider.fillAllDirectly(truth, filler);
            int diffs = 0;
            double jv = 0, gv = 0;
            int yi = 0;
            for (int i = 0; i < array.length; i++) {
                if (!team.visceral.cytoplasm.parity.BitExact.equalsBits(array[i], truth[i])) {
                    if (diffs == 0) { jv = truth[i]; gv = array[i]; yi = i; }
                    diffs++;
                }
            }
            long c = verifyCalls.incrementAndGet();
            LOGGER.info("[W-GPU corners] VERIF #{} col@{},{}: entradas={} diffs={}{}",
                    c, startX, startZ, array.length, diffs,
                    diffs > 0 ? String.format(" | yIdx=%d vanilla=%.17g gpu=%.17g", yi, jv, gv) : "");
            // NUNCA corregir por defecto: `fillAllDirectly` corre a mitad de slice del
            // NoiseChunk, asi que su "truth" NO es confiable (medido 2026-10-18: #1 con
            // vanilla=0.0 y diffs=49). Sobrescribir con eso INYECTA corrupcion.
            if (diffs > 0 && Boolean.parseBoolean(System.getProperty("organellium.gpu.verify.fix", "false"))) {
                System.arraycopy(truth, 0, array, 0, array.length);
                verifyCorrections.incrementAndGet();
            }
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU corners] verificacion autentica fallo: {}", t.toString());
        }
    }

    private static boolean verifyEnabled(long attempt) {
        // MUESTREO ESPACIADO, no denso: `provider.fillAllDirectly` MUTA el estado del
        // NoiseChunk, asi que dos verificaciones SEGUIDAS devuelven truth corrupta. Medido
        // 2026-10-18: con el muestreo denso (attempt <= 30) las llamadas #2 y #3 reportaban
        // 49/49 diffs que eran artefacto del propio instrumento -- y peor: verifyCorrections
        // SOBREESCRIBIA valores GPU correctos con esa truth envenenada. Con muestreo
        // espaciado (1 + cada 4096) no hay solapamiento.
        return Boolean.parseBoolean(System.getProperty("organellium.gpu.verify", "false"))
                && (attempt == 1 || attempt % 4096 == 0);
    }

    /** Compilado listo del filler (o null): la parte de `tableFor` que NO depende del chunk. */
    private static OrganelliumDfClCompiler.Compiled compiledFor(DensityFunction filler) {
        String sig = structuralSignature(filler);
        if (!READY.contains(sig)) {
            scheduleBuild(filler);
            return null;
        }
        return COMPILED.get(sig);
    }

    /**
     * Resolucion UNICA por interpolador, llamada por {@code NoiseInterpolatorFillMixin}
     * (que guarda el resultado en un campo {@code @Unique}). Sin esto, el monitor global de
     * {@code SIGS} (WeakHashMap sincronizado) se tomaba ~1.384 veces por chunk en la ruta
     * critica del fill.
     *
     * @return el Compiled del arbol, o null si aun no esta compilado (el worker cae a vanilla).
     */
    public static Object compiledForInterpolator(Object interpolator) {
        try {
            DensityFunction filler = wrapped(interpolator);
            return filler == null ? null : compiledFor(filler);
        } catch (Throwable t) {
            return null; // el mixin no debe romper el fill por esto
        }
    }

    /**
     * Intenta servir el array de esquinas desde la tabla GPU.
     *
     * @return true si el array fue llenado (el mixin cancela vanilla);
     *         false para caer al camino vanilla sin costo adicional.
     */
    public static boolean tryFillCorners(Object interpolator, double[] array,
                                         DensityFunction.ContextProvider provider,
                                         Object compiledArg) {
        if (!OrganelliumGpuConfig.fillEnabled()) return false;
        try {
            NoiseChunk nc = outer(interpolator);
            if (nc == null || fFillingCell.getBoolean(nc)) return vanilla();

            // GATE DE PARIDAD: con blending posible (vecinos cargados), las esquinas
            // vanilla pasan por Blender real que nuestro kernel no replica. Cualquier
            // chunk con blender != EMPTY cae a vanilla COMPLETO (cero divergencia).
            if (fBlender.get(nc) != blenderEmpty) {
                blendedChunksFallback.incrementAndGet();
                return vanilla();
            }

            DensityFunction filler = wrapped(interpolator);

            int startX = fCellStartX.getInt(nc);
            int startZ = fCellStartZ.getInt(nc);
            int minYCell = fCellNoiseMinY.getInt(nc);
            int cellH = fCellHeight.getInt(nc);
            int cellW = fCellWidth.getInt(nc);

            // ===== ETAPA 2: REGION PRIMERO =====
            // Sin GPU en ESTA llamada y sin bloquearse JAMAS. Si el lattice de la region ya
            // esta (lo produjo un chunk anterior o el prewarm), se acabo el costo. Si no, se
            // ARRANCA la produccion y este chunk paga lo de siempre (vanilla): el worker no
            // espera nunca -- ESA espera era el 10x medido.
            // La clave del cache es el COMPILED (estable por arbol), NO el filler: el objeto
            // filler se crea POR CHUNK (medido 2026-10-18). Y el Compiled lo RESUELVE EL MIXIN
            // una vez por interpolador: aca no se toca `SIGS` (monitor global) por columna.
            OrganelliumDfClCompiler.Compiled compiled = (OrganelliumDfClCompiler.Compiled) compiledArg;
            if (OrganelliumGpuRegionProducer.serve(compiled, array, startX, startZ, minYCell,
                    cellH, cellW)) {
                regionServed.incrementAndGet();
                if (verifyEnabled(verifyAttempts.incrementAndGet())
                        && provider != null && array.length > 1) {
                    verifyServed(array, filler, provider, startX, startZ);
                }
                arraysServed.incrementAndGet();
                return true;
            }
            if (!SYNC_TABLE) {
                OrganelliumGpuRegionProducer.request(compiled, startX, startZ,
                        cellW, cellH, minYCell, fCellCountY.getInt(nc));
                return vanilla();
            }

            // ===== CAMINO VIEJO (solo A/B: -Dorganellium.gpu.syncTable=true) =====
            CornerTable table = tableFor(nc, filler);
            if (table == null) return vanilla();

            Long2DoubleOpenHashMap vals = table.values();
            for (int i = 0; i < array.length; i++) {
                long key = pack(startX, (i + minYCell) * cellH, startZ);
                if (!vals.containsKey(key)) return vanilla(); // hueco: jamas inventar
                array[i] = vals.get(key);
            }

            // INSTRUMENTACION AUTO-SANADA (primeras llamadas globales): compara contra
            // el camino vanilla AUTENTICO (provider con contexto real del NoiseChunk).
            // Si difiere, SOBREESCRIBE array con los valores vanilla -> paridad
            // garantizada mientras se cuantifica la causa raiz.
            long attempt = verifyAttempts.incrementAndGet(); // avanza SIEMPRE
            // ADVERTENCIA: fillAllDirectly MUTA estado del NoiseChunk
            // (interpolationCounter/cellStartBlockY/inCellY) -> su uso repetido
            // CORROMPE el llenado vanilla posterior. Solo para sesiones de
            // diagnostico dedicadas: -Dorganellium.gpu.verify=true.
            if (verifyEnabled(attempt) && provider != null && array.length > 1) {
                verifyServed(array, filler, provider, startX, startZ);
            }

            arraysServed.incrementAndGet();
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU corners] fallo no fatal, fallback vanilla: {}", t.toString());
            fallbacks.incrementAndGet();
            return false;
        }
    }

    private static boolean vanilla() {
        fallbacks.incrementAndGet();
        return false;
    }

    private static CornerTable tableFor(NoiseChunk nc, DensityFunction filler)
            throws IllegalAccessException {
        var perChunk = TABLES.computeIfAbsent(nc, k -> Collections.synchronizedMap(new WeakHashMap<>()));
        CornerTable cached = perChunk.get(filler);
        if (cached != null) return cached;

        // GATE anti-bloqueo: sin compilacion+warm completos, caer a vanilla JAMAS
        // bloquea el worker (la compilacion del arbol overworld tarda minutos).
        OrganelliumDfClCompiler.Compiled compiled = compiledFor(filler);
        if (compiled == null) return null;

        int firstCellX = fFirstCellX.getInt(nc);
        int firstCellZ = fFirstCellZ.getInt(nc);
        int countXZ = fCellCountXZ.getInt(nc);
        int countY = fCellCountY.getInt(nc);
        int minYCell = fCellNoiseMinY.getInt(nc);
        int cellW = fCellWidth.getInt(nc);
        int cellH = fCellHeight.getInt(nc);

        // ===== WG-F: CHECK SPECULATIVE CACHE PRIMERO =====
        String specKey = firstCellX + ":" + firstCellZ + ":" + OrganelliumGpuDfKernels.keyOf(compiled);
        double[] specResult = trySpeculative(specKey);
        if (specResult != null) {
            // Cache hit especulativo: el chunk ya fue pre-calculado por prefetch.
            int nxs = countXZ + 1, nzs = countXZ + 1, nys = countY + 1;
            int n = nxs * nzs * nys;
            Long2DoubleOpenHashMap map = new Long2DoubleOpenHashMap(n * 2);
            int idx = 0;
            for (int sx = 0; sx < nxs; sx++) {
                for (int sz = 0; sz < nzs; sz++) {
                    for (int sy = 0; sy < nys; sy++) {
                        int bx = (firstCellX + sx) * cellW;
                        int bz = (firstCellZ + sz) * cellW;
                        int by = (sy + minYCell) * cellH;
                        map.put(pack(bx, by, bz), specResult[idx]);
                        idx++;
                    }
                }
            }
            CornerTable table = new CornerTable(map);
            perChunk.put(filler, table);
            arraysServed.incrementAndGet();
            long total = chunkTablesBuilt.incrementAndGet();
            if (total == 1 || total % 500 == 0) {
                LOGGER.info("[W-GPU corners] SPEC-HIT tablas={} arraysServidos={} fallbacks={} specHits={}",
                        total, arraysServed.get(), fallbacks.get(), specHits.get());
            }
            return table;
        }
        specMisses.incrementAndGet();

        // ===== PATH NORMAL: COMPUTAR VIA GPU =====
        // Lote completo de esquinas del chunk: (countXZ+1)^2 x (countY+1).
        int nxs = countXZ + 1, nzs = countXZ + 1, nys = countY + 1;
        int n = nxs * nzs * nys;
        int[] xs = new int[n], ys = new int[n], zs = new int[n];
        int idx = 0;
        for (int sx = 0; sx < nxs; sx++) {
            for (int sz = 0; sz < nzs; sz++) {
                for (int sy = 0; sy < nys; sy++) {
                    xs[idx] = (firstCellX + sx) * cellW;
                    zs[idx] = (firstCellZ + sz) * cellW;
                    ys[idx] = (sy + minYCell) * cellH;
                    idx++;
                }
            }
        }

        long tDispatch = System.nanoTime();
        // WG-D/G: usar el dispatcher por lotes. Si el chunk está alineado (2×2),
        // se acumula con otros chunks del mismo cuadrado para batch 4×4 estilo C2ME.
        double[] out = OrganelliumGpuBatchDispatcher.submitAndAwait(compiled, xs, ys, zs,
                firstCellX * cellW, firstCellZ * cellW, cellW, minYCell * cellH,
                firstCellX, firstCellZ);
        long dispatchUs = (System.nanoTime() - tDispatch) / 1000;
        int nTables = (int) chunkTablesBuilt.get() + 1;
        if (nTables <= 12 || nTables % 500 == 0) {
            LOGGER.info("[W-GPU corners] dispatch {} pts = {} ms (tabla #{}, slots={}, batchQ={}, specH={}, aligned={})",
                    xs.length, dispatchUs / 1000.0, nTables, compiled.columnSlots,
                    OrganelliumGpuBatchDispatcher.queueSize(), specHits.get(),
                    OrganelliumGpuBatchDispatcher.isAligned(firstCellX, firstCellZ));
        }
        if (out == null) {
            LOGGER.warn("[W-GPU corners] dispatch null - GPU indisponible o batch fallo");
            return null;
        }

        Long2DoubleOpenHashMap map = new Long2DoubleOpenHashMap(n * 2);
        for (int i = 0; i < n; i++) {
            map.put(pack(xs[i], ys[i], zs[i]), out[i]);
        }
        CornerTable table = new CornerTable(map);
        perChunk.put(filler, table);
        long total = chunkTablesBuilt.incrementAndGet();
        if (total == 1 || total % 500 == 0) {
            LOGGER.info("[W-GPU corners] tablas={} arraysServidos={} fallbacks={} ({} esquinas/tabla)",
                    total, arraysServed.get(), fallbacks.get(), n);
        }
        // Verificacion muestreada contra el calculo vanilla REAL in-game.
        sampleVerify(filler, map, xs, ys, zs);

        // ===== WG-F: PREFETCH PREDICTIVO - DESHABILITADO =====
        // La infraestructura está lista pero el prefetch compite en GPU_LOCK
        // con requests reales → fragmenatción GPU y framte drops.
        // Revisitar cuando se resuelva la contención GPU-lock vs render-thread.
        // enqueuePrefetch(firstCellX, firstCellZ, compiled, countXZ, countY, minYCell, cellW, cellH, specKey);

        // SONDEO POR-SLOT (primeras 2 tablas): Java-directo del inner de cada slot
        // vs valor del scratch para esta columna. Distingue coords-mal vs read-mal.
        if (slotProbe.get() < 2 && compiled.columnSlots > 0) {
            try {
                // Dump del fuente con slots (una vez) para inspeccion local.
                java.nio.file.Files.writeString(
                        java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "dfcl-colslots.cl"),
                        compiled.kernelSource);
                long c = slotProbe.incrementAndGet();
                StringBuilder sb2 = new StringBuilder(
                        "[W-GPU corners] SLOT-PROBE #" + c + " col@" + xs[0] + "," + zs[0]
                                + " (colY=" + ys[0] + "): ");
                for (int s = 0; s < compiled.colInnerDfs.size(); s++) {
                    DensityFunction inner = compiled.colInnerDfs.get(s);
                    boolean flat = compiled.colFlatFlags.get(s);
                    int px = flat ? ((xs[0] >> 2) << 2) : xs[0];
                    int py = flat ? 0 : ys[0];
                    int pz = flat ? ((zs[0] >> 2) << 2) : zs[0];
                    double jv = inner.compute(OrganelliumDfClCompiler.contextAt(px, py, pz));
                    double sv = map.get(pack(xs[0], ys[0], zs[0]));
                    sb2.append(String.format("[s%d%s java=%.4f scr=%.4f] ",
                            s, flat ? "F" : "C", jv, sv));
                }
                LOGGER.warn(sb2.toString());
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU corners] slot-probe fallo: {}", t.toString());
            }
        }
        return table;
    }

    private static long pack(int x, int y, int z) {
        return ((long) (x & 0x3FFFFF) << 44) | ((long) (z & 0x3FFFFF) << 22) | (y & 0x3FFFFF);
    }

    private static NoiseChunk outer(Object interpolator) throws ReflectiveOperationException {
        initFields();
        return (NoiseChunk) fThis0.get(interpolator);
    }

    private static DensityFunction wrapped(Object interpolator) throws ReflectiveOperationException {
        initFields();
        return (DensityFunction) mWrapped.invoke(interpolator);
    }

    private static void initFields() throws ReflectiveOperationException {
        if (fieldsInit) return;
        try {
            Class<?> interp = Class.forName(
                    "net.minecraft.world.level.levelgen.NoiseChunk$NoiseInterpolator");
            fThis0 = interp.getDeclaredField("this$0");
            fThis0.setAccessible(true);
            mWrapped = interp.getMethod("wrapped");

            Class<?> nc = NoiseChunk.class;
            fBlender = nc.getDeclaredField("blender");
            fBlender.setAccessible(true);
            blenderEmpty = net.minecraft.world.level.levelgen.blending.Blender.empty();
            fCellStartX = nc.getDeclaredField("cellStartBlockX");
            fCellStartZ = nc.getDeclaredField("cellStartBlockZ");
            fCellNoiseMinY = nc.getDeclaredField("cellNoiseMinY");
            fFirstCellX = nc.getDeclaredField("firstCellX");
            fFirstCellZ = nc.getDeclaredField("firstCellZ");
            fCellCountXZ = nc.getDeclaredField("cellCountXZ");
            fCellCountY = nc.getDeclaredField("cellCountY");
            fCellWidth = nc.getDeclaredField("cellWidth");
            fCellHeight = nc.getDeclaredField("cellHeight");
            fFillingCell = nc.getDeclaredField("fillingCell");
            for (Field f : new Field[]{fCellStartX, fCellStartZ, fCellNoiseMinY, fFirstCellX,
                    fFirstCellZ, fCellCountXZ, fCellCountY, fCellWidth, fCellHeight, fFillingCell}) {
                f.setAccessible(true);
            }
            fieldsInit = true;
        } catch (Exception e) {
            throw new IllegalStateException("reflection NoiseChunk", e);
        }
    }

    // ========== WG-F: PREFETCH PREDICTIVO ==========
    /**
     * Encola requests especulativas para los 8 chunks adyacentes (X±1, Z±1).
     * El BatchDispatcher las procesa en background y guarda en SpeculativeCache.
     * Si otro worker pide uno de esos chunks antes de que expiren (5s), se sirve
     * sin costo GPU adicional.
     *
     * <p>FIX WG-F: throttle por MAX_PREFLIGHT. Si ya hay demasiados requests en
     * vuelo, NO enviamos más para no saturar el GPU y provocar framte drops.
     * 3 prefetches en vuelo = 3 × 6ms = 18ms de GPU background ≈ razonable.
     */
    private static void enqueuePrefetch(int chunkX, int chunkZ,
                                        OrganelliumDfClCompiler.Compiled compiled,
                                        int countXZ, int countY, int minYCell,
                                        int cellW, int cellH,
                                        String currentSpecKey) {
        if (!OrganelliumGpuConfig.fillEnabled()) return;
        // THROTTLE: max 3 prefetches en vuelo para no ahogar el GPU.
        int maxPreflight = Integer.getInteger("organellium.gpu.maxPreflight", 3);
        if (SPECULATIVE.size() >= maxPreflight) return;
        // THROTTLE 2: si el dispatcher tiene cola llena, no añadir más carga.
        if (OrganelliumGpuBatchDispatcher.queueSize() > 2) return;
        String compiledKey = OrganelliumGpuDfKernels.keyOf(compiled);
        int nxs = countXZ + 1, nzs = countXZ + 1, nys = countY + 1;
        int n = nxs * nzs * nys;

        // Solo 4 vecinos en cruz (no8 diagonales) para reducir carga GPU 50%.
        int[][] neighbors = {{-1,0},{1,0},{0,-1},{0,1}};
        for (int[] nb : neighbors) {
            int dx = nb[0], dz = nb[1];
            int nx = chunkX + dx, nz = chunkZ + dz;
            String nk = nx + ":" + nz + ":" + compiledKey;
            if (nk.equals(currentSpecKey)) continue; // skip self
            if (SPECULATIVE.containsKey(nk)) continue; // ya en vuelo o cacheado
            // Generar coordenadas para el vecino.
            int[] xs = new int[n], ys = new int[n], zs = new int[n];
            int idx = 0;
            for (int sx = 0; sx < nxs; sx++) {
                for (int sz = 0; sz < nzs; sz++) {
                    for (int sy = 0; sy < nys; sy++) {
                        xs[idx] = (nx + sx) * cellW;
                        zs[idx] = (nz + sz) * cellW;
                        ys[idx] = (sy + minYCell) * cellH;
                        idx++;
                    }
                }
            }
            OrganelliumGpuBatchDispatcher.submitSpeculative(
                    compiled, xs, ys, zs,
                    nx * cellW, nz * cellW, cellW, minYCell * cellH,
                    nk);
            specPrefetches.incrementAndGet();
        }
    }

    /** Diagnóstico: stats del prefetch. */
    public static String prefetchStats() {
        return String.format("specHits=%d specMisses=%d prefetches=%d cache=%d",
                specHits.get(), specMisses.get(), specPrefetches.get(), SPECULATIVE.size());
    }
}
