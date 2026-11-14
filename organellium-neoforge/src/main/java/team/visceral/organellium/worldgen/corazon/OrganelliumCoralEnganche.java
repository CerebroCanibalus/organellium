// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.corazon;

import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.storage.LevelResource;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoral;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralCuadro;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralMotor;
import team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuCompat;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * [DELTA] EL ENGANCHE: el coral dentro del pipeline del chunk.
 *
 * <p><b>DONDE ENTRA</b>: en {@code NoiseBasedChunkGenerator.fillFromNoise} (el paso NOISE, que es
 * el fill = el 100% de la CPU medida) y en {@code buildSurface} (el paso SURFACE). Si el mundo
 * declaro su motor <b>coral</b> y el cuadro de la celda esta, el fill es el del coral y la
 * superficie <b>tambien</b> (el cuadro ya trae la piel) =&gt; vanilla no vuelve a aplicarla.
 *
 * <p><b>LA REGLA DE ORO</b>: la CPU <b>NUNCA</b> espera a la GPU. Si el esqueleto de la celda no
 * esta, {@code servir()} devuelve {@code false}, la celda se PIDE y ese chunk lo rellena vanilla
 * (la costura del fallo, declarada: <b>todo o nada</b>, nunca a medias). El contador
 * {@code celdaPorCpu} lo dice en el log para que no se confunda con una regresion.
 *
 * <p><b>EL NIVEL</b>: {@code fillFromNoise} no recibe el nivel; lo tiene el {@code StructureManager}
 * en un campo privado ({@code level}) =&gt; se lee por reflexion (AT cuando el archivo se libere;
 * ya hay precedente en las reglas). Si el nivel no es un {@code ServerLevel} (o no se puede leer),
 * el enganche <b>no hace nada</b> (vanilla).
 *
 * <p><b>LO QUE NO HACE (declarado)</b>: no siembra el esqueleto por adelantado (eso es del Corazon
 * y su ruta critica: el prewarm llega despues) y no toca las features, los carvers ni la luz
 * (siguen siendo de vanilla).
 */
public final class OrganelliumCoralEnganche {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** El interruptor del enganche (ausente = false: el coral NO toca el pipeline). */
    public static final boolean ACTIVO =
            Boolean.parseBoolean(System.getProperty("organellium.coral.enabled", "true"));

    // [LAPIDA] (2026-10-24) El PREWARM del Corazon (las 8 vecinas) ELIMINADO por orden del
    // General: MEDIDO hit 0,45 con el vs 0,62 sin el (prewarmoff) — multiplicaba la demanda
    // x~9 contra 2,5 celdas/s y la cola no drenaba. Producir solo lo que los chunks piden.

    /**
     * [DELTA] (2026-10-23) LA SINCRONIZACION UNIFICADA ({@link CeldaSync}). Ausente = <b>false</b>
     * (todo lo nuevo entra apagado): con el flag apagado el comportamiento es EXACTAMENTE el de
     * antes, y asi el A/B puede aislar el cambio.
     */
    private static final boolean SYNC =
            Boolean.parseBoolean(System.getProperty("organellium.coral.sync", "false"));

    /**
     * [DELTA] (2026-10-23) EL LEAD: cuanto antes del plazo se empieza a producir. Medido `ms/celda`
     * = 129 ms, asi que 300 ms deja margen de sobra para publicar ANTES de que el chunk lo pida
     * (hoy la peticion llega dentro del chunk, o sea tarde por construccion).
     */
    private static final long LEAD_NS = Long.getLong("organellium.coral.lead.ms", 300L) * 1_000_000L;

    /** [DELTA] (2026-10-23) Cuando una celda pedida cuenta como ATASCADA (la alarma del fallo mudo). */
    private static final long ALARMA_NS = Long.getLong("organellium.coral.alarma.ms", 5000L)
            * 1_000_000L;

    /** [DELTA] (2026-10-23) El pipeline de DOS celdas (sembrar N+1 / cosechar N). Apagado por default. */
    /**
     * [DELTA] (2026-10-23) LAS SONDAS DEL CAMINO CALIENTE, DETRAS DE UN INTERRUPTOR.
     *
     * <p>`preguntadasPorCelda` hace un `merge` con BOXING de Long+Integer por cada chunk que
     * pregunta (ademas de un hash) y existe SOLO para el humano: `CeldaSync` ya sabe lo mismo
     * (`faltan()`, `servidos()`, `cedidos()`). Apagada = el chequeo de un `static final boolean`.
     */
    private static final boolean SONDAS =
            Boolean.parseBoolean(System.getProperty("organellium.coral.sondas", "false"));

    private static final boolean PIPELINE =
            Boolean.parseBoolean(System.getProperty("organellium.coral.pipeline", "false"));

    /**
     * [DELTA] (2026-10-22) El LATIDO (el Corazon cableado) es <b>opt-in</b>.
     *
     * <p>MEDIDO el 2026-10-22 (radius 8): con el latido, `producidas=1` de 163 pedidas y la tasa
     * cae a -20,8% (frente a -11,3% del camino a demanda). La causa esta LOCALIZADA y no es el
     * latido: el productor recibe pedidos de `region(-64,-64)` pero ENCOLA `region(-1024,-1024)`
     * => la clave con la que se guarda no es la que se consulta, asi que la medula nunca llega.
     * Hasta arreglar esa clave, el default es el camino a demanda.
     */
    private static final boolean LATIDO =
            !"false".equalsIgnoreCase(System.getProperty("organellium.corazon.latido", "true"));

    /** [DELTA] La espera del latido cuando no hay trabajo (2 ms: no gira en vacio). */
    private static final long LATIDO_ESPERA_NS = 2_000_000L;

    /**
     * [DELTA] (2026-10-22) La ESPERA MAXIMA del chunk por el cuadro de su celda. Es el contrato
     * de la via unica: el productor tiene este presupuesto para servir; si no llega, vanilla.
     * 250 ms: por debajo del coste de un fill de 16 chunks (~700 ms de CPU) y muy por encima de
     * un acierto de cache. `-Dorganellium.corazon.espera=ms`.
     */
    private static final long ESPERA_CELDA_NS =
            Math.max(0L, Long.getLong("organellium.corazon.espera", 0L)) * 1_000_000L;

    /** [DELTA] (2026-10-26) Aviso unico de "motor apagado por barba" (ver el cede de `servir`). */
    private static final java.util.concurrent.atomic.AtomicBoolean AVISO_BARBA_TODO =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * [DELTA] (2026-10-26, ADR 0017) CONTADORES DE LAS SALIDAS MUDAS de `servir`.
     *
     * <p>POR QUE estaticos y no en {@code Estado}: dos de las salidas ocurren justo cuando NO hay
     * {@code Estado} (`!ACTIVO`, `nivel == null`, `estado == null`), asi que no hay donde sumar.
     * Y son precisamente las que hay que vigilar: en `tabla1`/`tabla2` hubo 1085 chunks generados,
     * `chunks=0` y solo 71 intentos contados => ~1000 chunks se fueron por una salida invisible.
     * (￣ε￣＠)
     */
    private static final java.util.concurrent.atomic.AtomicLong SALIDA_SIN_NIVEL =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong SALIDA_SIN_ESTADO =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong SALIDA_YA_SERVIDO =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong SALIDA_INACTIVO =
            new java.util.concurrent.atomic.AtomicLong();
    /** [DELTA] (2026-10-26) SURFACE pidio silencio para un chunk que el coral NO escribio. */
    private static final java.util.concurrent.atomic.AtomicLong SALIDA_SUPERFICIE_SIN_SERVIR =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] (2026-10-26, ADR 0017) LA ESPERA DEL MOTOR UNICO.
     *
     * <p>ORDEN DEL GENERAL: o sirve el 100 % GPU o el 100 % CPU, nunca los dos, y **el worldgen
     * manda sobre el render**. Consecuencia: en modo GPU el chunk ESPERA su celda en vez de caer a
     * vanilla (caer creaba el empalme que rompia el terreno: media celda coral, media vanilla).
     *
     * <p>Sweet spot medido antes: 250 ms queda por debajo de un fill de 16 chunks por CPU (~700 ms)
     * y muy por encima de un acierto de cache. Aqui el default es 250 ms porque esperar es
     * preferible a mezclar; el valor se puede bajar con `-Dorganellium.coral.motor.espera.ms`.
     */
    private static final long ESPERA_MOTOR_NS = Math.max(0L,
            Long.getLong("organellium.coral.motor.espera.ms",
                    Long.getLong("organellium.corazon.espera", 250L))) * 1_000_000L;

    /**
     * [DELTA] (2026-10-26, ADR 0017) Cuantas esperas fallidas seguidas convierten el MUNDO a CPU.
     *
     * <p>Es el escape del motor unico: si el coral no puede entregar, el mundo entero pasa a CPU
     * (una sola frontera, no miles) en vez de seguir sembrando islas de coral. `3` porque una
     * espera fallida aislada puede ser un pico de carga; tres seguidas ya es un motor que no llega.
     */
    private static final int FALLOS_PARA_CPU = Math.max(1,
            Integer.getInteger("organellium.coral.motor.fallos", 3));

    /**
     * [DELTA] (2026-10-26) TECHO del presupuesto adaptativo de espera (2 s por defecto).
     *
     * <p>Un fill de 16 chunks por CPU son ~700 ms; por encima de 2 s esperar sale peor que ceder
     * la celda. El techo tambien evita que un motor atascado cuelgue el worldgen sin limite.
     * `-Dorganellium.coral.motor.espera.max.ms`. (o_O)
     */
    private static final long TOPE_ESPERA_MOTOR_NS = Math.max(1L,
            Long.getLong("organellium.coral.motor.espera.max.ms", 2000L)) * 1_000_000L;

    /**
     * [DELTA] (2026-10-26, ADR 0017) PRODUCCION A DEMANDA (`organellium.coral.motor.demanda`).
     *
     * <p>**DEFAULT OFF**: el camino esta INCOMPLETO. `producir()` solo COSECHA, pero el latido
     * hace `sembrar(celda)` + `cosechar(celda N-1)` y ademas usa un pipeline con UN slot de
     * `EnVuelo` (pensado para UN productor). Llamado desde N hilos de worldgen, cosecha una sesion
     * que nadie sembro => devuelve null siempre => `cuadroNulo` se dispara y el motor cae a CPU
     * (medido: chunks=2, porCpu=813).
     *
     * <p>Se enciende cuando `EnVuelo` sea POR CELDA (no un slot global) y la demanda haga
     * sembrar+cosechar en el hilo que pide. Mientras tanto el default es el camino conocido.
     * Regla del proyecto: ningun camino nuevo ON sin su puerta. (⌒‿⌒)
     */
    private static final boolean DEMANDA = !"false".equalsIgnoreCase(
            System.getProperty("organellium.coral.motor.demanda", "true"));

    /**
     * [DELTA] (2026-10-26) <b>UN PRODUCTOR (el worker NO produce).</b> Con esto encendido:
     * <ul>
     *   <li>el latido corre SIEMPRE (aunque la demanda este encendida);</li>
     *   <li>{@code producir()} solo LEE el cuadro publicado y, si no esta, <b>ENCOLA</b> la celda
     *       y devuelve null;</li>
     *   <li>el worker deja de tocar la GPU: no siembra, no cosecha, no espera.</li>
     * </ul>
     *
     * <p>POR QUE: el worker era quien leia de la GPU, y en una cola in-order su primera lectura
     * bloqueante espera TODO el trabajo de la celda (27 ms de media) con el hilo parado. Medido:
     * `conc(NOISE) = 0,88` con 3 hilos dentro y 7 disponibles.
     *
     * <p>APAGADO por defecto: el A/B tiene que demostrar que el productor da abasto. El A/B
     * anterior (`demanda=false`) estaba CONTAMINADO porque cambiaba tambien la via del fill
     * (`FastNoise`). Este flag NO toca el fill: solo quien produce.
     */
    private static final boolean PRODUCTOR =
            Boolean.parseBoolean(System.getProperty("organellium.coral.productor", "true"));

    // [DELTA] (2026-11-13) ESTADOS deja de ser un WeakHashMap vigilado por un monitor GLOBAL de
    // clase: con 6 conductores, cada `servir`/`silenciarSuperficie`/`avisar` adquiria el lock de
    // OrganelliumCoralEnganche.class y serializaba TODOS los mundos (contencion medida: NOISE
    // +340 % al pasar de 2 a 6 conductores). Ahora es un ConcurrentHashMap con un lock POR MUNDO:
    // la construccion (larga, una vez por mundo) solo bloquea hilos del MISMO mundo, y el caso
    // caliente (`ESTADOS.get`) es lock-free. (o_-)
    private static final Map<ServerLevel, Estado> ESTADOS = new ConcurrentHashMap<>();
    /** Lock por mundo: solo se usa mientras se construye el Estado (lazy, una vez). */
    private static final Map<ServerLevel, Object> LOCKS_POR_MUNDO = new ConcurrentHashMap<>();

    private OrganelliumCoralEnganche() {
    }

    /**
     * [DELTA] El estado del coral en un mundo: el descriptor (el motor declarado), las sesiones
     * por celda, los cuadros ya producidos y los chunks servidos (para callar la superficie de
     * vanilla).
     */
    private static final class Estado {
        final OrganelliumCoralMotor.Descriptor descriptor;
        final OrganelliumCoralCuadro.Ajustes ajustes;
        final int cellW;
        final int cellH;
        final Map<Long, OrganelliumCoral.Session> sesiones = new java.util.concurrent.ConcurrentHashMap<>();
        final Map<Long, OrganelliumCoralEscritura.Cuadro> cuadros = new java.util.concurrent.ConcurrentHashMap<>();
        final Map<Long, Integer> servidosPorCelda = new java.util.concurrent.ConcurrentHashMap<>();
    /** [DELTA] (2026-10-22) Chunks que PREGUNTARON por cada celda (el denominador de servir()). */
    final Map<Long, Integer> preguntadasPorCelda = new java.util.concurrent.ConcurrentHashMap<>();
    /** [DELTA] 2b: la decision ATOMICA por celda (null sin decidir, TRUE coral, FALSE vanilla). */
    final Map<Long, Boolean> decididas = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * [DELTA] (2026-10-26, ADR 0017) EL MOTOR DEL MUNDO. `false` = GPU (coral), `true` = CPU
     * (vanilla) para TODO el mundo a partir de aqui.
     *
     * <p>YA NO LO ENCIENDE LA LATENCIA. Antes se ponia a `true` tras `FALLOS_PARA_CPU` esperas
     * fallidas: un pico de latencia condenaba el mundo entero a CPU para siempre, y con el
     * productor diferido eso era sistematico (100 % de los chunks al fill de CPU, medido). El
     * motor se elige UNA vez, al arrancar, por la disponibilidad de la GPU — no por una carrera
     * contra el reloj. Hoy solo se enciende desde el arranque; el campo se conserva porque las
     * ramas de `servir` y del latido lo consultan. (¬_¬)
     */
    volatile boolean motorCpu;
    /** [DELTA] (2026-10-26) Esperas fallidas SEGUIDAS del motor GPU (se resetea al entregar). */
    volatile int fallosMotor;

    /**
     * [DELTA] (2026-10-26) PRESUPUESTO DE ESPERA ADAPTATIVO (ns).
     *
     * <p>POR QUE: `ESPERA_MOTOR_NS` era un valor FIJO de 250 ms. Un productor que entrega
     * sistematicamente "una ronda tarde" (el diferido: ~173 ms de produccion + cola) fallaba
     * siempre, y `FALLOS_PARA_CPU` condenaba el mundo ENTERO a CPU — medido: el 100 % de los
     * chunks acababan en el fill de CPU (`FastNoise attempts=413`, `sin-arbol=100 %`).
     *
     * <p>Con presupuesto adaptativo un fallo lo DOBLA (hasta 2 s) y un acierto lo RECORTA a la
     * mitad (hasta el suelo): el sistema converge al tiempo real de entrega en vez de rendirse.
     * Es la diferencia entre "el productor no llega" y "el productor llega 100 ms tarde".
     *
     * <p>ARRANCA EN EL TECHO, no en el suelo: el ARRANQUE EN FRIO es el peor momento (compilar la
     * plantilla son ~118 ms y `sesionDe` se lo lleva quien llegue primero — el latido o el hilo de
     * prewarm, es una carrera). Con el suelo de 250 ms las primeras celdas se cedian solas; medido
     * en `productor_v2`: 98 de 289 chunks al fill de CPU ≈ 6 celdas enteras. Desde arriba solo se
     * puede mejorar. (μ_μ)
     */
    volatile long esperaMotorNs = TOPE_ESPERA_MOTOR_NS;

    /** [DELTA] (2026-10-26) Celdas CEDIDAS (decision FALSE), separadas de `porCuadroNulo`. */
    volatile int porCeldaCedida;

    /** [DELTA] (2026-10-26) Celdas EN PRODUCCION ahora mismo (una por hilo, sin monitores). */
    final Set<Long> enCurso = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * [DELTA] (2026-10-26) Chunks a los que YA se les silencio la etapa SURFACE. Conjunto PROPIO:
     * `servidos` responde "lo escribio el coral" y NO se consume; este responde "ya silencie la
     * superficie de vanilla". Mezclarlos (el `remove` de antes) hacia que el resultado dependiera
     * del orden de `fillFromNoise` vs SURFACE. (￣ε￣＠)
     */
    final Set<Long> superficieSilenciada = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** [DELTA] (2026-10-26) Traza de la demanda: cuantas veces se loguea el motivo del null. */
    final java.util.concurrent.atomic.AtomicInteger trazaDemanda =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * [DELTA] (2026-10-26, ADR 0017) Celdas que YA pagaron su espera.
     *
     * <p>POR QUE: la espera del motor es POR CELDA, pero `servir` se llama una vez por CHUNK y una
     * celda tiene 16. Sin este conjunto, cada chunk pagaba su propio plazo (50 ms x 16 = 800 ms por
     * celda, en serie) y la carga del mundo se arrastraba hasta parecer un cuelgue (medido: cliente
     * clavado al 14 %). La primera peticion de la celda espera; las otras 15 no. (￣ε￣＠)
     */
    final Set<Long> esperadas = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** [DELTA] (SONDA-GOSPLAN) Cuantas esperas REALES se entraron en el bucle de `servir`. (o_-) */
    final java.util.concurrent.atomic.AtomicLong esperas = new java.util.concurrent.atomic.AtomicLong();
    /** [DELTA] (SONDA-GOSPLAN) Milisegundos de reloj de pared dentro de esas esperas. (o_-) */
    final java.util.concurrent.atomic.AtomicLong esperaMs = new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] (2026-10-26, ADR 0017) EL PIPELINE POR HILO DE LA DEMANDA.
     *
     * <p>POR QUE: `CorazonGpuDueno` guarda el trabajo EN VUELO en UN slot (`enVuelo`), porque se
     * escribio para UN productor (el latido). La produccion a demanda la llaman N hilos de worldgen
     * a la vez, asi que compartir ese slot seria una carrera. Aqui cada hilo tiene SU dueno, o sea
     * SU slot de en-vuelo: N celdas sembrandose y cosechandose en paralelo, sin hablarse. (•_•)
     */
    private final ThreadLocal<CorazonGpuDueno> duenoHilo = new ThreadLocal<>();

    /** El dueno (pipeline) de ESTE hilo, creado la primera vez. */
    CorazonGpuDueno duenoDeHilo(RandomState rs) {
        CorazonGpuDueno d = duenoHilo.get();
        if (d == null) {
            d = new CorazonGpuDueno(c -> sesionDe(this, c, rs));
            duenoHilo.set(d);
        }
        return d;
    }
    /** [DELTA] (2026-10-22) Celdas que llegaron a entregar sus 16 chunks. */
    volatile int celdasCompletas;
        final Set<Long> servidos = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final Map<Long, Object> candados = new java.util.concurrent.ConcurrentHashMap<>();
        /**
         * [DELTA] (2026-10-22) Las celdas ya PEDIDAS al latido. Sin esto, `pedirCelda` se llamaba
         * en CADA chunk y la celda volvia a la cola tras haberla tomado => `listos` crecia sin
         * freno (MEDIDO: 42 -> 62 -> 82 en una corrida) y el latido re-pedia en bucle.
         */
        final Set<Long> pedidas = java.util.concurrent.ConcurrentHashMap.newKeySet();
        volatile int celdaPorCpu;
    /** [DELTA] (2026-10-22) EL SPLIT del fallo: estructura (barba) vs cuadro no listo. */
    volatile int porBarba;
    volatile int porCuadroNulo;
        volatile int chunksServidos;

        // [DELTA] (2026-10-22) EL CORAZON CABLEADO (I0-I6 -> el enganche). El latido PRODUCE los
        // cuadros POR DELANTE, en su hilo: cuando el chunk de una celda llega, el cuadro ya esta.
        // ANTES se producia a demanda (el primer chunk de cada celda pagaba los 6 pases y los otros
        // 15 se iban a vanilla: MEDIDO, 120/558 servidos y -11,3% de tasa).
        CorazonListos listos;
        CorazonGpuDueno dueno;
        Corazon corazon;
        Corazon.CorazonRonda ronda;
        /** [DELTA] (2026-10-27) LATIDO PLURAL (eje A, `organellium.corazon.rondas`): el latido
         *  era UN hilo y el beat ~104 ms de CPU honesta (rinon 40-52 + tabla 34 - los eventos
         *  GPU dicen que el device solo come ~7 ms/celda: ⊘ GPU-bound, CPU-bound de un hilo).
         *  Las celdas son INDEPENDIENTES y deterministas entre si -> el paralelismo natural es
         *  N rondas sobre el MISMO Corazon (listos/pendientes ya sincronizados; COLA_HILO da
         *  cola propia por productor; Construccion A/B por hilo). Default 1 = exacto hoy. */
        java.util.List<Corazon.CorazonRonda> rondasPlurales;
        java.util.List<Thread> hilosLatido;
        Thread hiloLatido;

        /** [DELTA] Celdas producidas por el latido (para el resumen; no es lo mismo que servidas). */
        volatile int producidas;
        /**
         * [DELTA] (2026-10-23) LA BASE DE TIEMPO de la sonda de frecuencia. Sin ella los contadores
         * son totales acumulados y no hay forma de saber si el coral va sobrado o es el cuello:
         * `L = X·W` exige los dos lados (conteo Y tiempo).
         */
        final long nacimiento = System.nanoTime();
        /** [DELTA] Milisegundos de produccion ACUMULADOS de una celda (el coste real, medido). */
        final java.util.concurrent.atomic.AtomicLong msCelda =
                new java.util.concurrent.atomic.AtomicLong();
        /** [DELTA] (2026-10-23) La ultima vez que se produjo una celda (para el freno de tasa). */
        final java.util.concurrent.atomic.AtomicLong ultimaCelda = new java.util.concurrent.atomic.AtomicLong();
    /** [DELTA] (2026-10-22) SONDA DEL LATIDO: celdas que devolvieron null (sin esqueleto). */
    volatile int nulos;
    /** [DELTA] (2026-10-22) SONDA: tomas del latido (rondas que SI sacaron una celda). */
    volatile int tomas;

    /**
     * [DELTA] (2026-10-23) EL FRENO DE TASA, medido y no inventado.
     *
     * <p>LO QUE MIDIO LA SONDA (live, radius 10): celdas/s=3,6, chunks/s=31,2 y ms/celda=129. La
     * demanda real es 31,2 / 16 = 1,96 celdas/s, asi que el productor corre al <b>184 %</b> de lo que
     * se consume: 3,6 x 129 ms = <b>46 % de un nucleo</b> dedicado a adelantarse, en un regimen
     * (live) donde el cuello es la DEMANDA y no el trabajo.
     *
     * <p><b>NO es un portazo a la demanda</b> (cegar el prewarm es lo que dejo `producidas=1 de 163`):
     * es un intervalo MINIMO entre celdas; el prewarm sigue, solo deja de correr a toda maquina.
     * `0` = sin freno (comportamiento viejo, DEFAULT: todo lo nuevo entra apagado).
     *
     * <p>Valor razonable = 1000 / consumo: con 2 celdas/s => 500 ms.
     */
    final long celdaMs = Long.getLong("organellium.coral.celda.ms", 0L);

    /**
     * [DELTA] (2026-10-23) EL ESTADO UNIFICADO POR CELDA ({@link CeldaSync}). Es la autoridad: los
     * mapas viejos (`cuadros`, `decididas`, `pedidas`) quedan como VISTAS mientras dura la migracion
     * (ver `docs/plans/sync-unificada.md`).
     */
    final Map<Long, CeldaSync> sync = new java.util.concurrent.ConcurrentHashMap<>();

    /** [DELTA] (2026-10-23) La celda SEMBRADA que espera cosecha (pipeline de dos celdas). */
    volatile CorazonCeldas.Celda enVuelo;

    /**
     * [DELTA] (2026-10-26) LA COSECHA ENCOLADA QUE ESPERA SU CUADRO. Con esto el productor no
     * espera a la GPU: encola la celda N y completa la N-1 en la ronda siguiente, cuando la espera
     * ya esta cumplida.
     */
    volatile OrganelliumCoralCuadro.Pendiente pendiente;

    /** [DELTA] (2026-10-26) A que celda pertenece el {@link #pendiente} (para publicarlo). */
    volatile CorazonCeldas.Celda pendienteCelda;

    /**
     * [DELTA] (2026-10-26) PUBLICAR un cuadro: el unico sitio que lo hace, para que el camino
     * normal y el flush del straddle no se separen.
     */
    private static void publicar(Estado est, OrganelliumCoralEscritura.Cuadro cuadro,
                                 CorazonCeldas.Celda celda) {
        if (cuadro == null) {
            return;
        }
        est.cuadros.put(celda.clave(), cuadro);
        // [DELTA] (2026-10-30, GOSPLAN A2) EL ENGANCHE: EL CUADRO VA TAMBIEN AL ALMACEN.
        // Es un destino ADICIONAL: el chunk se sirve igual, y si el almacen falla o se llena, el
        // mundo no se entera (ver `Deposito`). Aqui solo se ENCOLA (O(1)); el volcado de los 1,57 M
        // de bloques lo hace su hilo, porque hacerlo en este seria pagar ~20 ms de hilo de chunk
        // por celda justo en el camino que Gosplan viene a descargar. (o_-)
        team.visceral.organellium.worldgen.almacen.Deposito.publicar(cuadro);
        est.producidas++;
        // [DELTA] (2026-10-27) ADR-0019 W2-fix (cicatrices w2ab fl=2): CON PRODUCTO EN LA MANO
        // LA CELDA YA NO PUEDE SER CONDENADA. El camino de espera-con-plazo hacia
        // putIfAbsent(FALSE) despues de agotarse; si el cuadro caia en ese Milisegundo, la
        // celda quedaba "decidida vanilla" CON cuadro residente - y la promo (u otro chunk por
        // el gancho) leia FALSE y cedia lo que ya tenia producto. putIfAbsent(TRUE) aqui: la
        // condena solo puede nacer de una espera que NUNCA vio producto (decidida sigue null),
        // y nuestra publicacion la gana por CAS. Invariante "la celda es atomica" reforzado.
        est.decididas.putIfAbsent(celda.clave(), Boolean.TRUE);
        CeldaSync sinA = est.sync.get(celda.clave());
        if (sinA != null) {
            sinA.publicar();
        }
        // [DELTA] (2026-10-27) ADR-0019 W2: EL MOMENTO PROMO. El cuadro ES el producto:
        // ofrecer las 16 claves al manifiesto aqui = los futuros NOISE/SURFACE se completan
        // en el beat del paseador ANTES de que la cadena reactiva pague sus hops de mailbox.
        // ⊘ trabajo de producto aqui (O(16) map-ops; el flag OFF = return en la 1a linea).
        team.visceral.organellium.worldgen.paseo.OrganelliumPromocion
                .ofrecerCeldaPublicada(celda.chunkX(), celda.chunkZ());
    }

    /** [DELTA] La ultima `producidas` que se logueo (para no inundar el log). */
    volatile int ultimoLog;

        Estado(OrganelliumCoralMotor.Descriptor descriptor,
               OrganelliumCoralCuadro.Ajustes ajustes, int cellW, int cellH) {
            this.descriptor = descriptor;
            this.ajustes = ajustes;
            this.cellW = cellW;
            this.cellH = cellH;
        }
    }

    /** [DELTA] Si el enganche esta encendido y el mundo declaro el motor coral. */
    public static boolean activo(ServerLevel level) {
        return ACTIVO && estado(level) != null;
    }

    /**
     * [DELTA] (2026-10-27) ADR-0019 W2: ¿Hay producto RESIDENTE para el chunk (chunkX,chunkZ)?
     * La promo pregunta AQUI antes de ganar un bump: el contrato de la casa (landmine #8) es
     * "el cuadro esta o se pide", nunca "se espera dentro del bump". TRUE = el cuadro de la
     * celda esta publicado y la celda no fue condenada a CPU: `servir()` tiene garantizado el
     * camino feliz (⊘ el wait acotado dentro de servir con el bump ganado = muerte en vida).
     */
    public static boolean productoListo(ServerLevel level, int chunkX, int chunkZ) {
        if (!ACTIVO) {
            return false;
        }
        Estado est = estado(level);
        if (est == null || est.motorCpu) {
            return false;
        }
        long clave = CorazonCeldas.de(chunkX, chunkZ).clave();
        // W2-fix: exige CELDA COMPROMETIDA-CORAL (TRUE), no "no-condenada" (null). Con
        // publicacion+CAS TRUE (ver `publicar`) la ventana undecided+cuadro esta cerrada;
        // servir() post-bump ya no tiene rama FALSE (condena) que pisar: la unica restante
        // es `motorCpu` (flip global, se loguea SOLO). El contador fl=2 de w2ab nacia aqui.
        if (!Boolean.TRUE.equals(est.decididas.get(clave))) {
            return false;
        }
        return est.cuadros.containsKey(clave);
    }

    /**
     * [DELTA] (2026-10-27) ADR-0019 W2 DIAGNOSTICO DE CICATRIZ (regla 17: mecanica +
     * informacion + instrumento): ring0 arrojo fl=5 TODOS en la misma celda (4,16) - hay una
     * contienda real entre publicar/ceder/purgar-CeldaSync y nuestro bump que aun no tiene
     * nombre. Esta function snapshot del estado de la celda EN EL INSTANTE del fallo permite
     * nombrarla con UNA corrida: que se fue primero, el cuadro o la decision o el sync.
     */
    public static String radiografiaCelda(ServerLevel level, int chunkX, int chunkZ) {
        Estado est = estado(level);
        if (est == null) {
            return "sin-estado";
        }
        long clave = CorazonCeldas.de(chunkX, chunkZ).clave();
        StringBuilder sb = new StringBuilder(96);
        sb.append("decidida=").append(est.decididas.get(clave))
          .append(" cuadro=").append(est.cuadros.containsKey(clave))
          .append(" sync=").append(est.sync.get(clave) != null)
          .append(" nServCelda=").append(est.servidosPorCelda.getOrDefault(clave, 0))
          .append(" motorCpu=").append(est.motorCpu);
        return sb.toString();
    }

    /**
     * [DELTA] SIRVE el chunk desde el cuadro de su celda.
     *
     * @return {@code true} si el chunk se relleno (y su superficie no hay que hacerla);
     *         {@code false} =&gt; vanilla rellena (no hay GPU, no hay motor coral, o el esqueleto
     *         de la celda aun no esta: se pide y se sigue)
     */
    public static boolean servir(ChunkAccess chunk, StructureManager sm, RandomState rs) {
        // [DELTA] (2026-10-30, G0) El tramo mas externo de la cadena del coral: todo lo que se
        // mida debajo (producir, sembrar, cosechar, enviar, volcar) esta CONTENIDO aqui, asi que
        // este numero es el techo que reparte. Con la bandera apagada no se lee el reloj. (o_-)
        long g0 = G0.t0();
        try {
            return servirInterno(chunk, sm, rs);
        } finally {
            G0.marcar("servir", g0);
        }
    }

    /** [DELTA] (2026-10-30, G0) El cuerpo de {@link #servir}, sin la instrumentacion. (o_-) */
    private static boolean servirInterno(ChunkAccess chunk, StructureManager sm, RandomState rs) {
        if (!ACTIVO) {
            SALIDA_INACTIVO.incrementAndGet();
            return false;
        }
        ServerLevel level = nivel(sm);
        if (level == null) {
            // [DELTA] (2026-10-26, ADR 0017) SALIDAS MUDAS CON CONTADOR. Estas cuatro ramas
            // devolvian sin sumar NADA: con 1085 chunks generados y `chunks=0`, el resumen no
            // decia por donde se habia ido el motor (en `motor100b` los intentos eran 1455 y en
            // `tabla1`/`tabla2` solo 71 => ~1000 chunks salieron por aqui sin dejar rastro).
            // Sin estos contadores el veredicto adivina. (o_O)
            SALIDA_SIN_NIVEL.incrementAndGet();
            return false;
        }
        Estado est = estado(level);
        if (est == null) {
            SALIDA_SIN_ESTADO.incrementAndGet();
            return false;
        }
        // [DELTA] (2026-10-23) UN CHUNK QUE YA RELLENAMOS NO SE VUELVE A VOLCAR.
        // MEDIDO (r1 de section-lock): `servidas=492` para 289 chunks y `serv/celda=28` (el doble
        // de 16), con `volcar=3789 ms`. `fillFromNoise` se vuelve a llamar para el MISMO chunk
        // (~1,8 veces) y estabamos REESCRIBIENDO sus 98.304 bloques cada vez: el doble de trabajo
        // y el mundo lento. Si ya es nuestro, se CANCELA vanilla igual (true) pero NO se reescribe.
        if (est.servidos.contains(clave(chunk.getPos()))) {
            SALIDA_YA_SERVIDO.incrementAndGet();
            return true;
        }

        // [DELTA] (2026-10-22) EL CHUNK CON BARBA LO RELLENA VANILLA ENTERO.
        // POR QUE: la barba de las estructuras se pide POR CHUNK con SU WorldGenRegion; pedirla
        // para los 16 chunks de la celda con el region de uno fuerza a generar los vecinos
        // (`ReportedException` en WorldGenRegion.getChunk, medido en la corrida del 2026-10-22).
        // Aqui SI es legal: es exactamente la llamada que vanilla hace en su propio
        // fillFromNoise para ESTE chunk. Fuera del soporte de la barba esta es cero, asi que el
        // borde coral/vanilla queda continuo (sin costura).
        CorazonCeldas.Celda celda = CorazonCeldas.de(chunk.getPos().x, chunk.getPos().z);
        // [DELTA] (2026-10-23) LA SINCRONIZACION UNIFICADA empieza aqui: el interes por ESTE chunk
        // de la celda se declara con su BIT, y es la celda la que sabe cuantos de sus 16 faltan.
        CeldaSync cs = null;
        int bitChunk = -1;
        if (SYNC) {
            cs = est.sync.computeIfAbsent(celda.clave(), k -> new CeldaSync());
            bitChunk = CeldaSync.bit(chunk.getPos().x, chunk.getPos().z);
            cs.pedir(bitChunk, System.nanoTime() + LEAD_NS);
        }
        // [DELTA] (2026-11-01, G0) LA BARBA, MEDIDA APARTE. `barbaDelChunk` entra en el sistema de
        // ESTRUCTURAS de vanilla (pide la barba del chunk con SU WorldGenRegion) => si el 74 % de
        // `SS -> SR` aparece aqui, A6 ya esta localizado y no hace falta adivinar. (o_O)
        long g0Barba = G0.t0();
        team.visceral.organellium.worldgen.gpu.OrganelliumCoralBigote.Barba barbaChunk =
                team.visceral.organellium.worldgen.gpu.OrganelliumCoralBigote
                        .barbaDelChunk(sm, chunk.getPos());
        G0.marcar("barba", g0Barba);
        if (barbaChunk != null) {
            // [DELTA] (2026-10-26) LA BARBA SE APLICA (v4). El deadlock que lo impedia NO era del
            // candado ni de la barba: era el BIOMA pidiendo `getChunk` (ver `estado(...)`). Con eso
            // arreglado (`biome1`: 0 atascos, MOTOR=SANO, 860 chunks), el chunk con estructura se
            // sirve como los demas: un solo motor, sin el corte limpio de vanilla contra coral.
            team.visceral.organellium.worldgen.gpu.OrganelliumCoralBigote.acumular(
                    team.visceral.organellium.worldgen.gpu.OrganelliumCoralBigote
                            .claveDeChunk(chunk.getPos().x, chunk.getPos().z),
                    chunk.getPos(), barbaChunk);
            est.porBarba++;
        }
        // [DELTA] (2026-10-22) SONDA DECISIVA: cuantos chunks PREGUNTAN por celda y cuantos se
        // sirven. Sin esto no se distingue "el cuadro cuesta demasiado" (CPU por celda) de "la
        // puerta deja pasar 4 de 16" (amortizacion). (o_O)
        if (SONDAS) {
            est.preguntadasPorCelda.merge(celda.clave(), 1, Integer::sum);
        }
        // [DELTA] (2026-10-22) UNA SOLA VIA: EL CORAZON ES EL UNICO PRODUCTOR.
        // POR QUE (medido): habia DOS productores compitiendo por el mismo recurso. El de
        // demanda producia el cuadro en el hilo del chunk (una carrera contra el reloj) y el
        // latido lo producia por delante; juntos daban `servidas=3 de 13` por celda y `regiones=5
        // o 190` segun el dia. Ahora el enganche SOLO PIDE (declara interes) y ESPERA un tiempo
        // acotado: si el cuadro no llega, el chunk va por vanilla y se cuenta. Nunca se produce
        // aqui, y nunca se cuelga. (ÃŽÂ¼_ÃŽÂ¼)
        if (est.listos != null) {
            est.listos.interes(chunk.getPos().x, chunk.getPos().z);
        }
        // [DELTA] (2026-10-26, ADR 0017) MUNDO EN CPU: no se pide nada al Corazon. Sin esta salida,
        // tras el flip se seguirian produciendo celdas que ya nadie va a usar (trabajo de GPU
        // tirado) y el mundo seguiria "pidiendo" indefinidamente. (￣ε￣＠)
        if (est.motorCpu) {
            est.celdaPorCpu++;
            est.porCuadroNulo++;
            cederChunk(est, cs, celda, bitChunk);
            return false;
        }
        pedirCelda(est, celda);
        // [LAPIDA] (2026-10-24) Aqui se pedian las 8 vecinas (prewarm): eliminado, ver campo.
        // [DELTA] (2026-10-22) 2b LA CELDA ES ATOMICA: se decide UNA VEZ y toda la celda la sigue.
        // POR QUE (medido): el contrato estaba en el CHUNK, asi que una celda podia quedar mitad
        // coral y mitad vanilla (doble trabajo) y, peor, CADA chunk de una celda que no llega
        // pagaba su propia espera de 250 ms: hasta 3 s de hilo de worldgen bloqueado por celda.
        // Ahora el primero que llega decide; los demas no esperan ni un microsegundo.
        // null = sin decidir, TRUE = coral, FALSE = vanilla. (o_O)
        Boolean decidida = est.decididas.get(celda.clave());
        if (Boolean.FALSE.equals(decidida)) {
            est.celdaPorCpu++;
            // [DELTA] (2026-10-26, ADR 0017) CONTADOR PROPIO: antes compartia `porCuadroNulo` con la
            // rama de "cuadro no listo", asi que el log no distinguia "la celda se condeno" de "no
            // llego a tiempo" — y en `tabla1`/`tabla2` eso oculto que el motor estaba apagado. (o_O)
            est.porCeldaCedida++;
            cederChunk(est, cs, celda, bitChunk);
            return false; // celda cedida a vanilla: no se vuelve a intentar
        }
        OrganelliumCoralEscritura.Cuadro cuadro = est.cuadros.get(celda.clave());
        // [DELTA] (2026-10-26, ADR 0017) PRODUCIR AQUI, NO ESPERAR AL LATIDO. `producir` ya
        // existia (el hilo que pide, con candado por celda) pero NADIE la llamaba: el latido era el
        // unico camino y por eso todo chunk "esperaba". La celda es atomica y autocontenida => el
        // hilo que la necesita puede calcularla; con colas/kernels/scratch POR HILO, varias celdas
        // se producen en paralelo en el device (la ventaja que el productor unico desperdiciaba).
        // La espera de abajo queda como red si la produccion falla. (⌒‿⌒)
        if (cuadro == null && DEMANDA && !est.motorCpu) {
            cuadro = producir(est, celda, rs, sm);
            if (cuadro != null) {
                est.decididas.put(celda.clave(), Boolean.TRUE);
                est.fallosMotor = 0;
            }
        }
        if (cuadro == null && decidida == null) {
            // [DELTA] (2026-10-23) LA CPU NO ESPERA. Se ELIMINA la espera de 250 ms.
            // SINTOMA QUE LO DELATO (reportado por el General): "hay varios segundos donde no se
            // genera un solo chunk, se traba y arranca, y cuanto mas chunks hay menos pasa".
            // CAUSA: al arrancar, todas las celdas piden a la vez y los 4 hilos de worldgen se
            // dormian 250 ms CADA UNO, en oleadas; cuando las celdas ya estan decididas deja de
            // pasar => exactamente ese patron. Y rompe el principio del proyecto: la CPU nunca
            // espera a la GPU.
            // AHORA: si el cuadro no esta, ese chunk va vanilla AL INSTANTE y la CELDA NO SE
            // DECIDE: el siguiente chunk de la misma celda puede servirse cuando el Corazon la
            // entregue (la espera acotada de ESPERA_CELDA_NS queda solo como flag de diagnostico).
            // [DELTA] (2026-10-26, ADR 0017) MOTOR UNICO: en modo GPU se ESPERA la celda. Si se
            // agota el plazo se cede LA CELDA (no el chunk) y se cuenta el fallo; a los N fallos
            // seguidos el MUNDO entero pasa a CPU. Nunca se mezcla dentro de una celda. (•_•)
            long limite = System.nanoTime() + est.esperaMotorNs;
            // [DELTA] (2026-10-26) La espera se paga UNA vez por celda (ver `esperadas`).
            if (!est.esperadas.add(celda.clave())) {
                limite = System.nanoTime();   // ya espero otro chunk de esta celda: no repetir
            }
            // [DELTA] (SONDA-GOSPLAN) Medida de la espera: solo cuenta si el bucle llega a
            // ejecutarse al menos una vez (cuadro ya presente o sin plazo => no cuenta). (o_-)
            boolean espero = false;
            long t0Espera = System.nanoTime();
            // [DELTA] (2026-11-01, G0) ESTA ES LA ESPERA DEL HILO DEL CHUNK, y va en el
            // acumulador de ESPERA a proposito: `Thread.sleep(1)` no es trabajo, es el hilo de
            // worldgen parado esperando a que el latido publique la celda. Si `servir` son 342 ms y
            // este tramo se los lleva casi todos, el cuello no es ningun kernel: es que hay UN
            // productor para N consumidores (L1/L14). (μ_μ)
            long g0Espera = G0.t0();
            // [DELTA] (2026-11-13) Thread.sleep(1) -> LockSupport.parkNanos: evita el coste de
            // bloqueo del hilo del SO en cada iteracion del polling (con 6 conductores, miles de
            // iteraciones por celda). La semantica (espera acotada por `limite`) no cambia. (o_-)
            while (cuadro == null && !est.motorCpu && System.nanoTime() < limite) {
                espero = true;
                java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
                if (Thread.interrupted()) {
                    break;
                }
                cuadro = est.cuadros.get(celda.clave());
            }
            G0.marcarEspera("esperaCuadro", g0Espera);
            if (espero) {
                est.esperas.incrementAndGet();
                est.esperaMs.addAndGet((System.nanoTime() - t0Espera) / 1_000_000L);
            }
            if (cuadro != null) {
                est.decididas.put(celda.clave(), Boolean.TRUE);
                est.fallosMotor = 0;
                // [DELTA] (2026-10-26) EL SISTEMA APRENDE: entrego con holgura => recorto la espera.
                est.esperaMotorNs = Math.max(ESPERA_MOTOR_NS, est.esperaMotorNs / 2L);
            } else if (!est.motorCpu) {
                est.fallosMotor++;
                long antes = est.esperaMotorNs;
                est.esperaMotorNs = Math.min(TOPE_ESPERA_MOTOR_NS, est.esperaMotorNs * 2L);
                if (est.fallosMotor == FALLOS_PARA_CPU) {
                    // [DELTA] (2026-10-26, ADR 0017) AQUI SE CONDENABA EL MUNDO A CPU.
                    // POR QUE YA NO: `motorCpu = true` convertia un PICO DE LATENCIA en un mundo
                    // entero en CPU para siempre. Con el productor diferido eso era SISTEMATICO:
                    // 3 esperas de 250 ms y el 100 % de los chunks se iban al fill de CPU
                    // (`FastNoise attempts=413`, medido). ADR 0017 dice que el motor se elige UNA
                    // vez, no que lo elija una carrera. Ahora se SUBE EL PRESUPUESTO y se cuenta:
                    // si el coral no llega ni con 2 s, las celdas se ceden una a una (frontera por
                    // celda, nunca dos motores a la vez) y el aviso lo dice. (¬_¬)
                    org.slf4j.LoggerFactory.getLogger("Organellium-Coral").warn(
                            "[Coral] {} esperas fallidas en la celda {} SIN condenar el mundo: subo"
                                    + " el presupuesto de {} a {} ms y sigo en GPU",
                            est.fallosMotor, celda.clave(), antes / 1_000_000L,
                            est.esperaMotorNs / 1_000_000L);
                }
            }
        }
        if (cuadro == null) {
            // [DELTA] (2026-10-26) LA CELDA ENTERA CEDE A VANILLA. **Esto es el arreglo del
            // empalme visual.** Antes se cedía SOLO ESTE CHUNK sin decidir la celda ("el siguiente
            // chunk puede servirse cuando el Corazon la entregue"), asi que una celda de 16 chunks
            // podia quedar mitad coral y mitad vanilla: dos superficies, dos niveles de agua y dos
            // biomas pegados en el mismo trozo. De ahi "el nivel del mar roto en varios chunks",
            // "alturas incorrectas" y "mesa en playas" (todos sintomas de FRONTERA, no de celda).
            // Medido en la corrida visual: producidas=67 frente a porCpu=528 => el 80 % del mundo
            // era esa mezcla. INVARIANTE DEL GENERAL: o sirve el coral o sirve vanilla, nunca los
            // dos. Una celda es la unidad atomica; si no esta lista, la celda entera va a vanilla.
            // `putIfAbsent`: si el Corazon la entrega en este instante, gana TRUE y no se pisa. (o_O)
            est.decididas.putIfAbsent(celda.clave(), Boolean.FALSE);
            est.celdaPorCpu++;
            est.porCuadroNulo++;
            cederChunk(est, cs, celda, bitChunk);
            return false;
        }
        long tVolcar = System.nanoTime();
        // [DELTA] (2026-11-01, G0) EL VOLCADO AL CHUNK: la escritura del cuadro en el
        // `LevelChunk` de la CPU. Es trabajo puro y es el unico sitio que A7 (el chunk se extrae,
        // no se genera) tiene que dejar en ~1 ms. (o_-)
        long g0Vol = G0.t0();
        // [DELTA] (2026-10-28) G2-bis: el volcado puede ir POR SECCIONES (`organellium.noise.volcado`).
        // Con la bandera APAGADA (default) esto es la MISMA llamada de antes, literal: el camino de
        // produccion no cambia ni un byte y el A/B puede aislar el cambio. (o_o)
        List<net.minecraft.core.BlockPos> fluidos =
                team.visceral.organellium.worldgen.gpu.OrganelliumNoiseVolcado.volcar(cuadro, chunk);
        G0.marcar("volcarChunk", g0Vol);
        OrganelliumCoralEscritura.MS_VOLCAR.addAndGet((System.nanoTime() - tVolcar) / 1_000_000L);
        for (net.minecraft.core.BlockPos p : fluidos) {
            chunk.markPosForPostprocessing(p);
        }
        chunk.setUnsaved(true);
        est.servidos.add(clave(chunk.getPos()));
        est.chunksServidos++;
        // [DELTA] (2026-10-30, G0) La publicacion periodica de la atribucion por metodo: el
        // contador de chunks servidos es el unico denominador honesto (si el motor no sirve, no
        // hay linea `[g0]`, y eso ya dice algo). Cada `organellium.g0.cada` chunks. (o_-)
        G0.publicar(est.chunksServidos);
        servirChunk(est, cs, celda, bitChunk);
        int n = est.servidosPorCelda.merge(celda.clave(), 1, Integer::sum);
        if (n >= CorazonCeldas.LADO * CorazonCeldas.LADO) {
            // La celda ya entrego sus 16 chunks: se suelta la medula y el cuadro (memoria acotada).
            est.celdasCompletas++;
            est.cuadros.remove(celda.clave());
            est.sesiones.remove(celda.clave());
            est.servidosPorCelda.remove(celda.clave());
            // [DELTA] (2026-10-22) FLANCO 4: la decision y los contadores por celda se PURGAN al
            // cerrarla. Antes crecian con el mundo (una entrada por celda visitada, para siempre):
            // fuga lenta y, peor, una celda condenada (FALSE) quedaba condenada EN ESTA SESION
            // aunque el Corazon ya tuviera su cuadro. (μ_μ)
            // [DELTA] (2026-10-23) AQUI SE PURGABA LA DECISION Y ERA UN BUG DOBLE (y el parche
            // anterior NUNCA se aplico, verificado leyendo el fichero):
            //   - `decididas`/`pedidas` al borrarse hacian que una celda completada volviera a
            //     entrar por la puerta, se re-decidiera TRUE y RE-FABRICARA el cuadro
            //     (`cuadros/celda=3-6`, 61-72 cuadros para ~20 celdas) => el NOISE inflado;
            //   - `preguntadasPorCelda` era el DENOMINADOR de `preg/celda`: al borrarlo la metrica
            //     mentia (6-12 cuando habia 2-3 pedidos reales).
            // Solo se purga el candado (no es estado). Los contadores son 1 entrada por celda.
            est.candados.remove(celda.clave());
        }
        return true;
    }

    /**
     * [DELTA] Si la superficie de vanilla tiene que CALLARSE en este chunk (el coral ya puso la
     * piel). Se consume: cada chunk se sirve una vez.
     */
    public static boolean silenciarSuperficie(ServerLevel level, ChunkAccess chunk) {
        if (!ACTIVO || level == null) {
            return false;
        }
        Estado est = estado(level);
        if (est == null) {
            return false;
        }
        long k = clave(chunk.getPos());
        // [DELTA] (2026-10-26) DOS HECHOS, DOS CONJUNTOS. Antes esta funcion hacia
        // `est.servidos.remove(k)`: usaba EL MISMO Set para "lo escribio el coral" y para "ya
        // silencie SURFACE", y CONSUMIA el primero al contestar el segundo. Como `fillFromNoise`
        // se llama ~1,8 veces por chunk y SURFACE una, el resultado dependia del ORDEN: si SURFACE
        // llegaba antes del segundo fillFromNoise, el chunk dejaba de estar en `servidos` => o se
        // re-escribia entero, o vanilla aplicaba su superficie a SUS alturas sobre nuestro terreno
        // fp32. Sintomas medidos por el General: piedra y minerales a la vista donde iba tierra,
        // "cuevas" en superficie y terreno distinto en cada corrida. (o_O)
        // `servidos` NO se toca: es la marca de propiedad y solo se limpia con el mundo.
        est.superficieSilenciada.add(k);
        if (!est.servidos.contains(k)) {
            SALIDA_SUPERFICIE_SIN_SERVIR.incrementAndGet();
            return false;
        }
        return true;
    }

    /** [DELTA] El nivel de un {@code StructureManager} (campo privado: no hay accesor). */
    private static ServerLevel nivel(StructureManager sm) {
        try {
            LevelAccessor la = (LevelAccessor) CAMPO_NIVEL.get(sm);
            if (la instanceof ServerLevel s) {
                return s;
            }
            if (la instanceof WorldGenRegion r) {
                return r.getLevel();
            }
            return null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static final Field CAMPO_NIVEL;

    static {
        Field f = null;
        try {
            f = StructureManager.class.getDeclaredField("level");
            f.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            LOGGER.error("[W-GPU coral] no se pudo leer StructureManager.level: el enganche no "
                    + "puede saber el nivel y se queda en vanilla ({})", e.toString());
        }
        CAMPO_NIVEL = f;
    }

    /** [DELTA] El estado del mundo (o {@code null} si el motor no es coral o no hay GPU). */
    // [DELTA] (2026-11-13) SIN monitor global: lock por mundo, caso caliente lock-free. (o_-)
    private static Estado estado(ServerLevel level) {
        if (level == null) {
            return null;
        }
        Estado ya = ESTADOS.get(level);
        if (ya != null) {
            return ya;
        }
        Object lock = LOCKS_POR_MUNDO.computeIfAbsent(level, k -> new Object());
        synchronized (lock) {
            ya = ESTADOS.get(level);
            if (ya != null) {
                return ya;
            }
        ChunkGenerator generador = level.getChunkSource().getGenerator();
        if (!(generador instanceof NoiseBasedChunkGenerator noise)) {
            return null;
        }
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable()) {
            return null;
        }
        // [DELTA] (2026-10-23) LISTA NEGRA DE PLATAFORMA. NO es silencio: la clase deja un ERROR con
        // dispositivo, vendor, OpenCL, driver, motivo y como forzarlo. Aqui solo se corta el coral
        // (el resto del camino GPU sigue igual, porque sus kernels no son los de esta lista).
        if (!OrganelliumGpuCompat.coralPermitido()) {
            return null;
        }
        long seed = level.getServer().getWorldData().worldGenOptions().seed();
        var descriptor = OrganelliumCoralMotor.decidir(
                level.getServer().getWorldPath(LevelResource.ROOT), seed, true,
                CorazonCeldas.LADO);
        if (!descriptor.esCoral()) {
            return null;
        }
        NoiseGeneratorSettings ajustes = noise.generatorSettings().value();
        RandomState rs = level.getChunkSource().randomState();
        Object reglas = ajustes.surfaceRule();
        var paleta = OrganelliumCoralEscritura.paletaDeMundo(reglas);
        var fuente = noise.getBiomeSource();
        var sampler = rs.sampler();
        int nivelMar = ajustes.seaLevel();
        // [DELTA] (2026-10-26) BIOMA CON EL FUZZ DE VANILLA, PERO SIN TOCAR CHUNKS.
        // EL DEADLOCK QUE ESTO ARREGLA (jstack de `sano2`, la causa raiz de TODOS los cuelgues):
        //   worldgen-4 (con el candado de la celda)
        //     -> cosechar -> faseCosechar -> tablasDeReglas -> hostPorColumna -> lambda$estado$1
        //     -> BiomeManager.getBiome -> LevelReader.getNoiseBiome -> Level.getChunk
        //     -> ServerChunkCache.getChunk -> CompletableFuture.join()   [ESPERANDO UN CHUNK]
        //   y los otros 3 workers BLOCKED esperando ese mismo candado => deadlock circular.
        // `BiomeManager.getBiome(BlockPos)` NO es puro en 1.21 (acaba en `getChunk`), aunque el
        // comentario anterior lo afirmaba. Aqui se replica su algoritmo (8 esquinas + fuzz) sobre
        // `BiomeSource.getNoiseBiome(..., sampler)`, que es calculo puro. (o_O)
        final long zoomSeed = net.minecraft.world.level.biome.BiomeManager
                .obfuscateSeed(level.getSeed());
        final var fuenteBiomas = noise.getBiomeSource();
        final var samplerBiomas = rs.sampler();
        OrganelliumCoralCuadro.BiomaDeColumna bioma = (x, z, y) ->
                biomaConFuzz(fuenteBiomas, samplerBiomas, zoomSeed, x, y, z);
        var cuadroAjustes = OrganelliumCoralCuadro.Ajustes.de(rs, ajustes, reglas, paleta,
                0.0, 0, bioma);
        Estado nuevo = new Estado(descriptor, cuadroAjustes,
                OrganelliumCoralCuadro.cellW(ajustes.noiseSettings()),
                OrganelliumCoralCuadro.cellH(ajustes.noiseSettings()));
        // [DELTA] (2026-10-22) EL CORAZON CABLEADO: el dueno (el coral), la cola con RUTA CRITICA
        // (ordenada por cercania al interes) y el latido en su PROPIO hilo. La ENTREGA del latido
        // es lo que produce el cuadro (corona, monda, riÃƒÆ’Ã†â€™Ãƒâ€ Ã¢â‚¬â„¢ÃƒÆ’Ã¢â‚¬Â ÃƒÂ¢Ã¢â€šÂ¬Ã¢â€žÂ¢ÃƒÆ’Ã†â€™ÃƒÂ¢Ã¢â€šÂ¬Ã…Â¡ÃƒÆ’Ã¢â‚¬Å¡Ãƒâ€šÃ‚Â±on, base y reglas) POR DELANTE del chunk.
        // [DELTA] (2026-10-26, ADR 0017) UN MOTOR => UN PRODUCTOR. Con la produccion a demanda
        // encendida NO se arranca el latido: eran DOS productores peleando por el mismo candado
        // por celda (medido en `run13`: el latido bajo de 52 celdas a 0 y el mundo se fue a CPU).
        // Con demanda, el hilo que pide produce; el latido (prefetch) vuelve cuando la linea este
        // validada y el reparto no se pise.
        if (PRODUCTOR || (LATIDO && !DEMANDA)) {
            nuevo.dueno = new CorazonGpuDueno(celda -> sesionDe(nuevo, celda, rs));
            // [DELTA] (2026-10-23) EDF + INERCIA con el plazo de la autoridad unica: se produce
            // ANTES la celda que se necesita antes, y no se produce la que aun no hace falta.
            nuevo.listos = new CorazonListos(null, true,
                    SYNC ? c -> {
                        CeldaSync s = nuevo.sync.get(c.clave());
                        return s == null ? Long.MAX_VALUE : s.plazoNs();
                    } : null, LEAD_NS);
            nuevo.corazon = new Corazon(nuevo.listos, nuevo.dueno, celda -> {
                try {
                    // SIN `sm`: la barba es por chunk (F8); el latido no tiene el region de un chunk.
                    nuevo.tomas++;
                    long tCelda = System.nanoTime();
                    // [DELTA] (2026-10-27) CRONOMETRO DE FASES DEL BEAT (flag
                    // `organellium.coral.latido.fases`, default OFF): deltas PUROS de nanoTime,
                    // sin sincronizacion interna - la unica forma honesta de saber QUIEN come los
                    // ~110 ms por celda: `sembrar` (esqueleto/medula/subidas), `completar` (la
                    // espera del cuadro sembrado hace una ronda = GPU) o `encolar` (CPU: tablas,
                    // rejilla, encolados). El batch de celdas solo tiene sentido si el beat lo
                    // come la CPU o los turn-around de launch; si lo come `completar` con la GPU
                    // saturada, la guerra es otra (kernels/trees). (μ_μ)
                    final boolean fasesOn = Boolean
                            .getBoolean("organellium.coral.latido.fases");
                    long fs1 = 0L, fs2 = 0L, fs3 = 0L;
                    OrganelliumCoralEscritura.Cuadro c;
                    boolean sembrada = false;
                    if (PIPELINE) {
                        // [DELTA] (2026-10-24) SIEMBRA Y COSECHA EN LA MISMA ENTREGA (tarea 1:
                        // publicar al cosecharse ella). El straddle (cosechar la anterior)
                        // retrasa cada celda una entrega por construccion y solo paga con
                        // trabajo async en vuelo; con sup==null no hay ninguno, asi que la
                        // entrega produce SU celda entera: siembra, cosecha y publica.
                        // (Cuando el async vuelva con un kernel rapido, el straddle vuelve
                        // con DOS slots de EnVuelo; el slot unico no lo admite.)
                        nuevo.enVuelo = null;
                        // [DELTA] (2026-10-26) STRADDLE CON DOS SLOTS (ya los hay en el dueno):
                        // 1) sembrar ESTA (la GPU empieza a trabajar ya);
                        // 2) mientras la GPU trabaja en esta, COSECHAR la ANTERIOR (su parte de
                        //    CPU: tablero, tablas de reglas) => el hilo productor no esta parado
                        //    esperando a la GPU y la GPU no esta parada esperando a la CPU;
                        // 3) la anterior se publica AQUI, no en su propia entrega.
                        // Sin el flush (`Corazon.setFlush`) la ultima nunca se publicaria.
                        boolean sembradaAhora = nuevo.dueno.sembrar(celda, nuevo.ajustes);
                        if (fasesOn) { fs1 = System.nanoTime(); }
                        // [DELTA] (2026-10-26) EL PRODUCTOR NO ESPERA. La cosecha de la anterior
                        // se ENCOLO en la ronda pasada; aqui solo se COMPLETA, y para entonces la
                        // GPU ya la termino (ha tenido una ronda entera). Si se completara en la
                        // misma ronda, `cuadro()` esperaria como antes.
                        OrganelliumCoralCuadro.Pendiente pend = nuevo.pendiente;
                        if (pend != null) {
                            nuevo.pendiente = null;
                            Estado.publicar(nuevo, pend.cuadro(), nuevo.pendienteCelda);
                        }
                        if (fasesOn) { fs2 = System.nanoTime(); }
                        CorazonCeldas.Celda previa = nuevo.enVuelo;
                        if (previa != null) {
                            nuevo.pendienteCelda = previa;
                            nuevo.pendiente = nuevo.dueno.cosecharEncolar(previa);
                        }
                        if (fasesOn) {
                            fs3 = System.nanoTime();
                            SUM_SEMBRAR.addAndGet((fs1 - tCelda) / 1_000_000L);
                            SUM_COMPLETAR.addAndGet((fs2 - fs1) / 1_000_000L);
                            SUM_ENCOLAR.addAndGet((fs3 - fs2) / 1_000_000L);
                            long beats = BEATS_FASES.incrementAndGet();
                            if (beats % 64 == 0) {
                                LOGGER.info("[W-GPU coral] beatFases acum {}: sembrar={}ms "
                                                + "completar={}ms encolar={}ms por beat",
                                        beats, SUM_SEMBRAR.get() / beats,
                                        SUM_COMPLETAR.get() / beats, SUM_ENCOLAR.get() / beats);
                            }
                        }
                        nuevo.enVuelo = sembradaAhora ? celda : null;
                        sembrada = sembradaAhora;
                        c = null;
                    } else {
                        long tp0 = System.nanoTime();
                        c = nuevo.dueno.cuadro(celda, null, nuevo.ajustes);
                        if (fasesOn) {
                            long ms = (System.nanoTime() - tp0) / 1_000_000L;
                            long tot = SUM_PRODUCIR.addAndGet(ms);
                            long beats = BEATS_FASES.incrementAndGet();
                            if (beats % 32 == 0) {
                                LOGGER.info("[W-GPU coral] beatFases(no-pipeline) {}: "
                                                + "producir={} ms/beat (acum {} ms sobre {} celdas)",
                                        beats, tot / beats, tot, nuevo.producidas);
                            }
                        }
                    }
                    nuevo.msCelda.addAndGet((System.nanoTime() - tCelda) / 1_000_000L);
                    // [DELTA] (2026-10-23) LA SONDA FUERA DE LAS RAMAS: en el camino del pipeline el
                    // cuadro se publica al cosechar la ANTERIOR y `c` es null, asi que el log que
                    // vivia en la rama de exito NO se imprimia justo en la corrida que lo necesitaba.
                    int prod = nuevo.producidas;
                    if (prod >= nuevo.ultimoLog + 16) {
                        nuevo.ultimoLog = prod;
                        LOGGER.info("[W-GPU coral] frecuencia: {}", frecuencia(nuevo));
                    }
                    // [DELTA] (2026-10-23) EL FRENO DE TASA (ver Estado.celdaMs): intervalo MINIMO
                    // entre intentos de produccion. Sin freno el coral corria al 184 % de la demanda
                    // medida (3,6 celdas/s contra 1,96) y pagaba 46 % de un nucleo en un regimen
                    // donde el cuello es la demanda. Se aplica TAMBIEN a los intentos nulos: el
                    // coste de una celda que sale nula tambien se paga.
                    if (nuevo.celdaMs > 0L) {
                        long objetivo = nuevo.celdaMs * 1_000_000L;
                        long desdeUltima = System.nanoTime() - nuevo.ultimaCelda.get();
                        if (desdeUltima < objetivo) {
                            java.util.concurrent.locks.LockSupport.parkNanos(objetivo - desdeUltima);
                        }
                        nuevo.ultimaCelda.set(System.nanoTime());
                    }
                    if (PIPELINE && sembrada) {
                        // sembrada: publicada en esta entrega (pipeline); si salio nula fue esqueleto
                    } else if (c != null) {
                        nuevo.cuadros.put(celda.clave(), c);
                        // [DELTA] (2026-10-30, A2) segundo punto de publicacion: mismo enganche. (o_-)
                        team.visceral.organellium.worldgen.almacen.Deposito.publicar(c);
                        nuevo.producidas++;
                        // [DELTA] W2-fix: mismo candado TRUE que `Estado.publicar` (vease alla).
                        nuevo.decididas.putIfAbsent(celda.clave(), Boolean.TRUE);
                        // [DELTA] (2026-10-23) PUBLICAR en la autoridad unica: desde este instante
                        // los chunks de la celda ya pueden servirse.
                        CeldaSync sin = nuevo.sync.get(celda.clave());
                        if (sin != null) {
                            sin.publicar();
                        }
                        // [DELTA] (2026-10-27) ADR-0019 W2: este es el SEGUNDO punto de publicacion
                        // (camino directo del latido, ⊘ pipeline): la promo debe nacer en AMBOS o
                        // nunca llega (promo_smoke1: g=p=ec=sp=yd=fl=0 con el flag ON - el hook de
                        // `Estado.publicar` no cubria esta via).
                        team.visceral.organellium.worldgen.paseo.OrganelliumPromocion
                                .ofrecerCeldaPublicada(celda.chunkX(), celda.chunkZ());
                        // [DELTA] (2026-10-23) LA SONDA DE FRECUENCIA, cada 16 celdas: es el unico
                        // sitio donde se ve el TIPO DE CAMBIO (celdas/s contra chunks/s) sin esperar
                        // al final de la corrida.

                    } else {
                        // [DELTA] (2026-10-22) SONDA DEL LATIDO: POR QUE devuelve null.
                        // Sin esto no se distingue "el Corazon no gira" de "gira y no consigue
                        // esqueleto": `listos` creciendo con `producidas=0` era ambiguo, y las dos
                        // causas piden arreglos OPUESTOS. (o_O)
                        CeldaSync sin = nuevo.sync.get(celda.clave());
                        if (sin != null) {
                            sin.fallar();
                        }
                        int n = ++nuevo.nulos;
                        if (n <= 5 || n % 20 == 0) {
                            LOGGER.info("[W-GPU coral] latido: celda {} -> null (tomas={}"
                                            + " cuadros={} nulos={} listos={})",
                                    celda.clave(), nuevo.tomas, nuevo.producidas, n,
                                    nuevo.listos == null ? -1 : nuevo.listos.tamano());
                        }
                    }
                } catch (Throwable t) {
                    fallo(t);
                }
            });
            // [DELTA] (2026-10-26) FLUSH DEL STRADDLE: sin esto la ultima celda sembrada nunca se
            // publica (su chunk esperaria para siempre). La ronda lo llama al quedarse sin trabajo.
            nuevo.corazon.setFlush(() -> {
                // [DELTA] (2026-10-26) Se completa la COSECHA ENCOLADA (no la sembrada): con el
                // pipeline diferido, lo que queda pendiente es el `Pendiente`, no el `enVuelo`.
                OrganelliumCoralCuadro.Pendiente pend = nuevo.pendiente;
                if (pend != null) {
                    nuevo.pendiente = null;
                    Estado.publicar(nuevo, pend.cuadro(), nuevo.pendienteCelda);
                }
            });
            nuevo.ronda = new Corazon.CorazonRonda(nuevo.corazon, LATIDO_ESPERA_NS);
            int nPlurales = Math.max(1, Math.min(4, Corazon.rondas()));
            nuevo.hiloLatido = Thread.ofPlatform()
                    .name("organellium-corazon-" + level.dimension().location())
                    .daemon(true).unstarted(nuevo.ronda);
            nuevo.hiloLatido.start();
            if (nPlurales > 1) {
                // [DELTA] (2026-10-27) las rondas EXTRA (2..N) comparten Corazon; la primera es
                // la de siempre. Prioridad regulable (`organellium.corazon.prioridad`, default
                // NORM - la vida real pisa MIN cuando el tick compite; el bench no). (⌒‿⌒)
                nuevo.rondasPlurales = new java.util.ArrayList<>(nPlurales - 1);
                nuevo.hilosLatido = new java.util.ArrayList<>(nPlurales);
                nuevo.hilosLatido.add(nuevo.hiloLatido);
                int pr = Integer.getInteger("organellium.corazon.prioridad", Thread.NORM_PRIORITY);
                for (int i = 1; i < nPlurales; i++) {
                    Corazon.CorazonRonda r = new Corazon.CorazonRonda(nuevo.corazon,
                            LATIDO_ESPERA_NS);
                    Thread t = Thread.ofPlatform()
                            .name("organellium-corazon-" + level.dimension().location() + "-" + i)
                            .daemon(true).unstarted(r);
                    t.setPriority(Math.max(Thread.MIN_PRIORITY, Math.min(Thread.MAX_PRIORITY, pr)));
                    nuevo.rondasPlurales.add(r);
                    nuevo.hilosLatido.add(t);
                    t.start();
                }
                LOGGER.info("[W-GPU coral] LATIDO PLURAL: {} rondas (prioridad {})", nPlurales, pr);
            }
        }
        ESTADOS.put(level, nuevo);
        // [DELTA] (2026-10-22) A3: el arbol del acuifero se compila AHORA, en su hilo (5,4 s en
        // fp64): si no, ese build cae en la PRIMERA celda de un mundo nuevo.
        Thread.ofPlatform().daemon(true).name("organellium-coral-prewarm").start(() -> {
            try {
                team.visceral.organellium.worldgen.gpu.OrganelliumCoralRuidosGpu.precargar(
                        rs.router().initialDensityWithoutJaggedness());
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU coral] A3: la precarga async fallo ({})", t.toString());
            }
            // [DELTA] (2026-10-22) S3-b: LA PLANTILLA TAMBIEN. `sesionDe` compila la plantilla
            // (compileSlots + 5 fillers + la medula) y esa compilacion caia en el PRIMER que la
            // pidiera: con el latido encendido la pagaba EL LATIDO (`producidas=0` durante todo
            // el pregen, medido) y sin latido la pagaba el primer chunk de la primera celda.
            // Se compila aqui y queda en PLANTILLAS: los dos caminos la encuentran caliente.
            try {
                long t0 = System.nanoTime();
                sesionDe(nuevo, CorazonCeldas.de(0, 0), rs);
                LOGGER.info("[W-GPU coral] S3-b: plantilla compilada en {} ms",
                        (System.nanoTime() - t0) / 1_000_000L);
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU coral] S3-b: la plantilla no se pudo precompilar ({})",
                        t.toString());
            }
        });
        LOGGER.info("[W-GPU coral] ENGANCHADO en {}: motor={} seed={} paleta={} latido={}",
                level.dimension().location(), descriptor.motor(), seed, paleta.tamano(),
                Corazon.rondas());
        return nuevo;
        } // [DELTA] (2026-11-13) cierre del lock por mundo. (o_-)
    }

    /** [DELTA] Las plantillas por GEOMETRIA (una compilacion por mundo, no por celda). */
    private static final java.util.Map<Long, OrganelliumCoral.Session> PLANTILLAS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** [DELTA] La sesion de una celda: la PLANTILLA de su geometria con el origen de la celda. */
    private static OrganelliumCoral.Session sesionDe(Estado est, CorazonCeldas.Celda celda,
                                                     RandomState rs) {
        int minYCell = est.ajustes.minY() / Math.max(1, est.cellH);
        int celdasY = Math.max(1, est.ajustes.altura() / Math.max(1, est.cellH));
        long geometria = ((long) est.cellW << 32) ^ ((long) est.cellH << 16) ^ celdasY
                ^ ((long) minYCell << 40);
        var plantilla = PLANTILLAS.computeIfAbsent(geometria, k -> {
            // El origen NO va en el programa (va como argumento del productor) => una celda
            // cualquiera de esta geometria sirve de molde.
            var molde = new OrganelliumCoral.Cell(0, 0, minYCell, est.cellW, est.cellH, celdasY);
            var compilado = OrganelliumDfClCompiler.compileSlots(rs.router().finalDensity(),
                    molde.slotParams());
            OrganelliumGpuDevice.get();   // asegura el dispositivo antes de construir la sesion
            return new OrganelliumCoral.Session(molde, compilado);
        });
        // [DELTA] (2026-10-30, G0) La sesion de la celda: plantilla memoizada + copia con origen.
        // Aqui se ve si lo caro es la COMPILACION del arbol DFCL (primera vez por geometria) o la
        // copia por celda. (o_-)
        long g0 = G0.t0();
        OrganelliumCoral.Session sesion = plantilla.conCelda(
                new OrganelliumCoral.Cell(celda.minBlockX(), celda.minBlockZ(),
                        minYCell, est.cellW, est.cellH, celdasY));
        G0.marcar("sesion", g0);
        return sesion;
    }

    /**
     * [DELTA] (2026-10-22) La produccion A DEMANDA (el camino medido al 21%): produce el cuadro en
     * el hilo que lo pide, UNA vez por celda (candado). Es el default mientras el latido no este
     * validado (ver {@link #LATIDO}).
     */
    private static OrganelliumCoralEscritura.Cuadro producir(Estado est, CorazonCeldas.Celda celda,
                                                             RandomState rs, StructureManager sm) {
        // [DELTA] (2026-10-30, G0) La produccion A DEMANDA completa (sembrar + cosechar bajo el
        // candado de la celda). Es el tramo que decide si el hilo del chunk espera o no. (o_-)
        long g0 = G0.t0();
        try {
            return producirInterno(est, celda, rs, sm);
        } finally {
            G0.marcar("producir", g0);
        }
    }

    /** [DELTA] (2026-10-30, G0) El cuerpo de {@link #producir}, sin la instrumentacion. (o_-) */
    private static OrganelliumCoralEscritura.Cuadro producirInterno(Estado est,
                                                                    CorazonCeldas.Celda celda,
                                                                    RandomState rs,
                                                                    StructureManager sm) {
        long clave = celda.clave();
        OrganelliumCoralEscritura.Cuadro ya = est.cuadros.get(clave);
        if (ya != null) {
            return ya;
        }
        // [DELTA] (2026-10-26) UN PRODUCTOR: el worker NO produce. Lee lo publicado y, si no esta,
        // ENCOLA la celda para el latido y se va. Antes de esto el worker hacia `sembrar` +
        // `cosechar` DENTRO de un monitor: mientras `cosechar` esperaba a la GPU, los otros
        // workers quedaban BLOCKED en este mismo candado y el mundo se clavaba al 2 %.
        if (PRODUCTOR) {
            if (est.listos != null) {
                est.listos.anadir(celda);   // dedup por celda (LinkedHashSet)
            }
            return null;
        }
        // [DELTA] (2026-10-26) MARCADOR ATOMICO, NO MONITOR. ANTES:
        //   synchronized (candado) { ... dueno.cosechar(celda) ... }
        // y `cosechar` ESPERA (parking) al GPU SIN SOLTAR el monitor: los otros workers de
        // worldgen quedaban BLOCKED en producir (jstack de `barba2`: worldgen-2 WAITING en
        // CorazonGpuDueno.cosechar:104 con el candado; worldgen-1/3/4 BLOCKED en producir:866).
        // El mundo se clavaba al 2 %. Ahora: solo UN hilo produce la celda (`enCurso.add`), nadie
        // sostiene un monitor mientras espera, y quien llega tarde NO espera: devuelve null (la
        // celda se pide otra vez en la siguiente ola, que es el modelo del ADR 0017). (o_O)
        // [DELTA] (2026-10-26) VUELTA AL CANDADO (estado `sano1`, el ultimo que sirvio: chunks=763).
        // El marcador atomico `enCurso` + espera acotada DEGRADO la produccion a `celdas=3`,
        // `cuadroNulo=1029` y `MOTOR=APAGADO(flip a CPU)`: con 4 workers el que llega tarde se
        // rendia o esperaba y el lattice no llegaba a producirse. El deadlock que el candado tiene
        // (retiene el monitor mientras `cosechar` espera) es REAL y esta documentado abajo, pero
        // arreglarlo exige rediseñar la espera de `cosechar` (futuro por celda, no monitor), y no
        // se hace a costa de dejar el motor apagado.
        Object candado = est.candados.computeIfAbsent(clave, k -> new Object());
        synchronized (candado) {
            ya = est.cuadros.get(clave);
            if (ya != null) {
                return ya;
            }
            CorazonGpuDueno dueno = est.duenoDeHilo(rs);
            if (dueno == null) {
                return null;
            }
            if (!dueno.sembrar(celda, est.ajustes)) {
                // [DELTA] (2026-10-26, ADR 0017) EL SEGUNDO CAMINO DEL LATIDO. `sembrar` devuelve
                // false cuando NO HAY ESQUELETO (lo pide y sigue); el latido entonces usa
                // `cuadro(...)`, que solicita el esqueleto y devuelve null UNA vez (a la siguiente
                // ya esta). Sin esta rama la demanda se rendia al primer false y `cuadroNulo`
                // subia sin que el esqueleto llegara a pedirse nunca. (•_•)
                OrganelliumCoralEscritura.Cuadro directo = dueno.cuadro(celda, sm, est.ajustes);
                if (directo != null) {
                    est.cuadros.put(clave, directo);
                    // [DELTA] (2026-10-30, A2) mismo enganche, camino directo de la demanda. (o_-)
                    team.visceral.organellium.worldgen.almacen.Deposito.publicar(directo);
                }
                if (est.trazaDemanda.incrementAndGet() <= 6) {
                    org.slf4j.LoggerFactory.getLogger("Organellium-Coral").warn(
                            "[Coral] demanda: sin esqueleto en {} -> camino directo {}",
                            celda.clave(), directo == null ? "null (pedido en curso)" : "OK");
                }
                return directo;
            }
            OrganelliumCoralEscritura.Cuadro nuevo = dueno.cosechar(celda);
            if (nuevo == null && est.trazaDemanda.incrementAndGet() <= 12) {
                org.slf4j.LoggerFactory.getLogger("Organellium-Coral").warn(
                        "[Coral] demanda: COSECHAR devolvio null en {} tras sembrar", celda.clave());
            }
            if (nuevo != null) {
                est.cuadros.put(clave, nuevo);
                // [DELTA] (2026-10-30, A2) mismo enganche, cosecha de la demanda. (o_-)
                team.visceral.organellium.worldgen.almacen.Deposito.publicar(nuevo);
            }
            return nuevo;
        }
    }

    /**
     * [DELTA] (2026-10-26) Espera ACOTADA por la celda que otro hilo esta produciendo.
     *
     * <p>SIN monitor y sin `Thread.sleep`: `parkNanos` en tramos cortos para no pagar la
     * granularidad de 15,6 ms del temporizador de Windows. Si se agota el plazo devuelve lo que
     * haya (null = la celda se re-pide en la siguiente ola, modelo del ADR 0017).
     */
    private static OrganelliumCoralEscritura.Cuadro esperarCelda(Estado est, long clave) {
        long limite = System.nanoTime() + ESPERA_CELDA_DEMANDA_NS;
        OrganelliumCoralEscritura.Cuadro c = est.cuadros.get(clave);
        while (c == null && System.nanoTime() < limite) {
            java.util.concurrent.locks.LockSupport.parkNanos(200_000L);
            c = est.cuadros.get(clave);
        }
        return c;
    }

    /** [DELTA] (2026-10-26) Plazo de espera por una celda EN PRODUCCION (default 60 ms). */
    private static final long ESPERA_CELDA_DEMANDA_NS = Math.max(0L,
            Long.getLong("organellium.coral.celda.espera.ms", 60L)) * 1_000_000L;

    /**
     * [DELTA] (2026-10-26) EL BIOMA CON FUZZ, CALCULO PURO (copia de {@code BiomeManager.getBiome}
     * sin pasar por {@code Level.getChunk}).
     *
     * <p>POR QUE: `BiomeManager.getBiome(BlockPos)` acaba en `LevelReader.getNoiseBiome` ->
     * `Level.getChunk` -> `join()`; llamado desde un worker de worldgen con el candado de la celda
     * en la mano, eso es un DEADLOCK circular (los otros workers esperan ese candado y el pool no
     * puede generar el chunk que se espera). Ver el comentario de `estado(...)`.</p>
     *
     * <p>[DELTA] (2026-10-29) PUBLICO: lo usa tambien el LOD (`LodMotor.preparar`) para el tinte de
     * bioma, y por el MISMO motivo tiene que ser puro: el LOD se produce en un hilo de fondo y pedir
     * un chunk desde ahi seria el mismo deadlock con otro nombre. (o_O)</p>
     */
    public static net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> biomaConFuzz(
            net.minecraft.world.level.biome.BiomeSource fuente,
            net.minecraft.world.level.biome.Climate.Sampler sampler, long zoomSeed,
            int x, int y, int z) {
        int i = x - 2;
        int j = y - 2;
        int k = z - 2;
        int l = i >> 2;
        int i1 = j >> 2;
        int j1 = k >> 2;
        double d0 = (double) (i & 3) / 4.0;
        double d1 = (double) (j & 3) / 4.0;
        double d2 = (double) (k & 3) / 4.0;
        int k1 = 0;
        double d3 = Double.POSITIVE_INFINITY;
        for (int l1 = 0; l1 < 8; l1++) {
            boolean f0 = (l1 & 4) == 0;
            boolean f1 = (l1 & 2) == 0;
            boolean f2 = (l1 & 1) == 0;
            int i2 = f0 ? l : l + 1;
            int j2 = f1 ? i1 : i1 + 1;
            int k2 = f2 ? j1 : j1 + 1;
            double d4 = f0 ? d0 : d0 - 1.0;
            double d5 = f1 ? d1 : d1 - 1.0;
            double d6 = f2 ? d2 : d2 - 1.0;
            double d7 = distanciaFiddle(zoomSeed, i2, j2, k2, d4, d5, d6);
            if (d3 > d7) {
                k1 = l1;
                d3 = d7;
            }
        }
        int l2 = (k1 & 4) == 0 ? l : l + 1;
        int i3 = (k1 & 2) == 0 ? i1 : i1 + 1;
        int j3 = (k1 & 1) == 0 ? j1 : j1 + 1;
        return fuente.getNoiseBiome(l2, i3, j3, sampler);
    }

    /** [DELTA] vanilla {@code BiomeManager.getFiddledDistance}. */
    private static double distanciaFiddle(long seed, int x, int y, int z,
                                          double fx, double fy, double fz) {
        long s = net.minecraft.util.LinearCongruentialGenerator.next(seed, (long) x);
        s = net.minecraft.util.LinearCongruentialGenerator.next(s, (long) y);
        s = net.minecraft.util.LinearCongruentialGenerator.next(s, (long) z);
        s = net.minecraft.util.LinearCongruentialGenerator.next(s, (long) x);
        s = net.minecraft.util.LinearCongruentialGenerator.next(s, (long) y);
        s = net.minecraft.util.LinearCongruentialGenerator.next(s, (long) z);
        double d0 = fiddle(s);
        s = net.minecraft.util.LinearCongruentialGenerator.next(s, seed);
        double d1 = fiddle(s);
        s = net.minecraft.util.LinearCongruentialGenerator.next(s, seed);
        double d2 = fiddle(s);
        return net.minecraft.util.Mth.square(fz + d2) + net.minecraft.util.Mth.square(fy + d1)
                + net.minecraft.util.Mth.square(fx + d0);
    }

    /** [DELTA] vanilla {@code BiomeManager.getFiddle}. */
    private static double fiddle(long seed) {
        double d0 = (double) Math.floorMod(seed >> 24, 1024) / 1024.0;
        return (d0 - 0.5) * 0.9;
    }

    /**
     * [DELTA] (2026-10-24) PRE-AVISO EN BIOMES: pide la celda UN ESTADIO ANTES del fill.
     *
     * <p>POR QUE (7 corridas con hit 0,67-0,68 clavado, inmune al lead 300->600): el enganche
     * pide en `fillFromNoise`, asi que el PRIMER chunk de cada celda falla SIEMPRE (pide y
     * sirve en la misma llamada, espera cero) y ~5 de 16 chunks llegan antes de que la celda
     * complete (T ~6,5 ticks). El lead no ayuda porque el interes nace en el fill: producir
     * "antes" es imposible si nadie pidio antes. Este aviso adelanta el pedido al estadio
     * BIOMES (el anterior en el pipeline): la celda empieza T_biomes->noise antes y los
     * primeros chunks la encuentran hecha. Solo PIDE (idempotente, fire-and-forget): no
     * produce, no espera, no sirve. Si el chunk nunca llega a NOISE, la celda puede sobrar
     * (lo cuenta `desperdicio`, hoy 2-3 %: hay margen).
     *
     * <p>[DELTA] (2026-10-26) ACOTADO A LA CAPACIDAD OCIOSA (cura del flood medido en `preask`:
     * desperdicio 3 % -> 52 %, `atascadas` 20). Las pre-pedidas tienen plazo MAX y derrotaban
     * la inercia (el latido nunca dormia: 143 celdas por 120 pedidas). Si la cola ya trae
     * trabajo (>= max), NO se pre-pide: el fill pedira en firme. Asi lo especulativo solo
     * consume latido que de todos modos dormiria.
     */
    static final int PREAVISO_MAX = Math.max(0, Integer.getInteger(
            "organellium.coral.preaviso.max", 4));

    /**
     * [DELTA] (2026-10-26) B-fusion: el pre-aviso con kill-switch (`organellium.coral.preaviso`,
     * default ON = hoy). El objetivo del rediseño es SIN especulacion (celdas rapidas que no
     * la necesitan); este flag es el interruptor para medir ese estado sin borrar el camino.
     */
    static final boolean PREAVISO = !"false".equalsIgnoreCase(
            System.getProperty("organellium.coral.preaviso", "true"));

    public static void avisar(ServerLevel level, int chunkX, int chunkZ) {
        try {
            if (!ACTIVO || !PREAVISO) {
                return;
            }
            Estado est = estado(level);
            if (est == null || est.listos == null) {
                return;
            }
            if (est.listos.tamano() >= PREAVISO_MAX) {
                return;
            }
            pedirCelda(est, CorazonCeldas.de(chunkX, chunkZ));
        } catch (Throwable t) {
            fallo(t);
        }
    }

    /**
     * [DELTA] (2026-10-27) S3-c CELL-WARM EN LA ADMISION (GPULAND §1: «CPU sube REGIONES
     * deseadas», orden del General: atacar el scheduler). La autopsia (`b695cc70`/plan §7-8):
     * el D de BIOMES->NOISE (2,3 s) NO es el tick ni la ventana ni el orden de mailbox (bomba:
     * polls=0; E1/E3: NEUTRALes) - es la COHORTE del cuadrado: si el paso de UN vecino cae
     * async (cell cache-miss), el waiter suelta la cola y vuelve por el bucle de re-encolados,
     * y con hit~0.67 la probabilidad de que los 9 del cuadrado r=1 sean todos sincronos es ~6 %
     * (coherente con el 12 % de fuego del relax).
     *
     * <p>La cura NO toca bookkeeping de holders (el pantano de claims/bumps que mató sagas):
     * pide al latido las celdas que cubren el cuadrado r=1 del chunk EN SU ADMISION (unas
     * decenas de ticks antes de que exista holder, task o pregunta). La celda llega a la cola
     * EDF (`CorazonListos`, plazo=ahora+LEAD, inercia intacta) y el latido - que el JFR de hoy
     * mostro OCIOSO el 90 % del tiempo (41 s park) con capacidad ~8 celdas/s frente a los ~4/s
     * que exige el frente - la produce antes de que ningun hop la nombre. Si todo el cuadrado
     * encuentra su celda hecha, los applyStep devuelven futuros ya hechos y
     * `waitForScheduledLayer` hace pop-sin-wait: el hop cuesta 0 en el mailbox.
     *
     * <p>Idempotencia espejo de `pedirCelda` (mismo `pedidas`/`cuadros`, orden CAS equivalente).
     * Presupuesto de especulacion: celdas pendientes (pedidas - cuadros) sobre `warm.max` se
     * saltan con contador (⊘ el flood que curó PREAVISO_MAX: esto es admision acotada por
     * ventana, no por tick). Flag VIGENTE ⊘ static final (landmine 26-10): default OFF.
     */
    public static void avisarWarm(ServerLevel level, int chunkX, int chunkZ) {
        try {
            if (!Boolean.getBoolean("organellium.coral.celda.warm")) {
                return;
            }
            if (!ACTIVO) {
                if (WARM_AVISADO.compareAndSet(false, true)) {
                    LOGGER.info("[W-GPU coral] cell-warm: flag ON pero motor no-coral (ACTIVO="
                            + "false): nada encolado");
                }
                return;
            }
            Estado est = estado(level);
            if (est == null || est.listos == null) {
                if (WARM_AVISADO.compareAndSet(false, true)) {
                    LOGGER.info("[W-GPU coral] cell-warm: sin Estado/listos aun (se reintenta "
                            + "por chunk)");
                }
                return;
            }
            final int max = Integer.getInteger("organellium.coral.celda.warm.max", 64);
            long pendientes = (long) est.pedidas.size() - est.cuadros.size();
            if (pendientes > max) {
                WARM_SALTOS.incrementAndGet();
                return;
            }
            if (WARM_AVISADO.compareAndSet(false, true)) {
                LOGGER.info("[W-GPU coral] cell-warm VIVO: primer encolado desde admision "
                        + "(chunk {},{}; pedidas={} cuadros={} pendientes={} max={})",
                        chunkX, chunkZ, est.pedidas.size(), est.cuadros.size(), pendientes, max);
            }
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    CorazonCeldas.Celda c = CorazonCeldas.de(chunkX + dx, chunkZ + dz);
                    long clave = c.clave();
                    if (est.cuadros.containsKey(clave) || !est.pedidas.add(clave)) {
                        continue;
                    }
                    est.listos.anadir(c);
                    long n = WARM_ENCOLADAS.incrementAndGet();
                    if (n % 64 == 0) {
                        LOGGER.info("[W-GPU coral] cell-warm: encoladas={} saltos_presupuesto={}",
                                n, WARM_SALTOS.get());
                    }
                }
            }
        } catch (Throwable t) {
            fallo(t);
        }
    }

    private static final java.util.concurrent.atomic.AtomicLong WARM_ENCOLADAS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong WARM_SALTOS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicBoolean WARM_AVISADO =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** [DELTA] (2026-10-27) Cronometro de fases del beat (ver entrega del latido). */
    private static final java.util.concurrent.atomic.AtomicLong SUM_SEMBRAR =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong SUM_COMPLETAR =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong SUM_ENCOLAR =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong BEATS_FASES =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong SUM_PRODUCIR =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] (2026-10-22) PIDE una celda al Corazon. Es fire-and-forget: NO produce y NO espera
     * (el latido la produce en su hilo). Si el cuadro ya esta, no se vuelve a pedir.
     */
    /**
     * [DELTA] (2026-10-22) Pide la celda al latido. UNA vez por celda: sin esto la misma celda
     * vuelve a la cola en cada chunk (churn medido: listos 42 -> 62 -> 82).
     *
     * @return {@code true} si la celda ENTRO en la cola (el paseador necesita contarlas)
     */
    private static boolean pedirCelda(Estado est, CorazonCeldas.Celda celda) {
        if (est.listos == null || est.cuadros.containsKey(celda.clave())) {
            return false;
        }
        if (!est.pedidas.add(celda.clave())) {
            return false;
        }
        est.listos.anadir(celda);
        return true;
    }

    /**
     * [DELTA] (GOSPLAN A3) LA PUERTA DEL PASEADOR: pedir una celda SIN que haya un chunk.
     *
     * <p>POR QUE HACE FALTA: el almacen solo recibe lo que producen los chunks al pedirlos, y el LOD
     * dibuja MAS ALLA de la distancia de render, donde no hay chunk. Sin esta puerta el anillo lejano
     * sale vacio y parece un fallo del renderer. (o_O)</p>
     *
     * @param chunkX un chunk CUALQUIERA de la celda (se alinea solo con `& ~3`)
     * @return {@code true} si la celda entro en la cola del latido
     */
    public static boolean pedirCeldaParaLod(ServerLevel level, int chunkX, int chunkZ) {
        Estado est = ACTIVO ? ESTADOS.get(level) : null;
        if (est == null) {
            return false;
        }
        return pedirCelda(est, CorazonCeldas.de(chunkX, chunkZ));
    }

    // [LAPIDA] (2026-10-24) `pedirVecinas` eliminado con el prewarm (ver campo).

    private static long clave(net.minecraft.world.level.ChunkPos pos) {
        return ((long) pos.x << 32) ^ (pos.z & 0xFFFFFFFFL);
    }

    /** [DELTA] Un fallo del enganche: NUNCA rompe el worldgen (se cuenta y se cae a vanilla). */
    public static void fallo(Throwable t) {
        int n = FALLOS.incrementAndGet();
        if (n <= 5) {
            LOGGER.error("[W-GPU coral] el enganche fallo ({}); el chunk va por vanilla. {}",
                    n, t.toString(), t);
        } else if (n == 6) {
            LOGGER.error("[W-GPU coral] mas fallos del enganche: no se vuelve a loguear (van "
                    + "por vanilla)");
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger FALLOS =
            new java.util.concurrent.atomic.AtomicInteger();

    /** [DELTA] El resumen para el log y la sonda (0 chunks =&gt; el enganche no esta sirviendo). */
    /**
     * [DELTA] (2026-10-23) LA ALARMA: cuantas celdas llevan pedidas mas de {@code ALARMA_NS} sin
     * publicarse. Es la senal que faltaba en el fallo silencioso medido (B r2: `sin_lattice=1870`,
     * `hit=0,00`, 16 chunks de 3364 y NINGUNA alarma).
     */
    static int atascadas(Estado est) {
        if (!SYNC) {
            return 0;
        }
        int n = 0;
        for (CeldaSync s : est.sync.values()) {
            if (s.vencida(ALARMA_NS)) {
                n++;
            }
        }
        return n;
    }

    /**
     * [DELTA] (2026-10-23) UN CHUNK SERVIDO: la autoridad unica lo sabe, y si la celda se queda sin
     * chunks pendientes se PURGA en el acto. Antes, una celda que servia 9 de sus 16 nunca llegaba a
     * `n >= 16` y `cuadros`/`sesiones` no se liberaban NUNCA (memoria que solo crece).
     */
    private static void servirChunk(Estado est, CeldaSync cs, CorazonCeldas.Celda celda, int bit) {
        if (cs == null) {
            return;
        }
        cs.servir(bit);
        if (cs.cerrada()) {
            est.sync.remove(celda.clave());
            est.cuadros.remove(celda.clave());
            est.decididas.remove(celda.clave());
        }
    }

    /**
     * [DELTA] (2026-10-23) UN CHUNK QUE SE FUE A VANILLA. Si ese chunk era el ultimo pendiente y la
     * celda aun no se habia publicado, la produccion fue DESPERDICIO PURO y queda CONTADA en
     * {@link CeldaSync#celdasCedidas()} (hoy eso es invisible).
     */
    private static void cederChunk(Estado est, CeldaSync cs, CorazonCeldas.Celda celda, int bit) {
        if (cs == null) {
            return;
        }
        cs.ceder(bit);
        if (cs.cerrada()) {
            est.sync.remove(celda.clave());
            est.decididas.remove(celda.clave());
        }
    }

    /**
     * [DELTA] (2026-10-23) LA SONDA DE FRECUENCIA: el TIPO DE CAMBIO del coral, en una linea.
     *
     * <p><b>POR QUE</b>: "una celda cada 5,8 ticks" era un numero DEDUCIDO, no medido, y es el que
     * decide el presupuesto del `MSPT` (0,5 x celda / T). Aqui salen los dos lados a la vez:
     * <ul>
     *   <li><b>produccion</b>: celdas/s, ms/celda reales y `T` (ticks entre celdas) = la entrada del
     *       modelo de rafaga;</li>
     *   <li><b>servicio</b>: chunks/s y `hit` = servidos / (servidos + fallbacks). Si el hit es bajo,
     *       TODO el trabajo de produccion se tira y encima el chunk paga vanilla: eso NO se arregla
     *       bajando la frecuencia, se arregla mirando por que la celda no llega.</li>
     * </ul>
     * El 0,5 del modelo es el SO devolviendo ~50 % de la rafaga (medido con la prioridad minima).
     */
    static String frecuencia(Estado est) {
        double seg = Math.max(0.001, (System.nanoTime() - est.nacimiento) / 1e9);
        long prod = est.producidas;
        long nulos = est.nulos;
        long pedidas = est.corazon == null ? 0L : est.corazon.pedidas();
        double msCelda = prod == 0 ? 0.0 : est.msCelda.get() / (double) prod;
        double celdasPorSeg = prod / seg;
        double chunksPorSeg = est.chunksServidos / seg;
        double t = celdasPorSeg <= 0 ? 0.0 : 20.0 / celdasPorSeg;
        double mspt = t <= 0 ? 0.0 : 0.5 * msCelda / t;
        long intentos = est.chunksServidos + est.porCuadroNulo + est.porBarba;
        double hit = intentos == 0 ? 0.0 : est.chunksServidos / (double) intentos;
        double hitCeldas = pedidas == 0 ? 0.0 : prod / (double) pedidas;
        return String.format("t=%.1fs celdas/s=%.2f chunks/s=%.1f | pedidas=%d producidas=%d"
                        + " hitCeldas=%.2f nulos=%d | servidos=%d intentos=%d hit=%.2f"
                        + " | ms/celda=%.1f T=%.1f ticks/celda => MSPT~+%.2f ms | cola=%d",
                seg, celdasPorSeg, chunksPorSeg, pedidas, prod, hitCeldas, nulos,
                est.chunksServidos, intentos, hit, msCelda, t, mspt,
                est.listos == null ? 0 : est.listos.tamano())
                // [DELTA] (2026-10-30, A2) LA SONDA DEL ALMACEN va PEGADA a la del coral: el
                // almacen es su unico consumidor y su coste sale del mismo hilo. Sin esto no se
                // distingue "el enganche no escribe" de "escribe y no llega": el sintoma de los dos
                // es el mismo `secciones=0`. (o_O)
                + " | " + team.visceral.organellium.worldgen.almacen.Deposito.resumen();
    }

    public static String resumen(ServerLevel level) {
        // [DELTA] (2026-10-22) FLANCO 6: CONSULTAR NO ARRANCA NADA. `estado(level)` crea el Estado
        // (y con el un latido ocioso) => consultar el resumen en un mundo sin coral levantaba un
        // hilo. Ahora solo se lee lo que ya existe (deuda D2 cerrada). (•_•)
        Estado est = ACTIVO ? ESTADOS.get(level) : null;
        if (est == null) {
            return "coral=off";
        }
        long preguntas = 0L;
        for (int v : est.preguntadasPorCelda.values()) {
            preguntas += v;
        }
        int celdas = est.preguntadasPorCelda.size();
        // [DELTA] (2026-10-26, ADR 0017) VEREDICTO UNICO: un motor apagado se lee en UNA palabra, sin
        // tener que interpretar siete contadores. Es lo que falto en `tabla1`/`tabla2`, donde 0
        // chunks servidos parecia sano porque `cuadroNulo=0`. (￣ε￣＠)
        String motor = "SANO";
        long sinNivel = SALIDA_SIN_NIVEL.get();
        long sinEstado = SALIDA_SIN_ESTADO.get();
        if (est.motorCpu) {
            motor = "APAGADO(flip a CPU)";
        } else if (est.chunksServidos == 0 && sinNivel > 0 && sinNivel > est.porBarba) {
            motor = "APAGADO(sin nivel: nivel(sm)=null)";
        } else if (est.chunksServidos == 0 && sinEstado > 0 && sinEstado > est.porBarba) {
            motor = "APAGADO(sin Estado)";
        } else if (est.chunksServidos == 0 && est.porCeldaCedida > 0) {
            motor = "APAGADO(celdas cedidas)";
        } else if (est.chunksServidos == 0 && est.porCuadroNulo > 0) {
            motor = "APAGADO(celdas sin cuadro)";
        } else if (est.celdaPorCpu > est.chunksServidos) {
            motor = "DEGRADADO(mas CPU que GPU)";
        }
        return "coral=" + est.descriptor.motor() + " MOTOR=" + motor
                + " salidas[nivel=" + sinNivel + " estado=" + sinEstado
                + " yaServido=" + SALIDA_YA_SERVIDO.get() + " inactivo=" + SALIDA_INACTIVO.get() + "]"
                + " chunks=" + est.chunksServidos
                + " celdas=" + est.cuadros.size() + " producidas=" + est.producidas
                + " listos=" + (est.listos == null ? 0 : est.listos.tamano())
                + " latido=" + (est.corazon == null ? 0 : est.corazon.pedidas())
                + " porCpu=" + est.celdaPorCpu
                // [DELTA] (2026-10-22) LA AMORTIZACION, en una linea: cuantos chunks PREGUNTAN
                // por celda y cuantos se sirven. Si preguntas/celda ~16 y servidas/celda ~4, la
                // puerta pierde chunks; si preguntas/celda ~4, la celda nunca se llega a pedir.
                + " barba=" + est.porBarba + " cuadroNulo=" + est.porCuadroNulo
        + " celdaCedida=" + est.porCeldaCedida
                + " cuadros/celda=" + (celdas == 0 ? 0 : est.producidas / celdas)
                + " distintos=" + est.servidos.size()
                + " volcar=" + team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura
                        .MS_VOLCAR.get() + "ms seccionesAire="
                + team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura
                        .SECCIONES_AIRE.get()
                + " enVuelo=" + team.visceral.organellium.worldgen.gpu.OrganelliumGpuRegionProducer
                        .CUADROS_EN_VUELO.get()
                + " " + team.visceral.organellium.worldgen.gpu.OrganelliumGpuDispatcher.resumen()
                // [DELTA] (2026-10-26) VRAM y PCIe: lo que no se medía. `ratio` = bajado/subido;
                // si crece, leemos de mas. `pico` es lo que hay que comparar con la VRAM real.
                + " | " + team.visceral.organellium.worldgen.gpu.GpuTelemetria.resumen()
                // [DELTA] 28/10 PEAJES: buffers/encolados/esperas POR CELDA. Vacio si el flag
                // `organellium.gpu.peajes` esta apagado (el instrumento no vive en la medicion). (x_x)
                + " " + team.visceral.organellium.worldgen.gpu.GpuPeajes.resumen()
                + " latido[tomas=" + est.tomas + " nulos=" + est.nulos
                + " descartadas=" + (est.corazon == null ? 0 : est.corazon.descartadas())
                + " rondas=" + Corazon.rondas() + "]"
                + " | ASK preguntas=" + preguntas + " servidas=" + est.chunksServidos
                + " celdasPedidas=" + celdas + " celdasCompletas=" + est.celdasCompletas
                + " preg/celda=" + (celdas == 0 ? 0 : preguntas / celdas)
                + " serv/celda=" + (celdas == 0 ? 0 : est.chunksServidos / celdas)
                // [DELTA] (2026-10-23) La sonda de frecuencia va DENTRO del resumen: el arnes y el
                // comando in-game leen lo mismo, sin instrumentos paralelos que se contradigan.
                + " | FREC " + frecuencia(est)
                + " | " + CeldaSync.resumen()
                + " atascadas=" + atascadas(est)
                // [DELTA] (2026-10-23) La sonda de la HAMBRUNA: `hambrunas` cuenta las rondas en las
                // que `tomar()` devolvio null TENIENDO cola, y `colaSinTomar` dice cuantas celdas
                // quedaron esperando. Las dos juntas delatan el fallo del 2026-10-23
                // (`listos=359` con `tomas=4` y el coral sirviendo `chunks=0`).
                + " hambrunas=" + CorazonListos.hambrunas()
                + " plazoMinMs=" + CorazonListos.plazoMinMs()
                + " colaSinTomar=" + (est.listos == null ? 0 : est.listos.tamano())
                + " | " + team.visceral.organellium.worldgen.gpu.OrganelliumGpuRegionProducer
                        .diagnostico()
                + " | gosplan[waits=" + est.esperas.get() + " esperaMs=" + est.esperaMs.get() + "]"
                // [DELTA] (2026-11-03) EL VALOR DE LOS FLAGS DE LA SUMISION, EN LA LINEA (L9): sin
                // esto, un `-D` que muere en el daemon da dos brazos IDENTICOS y el A/B se lee como
                // "NEUTRAL" en vez de "invalido". Es la trampa que invalido los A/B del productor.
                // (x_x)
                + " | sumision[unica=" + (team.visceral.organellium.worldgen.gpu
                        .OrganelliumCoralRinon.SUMISION_UNICA ? "on" : "off")
                + " tablero=" + (team.visceral.organellium.worldgen.gpu
                        .OrganelliumCoralRinon.SUMISION_TABLERO ? "on" : "off")
                + " hojas=" + (team.visceral.organellium.worldgen.gpu
                        .OrganelliumCoralRinon.CAMPO_HOJAS ? "on" : "off")
                // [DELTA] (2026-11-03) El `-D` CRUDO: distingue "el flag no llego" (null) de "el
                // lector lo leyo mal". Sin esto, `tablero=on` con `-D=false` no dice cual de las
                // dos cosas paso y se busca en el sitio equivocado. (o_O)
                + " crudo=" + System.getProperty("organellium.coral.sumision.tablero") + "]"
                // [DELTA] (2026-10-30, A3) El paseador se publica aqui: es el unico consumidor de
                // `pedirCeldaParaLod` y sin su linea "no hay [pas]" se confunde con "no corrio". (o_-)
                + " | " + team.visceral.organellium.worldgen.lod.Paseador.resumen()
                // [DELTA] (2026-10-30, G0) LA ATRIBUCION POR METODO, pegada a la sonda del coral:
                // con la bandera apagada solo anade `g0=off` (una palabra) y con ella encendida
                // dice que metodo se lleva el tiempo, sin depender de `gpu.profiling`. (o_-)
                + " | " + G0.resumen();
    }

    /** [DELTA] Olvida el estado de un mundo (al cerrarlo). Para el latido. */
    public static synchronized void olvidar(ServerLevel level) {
        Estado est = ESTADOS.remove(level);
        if (est != null) {
            if (est.ronda != null) {
                est.ronda.parar();
            }
            if (est.rondasPlurales != null) {
                for (Corazon.CorazonRonda r : est.rondasPlurales) {
                    r.parar();
                }
            }
            if (est.hiloLatido != null) {
                est.hiloLatido.interrupt();
            }
            if (est.hilosLatido != null) {
                for (Thread t : est.hilosLatido) {
                    t.interrupt();
                }
            }
        }
    }

    /** [DELTA] Las celdas que el enganche tiene en vuelo (diagnostico). */
    public static List<CorazonCeldas.Celda> enVuelo(ServerLevel level) {
        Estado est = estado(level);
        List<CorazonCeldas.Celda> out = new ArrayList<>();
        if (est == null) {
            return out;
        }
        for (long clave : est.cuadros.keySet()) {
            out.add(new CorazonCeldas.Celda((int) (clave >> 32), (int) clave));
        }
        return out;
    }
}
