// [DELTA] P4 (2026-10-20): EL CACHE VIVO DE LA ILUMINACION (la idea del General, del estilo de la
// KV cache de los LLM).
// Ver docs/plans/luz-diseno-final-2026-10-20.md (sec.10: el mecanismo exacto).
package team.visceral.organellium.render.lighting;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import net.minecraft.client.Minecraft;
import net.vulkanmod.Initializer;

/**
 * EL CACHE DE LA ILUMINACION: el near tier ya horneado, guardado en disco (comprimido) para que las
 * secciones que no cambian se carguen AL INSTANTE en vez de hornearse.
 *
 * <p><b>La idea</b> (del General): "los chunks ya se guardan todos en disco; que guardemos la
 * iluminacion comprimida (quantizada) en cache de lo que lleva rato sin actualizarse. Asi lo que no se
 * mueve (los chunks lejanos) es baratissimo, casi instantaneo de renderizar". Es la KV cache de un
 * LLM: el dato ya calculado se guarda y se reutiliza.
 *
 * <p><b>POR QUE ES VALIDO</b>: el near tier es una funcion PURA de (geometria, emisores) del halo de
 * +/-1 seccion. Si el hash de ese halo no cambio, el valor horneado sigue siendo exacto. Por eso la
 * clave del cache es un HASH DE CONTENIDO, no una marca de tiempo: un cambio hecho por otro jugador
 * (o en otra sesion) invalida solo las secciones afectadas.
 *
 * <p><b>EL FORMATO</b>: un archivo por chunk (<code>&lt;cx&gt;.&lt;cz&gt;.bin</code>):
 * <pre>
 *   cabecera : magic "ORGL" (4) + version (4) + cx (4) + cz (4) + huella de la ley (4)   = 20 B
 *   entradas : 16 x {secY (4) + hash (8) + offset (4) + len (4)}                   = 320 B
 *   datos    : cada seccion, 512 ints (2 KB) con Deflater =&gt; ~600-900 B
 * </pre>
 *
 * <p><b>EL RELLENO</b>: hace falta un readback de la GPU (un stall). Por eso SOLO se hace con la cola
 * de horneado VACIA (el juego quieto) y la escritura al disco va en un hilo aparte.
 */
public final class OrganelliumFieldCache {

    /**
     * Kill-switch del cache (default ON).
     *
     * <p>[DELTA] (2026-11-19, T2-A) **EL FLAG SE LEE CON EL LECTOR CANONICO.** Antes era
     * `System.getProperty`: solo ve las propiedades del sistema, y `organellium.light.cache` NO esta
     * en la lista blanca del `.kts` (que es de otro track) => el brazo "cache apagado" del A/B de G12
     * se habria quedado ENCENDIDO y las dos corridas habrian medido lo mismo, que es exactamente la
     * landmine 143. Con `OrganelliumFlags` el brazo entra por el archivo del motor (`-ExtraCfg`).</p>
     *
     * <p>Y el valor EFECTIVO sale en el log una vez (`[cache] cache=...`): sin el, "el cache no
     * aporta" y "el flag no llego" son la misma foto (landmine 131). (o_-)</p>
     */
    public static final boolean ENABLED =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.light.cache", true);

    private static boolean traceOnce;

    /** El valor efectivo, una vez, con el motivo: es lo que hace legible el brazo de un A/B. (o_-) */
    public static void traceOnce() {
        if (traceOnce) {
            return;
        }
        traceOnce = true;
        net.vulkanmod.Initializer.LOGGER.info("[cache] organellium.light.cache={} (carpeta {})",
                ENABLED ? "ON" : "OFF", FOLDER);
    }

    /** La carpeta del cache, DENTRO de la carpeta del mundo (lo decidio el General). */
    private static final String FOLDER = "organellium-lightcache";

    private static final int MAGIC = 0x4C47424F;      // "ORGL" en little-endian
    // [DELTA] P8 (2026-10-21): la version SUBE a 3. El alfa del atlas ahora es la COBERTURA del
    // near tier (0 = el near tier calla => el far tier habla; 255 = el near tier manda). Los
    // caches de la version 2 tienen el alfa en 0 (era "la visibilidad de cielo, todavia no
    // horneada") => al cargarlos, el far tier creeria que el near tier no cubre NADA => la luz
    // atravesaria los muros en los mundos con cache viejo. Con la version 3 esos archivos se
    // ignoran y se re-hornEAN (el cache es una optimizacion, no una fuente de verdad).
    // [DELTA] (2026-11-14) LA VERSION SUBE A 4: el atlas del campo paso a 1 muestra por bloque (lattice
    // 16, 4096 muestras por seccion en vez de 512). Un tile cacheado de la version 3 tiene OTRO layout
    // y leido con el nuevo sale luz corrida y a cuartos: los archivos viejos se descartan solos.
    //
    // [DELTA] (2026-11-14, tarde) LA VERSION SUBE A 5: LA VERSION ES LA DE LA **LEY**, NO LA DEL
    // FORMATO.
    //
    // MEDIDO: se arreglo el indice del tile del horneado (`ly*8+lx` -> `ly*LATTICE+lx`) y se anadio la
    // penumbra, y NO se subio esta constante. Los tiles cacheados de las sesiones anteriores estaban
    // horneados con la formula rota: el hash de contenido coincidia (el mundo no cambio), el tile se
    // cargaba como VALIDO y la luz de esa seccion salia permutada por altura y con columnas a cero =>
    // **manchas cubicas de luz que no se actualizaban** (reportado por el General con captura).
    // Regla: si cambia CUALQUIER cosa que afecte al VALOR horneado (el layout, el indice, el falloff,
    // la ley de oclusion, el radio de la penumbra, la tabla de transmitancia), esta constante SUBE.
    // El hash de contenido solo protege del mundo, no de nuestra aritmetica. (x_x)
    //
    // [DELTA] (2026-11-16) LA VERSION SUBE A 6, Y ESTA VEZ CON UNA HUELLA AUTOMATICA (ver `huellaLey`).
    //
    // La regla de arriba se volvio a incumplir: desde la version 5, CINCO commits cambiaron la ley del
    // horneado sin subir la constante -- `20ba7801d` (el agua atenua + el splat), `9f8e87721` (la
    // penumbra deja de ser uniforme y EL BLUR NO SE ACUMULA), `b70b40f73` y `d4de4e4a0` (el tope por
    // seccion y el modelo de volumen) y `7244cc88d` (lava contra antorchas). Un tile cacheado con
    // cualquiera de esas leyes viejas se sirve SIN HORNEAR (el hash de contenido coincide: el mundo no
    // cambio) => luz que no se actualiza hasta que esa seccion se rehornea.
    // Para que no dependa de la memoria de nadie, la cabecera lleva ahora la HUELLA del TEXTO de los
    // kernels del horneado: si alguien toca la ley, los ficheros viejos se descartan SOLOS.
    // [DELTA] LUMINA 2.0 P2b-3 (2026-11-19) LA VERSION SUBE A 7: **EL FICHERO ERA DE 16 SECCIONES
    // Y LA CLAVE DEL CHUNK ESTABA MAL.**
    //
    // MEDIDO el 19-11 (dos corridas de G12 sobre el MISMO mundo, `cache_dump.py` sobre los ficheros):
    // 4 ficheros en disco para una caja de 64 columnas de seccion, cada uno con 8-9 entradas de 95
    // bytes (un tile VACIO comprimido) y `rechazadas=1025` con `servidas=0` en el mundo reabierto.
    // Las dos causas, y las dos son de una linea:
    //
    //  (a) `cx = sx >> 4` con `sx` YA EN SECCIONES: 16 secciones se colapsaban en un solo fichero y,
    //      como la tabla es por secY, se PISABAN entre ellas (dos secciones distintas, mismo
    //      (cx,cz,secY)). El fichero "0.0.bin" era en realidad las secciones sx,sz en [0..15].
    //  (b) 16 entradas por secY: un mundo de -64 a 320 tiene 24 secciones (-4..19) y las de fuera de
    //      0..15 no se guardaban (landmine 168). Ahora son 24 y el indice es `sy - minSecY()`.
    //
    // El formato cambia de tamaño (340 -> 500 B de cabecera+tabla) => los ficheros viejos se
    // descartan solos por la version. (x_x)
    /**
     * [DELTA] S5-V11 (2026-11-23) **LA VERSION SUBE A 8: EL CACHE TENIA TILES DEL CODIGO ROTO.**
     *
     * <p>Las entradas en disco se hornearon con los defectos de hoy (el horneado sin esperar al
     * registro de emisores, la guarda de caja descartando secciones, el push con `uint`). El cache
     * las sirve tal cual, asi que sin subir la version un mundo ya visitado sigue viendo tiles
     * VIEJOS aunque el codigo este arreglado: es la landmine 169 con otro traje, y explica el
     * "al reabrir el mundo las luces siguen mal". (x_x)</p>
     *
     * <p>[DELTA] LUMINA PERF (2026-12-03) <b>LA VERSION SUBE A 9: EL ALFA DEL ATLAS CAMBIO DE
     * SIGNIFICADO.</b> En la 8 el alfa era el NIVEL (0..255 escalado); desde el fix de la luz
     * estatica es la COBERTURA (255 = la muestra se horneo). Un tile de la version 8 tiene alfa 0
     * en toda muestra sin luz, o sea que la composicion le daria cobertura 0 y volveria a mandar
     * vanilla (la MALLA, lenta). Sin subir la version, un mundo ya visitado sigue exactamente
     * igual aunque el codigo este bien: es el mismo defecto que la 8. (x_x)</p>
     */
    private static final int VERSION = 9;
    private static final int HEADER_BYTES = 20;
    private static final int ENTRY_BYTES = 20;        // secY(4) + hash(8) + offset(4) + len(4)

    /**
     * [DELTA] P2b-3: cuantas secciones VERTICALES tiene el fichero (24 = el rango de un mundo de
     * -64 a 320). El indice de la tabla es {@code sy - minSecY()}. (o_-)
     */
    static final int ENTRIES_Y = 24;

    /** La primera seccion vertical del mundo (una sola vez por sesion; por defecto -4). (o_-) */
    private static int minSecY = Integer.MIN_VALUE;

    private static int minSecY() {
        if (minSecY != Integer.MIN_VALUE) {
            return minSecY;
        }
        int v = -4;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null) {
                v = mc.level.getMinSection();
            }
        } catch (Throwable t) {
            v = -4;
        }
        minSecY = v;
        return v;
    }

    /** El indice de la tabla vertical, o -1 si la seccion no cabe en el fichero. (o_-) */
    private static int secIndex(int sy) {
        int i = sy - minSecY();
        return (i < 0 || i >= ENTRIES_Y) ? -1 : i;
    }

    /** [DELTA] P2b-3: el mundo cambio => el minimo vertical puede ser otro. (o_-) */
    public static synchronized void olvidarAltura() {
        minSecY = Integer.MIN_VALUE;
    }

    private static final long HASH_SEED = 0x9E3779B97F4A7C15L;
    private static final long HASH_PRIME = 0x100000001B3L;

    // ---- [DELTA] (2026-11-16) LA HUELLA DE LA LEY (automatica) ----

    /**
     * Los kernels cuyo TEXTO decide el valor horneado. Si cambia uno, el cache viejo no vale. El
     * alcance (el falloff) va en `organellium_atlas.glsl` y la transmitancia en
     * `organellium_occlusion.glsl`; el resto es como se combina todo en cada pase. (o_-)
     */
    private static final String[] LEY = {
        "/assets/vulkanmod/shaders/basic/field_bake/field_bake.csh",
        "/assets/vulkanmod/shaders/basic/field_blur/field_blur.csh",
        "/assets/vulkanmod/shaders/basic/field_bounce/field_bounce.csh",
        "/assets/vulkanmod/shaders/include/organellium_atlas.glsl",
        "/assets/vulkanmod/shaders/include/organellium_occlusion.glsl",
    };

    private static int huella = -1;

    /**
     * [DELTA] (2026-11-19, T3-y): tira la huella memorizada. La llama quien cambia en caliente un
     * flag que entra en ella (hoy, {@code /organellium light tinte}); si no, el valor viejo se queda
     * pegado hasta reiniciar y el cache seguiria sirviendose con la ley anterior. (o_-)
     */
    public static synchronized void invalidarHuella() {
        huella = -1;
    }
    private static int leidos;

    /** Las rutas de la ley (para el gate: si una se mueve, la huella dejaria de proteger). (o_-) */
    static String[] rutasLey() {
        return LEY.clone();
    }

    /** Cuantos kernels se pudieron LEER de verdad (0 = la huella degradaria a un hash de rutas). */
    static int kernelsLeidos() {
        huellaLey();
        return leidos;
    }

    /**
     * La HUELLA DE LA LEY: el hash (FNV-1a) del texto de {@link #LEY}, mezclado con {@link #VERSION}.
     *
     * <p>Va en el int reservado de la cabecera. Es la respuesta a una regla que ya se incumplio dos
     * veces: "la version es la de la ley, no la del mundo". Con la huella, tocar el horneado invalida
     * los ficheros sin que nadie tenga que acordarse. Si un recurso no se puede leer, se mezcla su
     * ruta (la huella sigue siendo estable, pero ese kernel deja de proteger: lo canta
     * {@link #kernelsLeidos()}). (o_-)</p>
     */
    static int huellaLey() {
        if (huella != -1) {
            return huella;
        }
        // [DELTA] LUMINA 2.0 P3 (2026-11-18): EL MODO DE LA PENUMBRA ENTRA EN LA HUELLA.
        //
        // POR QUE: el cono cambia el VALOR horneado, no solo el codigo. La huella protege del TEXTO de
        // los kernels, asi que un cambio de codigo invalida los ficheros... pero el modo vive en un
        // FLAG (`organellium.light.field.penumbra`), y con el mismo texto se pueden producir dos
        // horneados distintos. Sin esto, un tile escrito con `off` se sirve tal cual al arrancar con
        // `medio`, y como el hash de contenido coincide (el mundo no cambio) el cache lo da por bueno.
        // Es exactamente la regla que ya se incumplio tres veces en esta clase: "la version es la de
        // la LEY, no la del mundo". Aqui la ley incluye sus flags. (x_x)
        // [DELTA] (2026-11-19, T3-y) **EL TINTE DEL CRISTAL ENTRA EN LA HUELLA, Y FALTABA.**
        //
        // MEDIDO el 19-11 con la escena del cristal y `-KeepSaves`: el brazo con el tinte OFF salia
        // AZUL MARINO y el ON salia gris, o sea LO CONTRARIO de lo que predice la fisica. La causa era
        // esta: el brazo OFF servia 413 secciones del CACHE EN DISCO, horneado en la corrida anterior
        // con el tinte encendido. La huella no cambiaba porque los kernels son los mismos; lo que
        // cambia es un FLAG, y el flag cambia el VALOR horneado.
        //
        // Es la MISMA regla que ya se incumplio con la penumbra (arriba): "la version es la de la LEY,
        // no la del mundo". Con mundo nuevo (sin cache) el A/B sale bien: azul +0,0275 -> +0,0412 y
        // luma 0,3060 -> 0,3020. (x_x)
        // [DELTA] S2 (2026-11-20) **Y FALTABA `luz.extendidos` (y `strictOcclusion`): LA CUARTA VEZ.**
        //
        // MEDIDO: tres corridas de la escena `charco-cenital` con `organellium.luz.extendidos` = 8, 16
        // y 32 dieron la MISMA imagen (mapa por bloque identico caracter a caracter). El log decia que
        // la seleccion SI cambiaba (`seleccion: ... -> 8/16/32 huecos`), asi que la unica explicacion
        // era esta clase: `extendidos` cambia la LISTA DE EMISORES que se hornea, o sea el VALOR del
        // tile, pero no estaba en la huella => los tiles del disco (horneados con 8) se servian como
        // buenos en las corridas con 16 y 32. Un knob que se puede apagar sin querer.
        //
        // `strictOcclusion` (`pc.pad`) tenia el mismo defecto y por la misma razon: cambia el veredicto
        // de la marcha, o sea el valor horneado.
        //
        // La regla, otra vez, y ya van cuatro: **la version es la de la LEY, y la ley incluye TODOS sus
        // flags**. Si anades un flag que cambie lo que se hornea, entra aqui en el mismo commit.
        // Puerta: `OrganelliumFieldCacheTest.laHuellaMezclaTodosLosFlagsQueCambianElHorneado`. (x_x)
        int h = (0x811C9DC5 ^ VERSION ^ (OrganelliumField.PENUMBRA_MODO * 0x9E3779B1)
                ^ ((VoxelOccupancy.TINTE ? 1 : 0) * 0x85EBCA6B)
                ^ ((VoxelOccupancy.CRISTAL ? 1 : 0) * 0xC2B2AE35)
                ^ (SectionEmitters.EXTENDIDOS * 0x27D4EB2F)
                ^ ((OrganelliumField.STRICT_OCCLUSION ? 1 : 0) * 0x165667B1));
        int leidosAhora = 0;
        for (String ruta : LEY) {
            int hr = 0x811C9DC5;
            byte[] texto = null;
            try (java.io.InputStream in = OrganelliumFieldCache.class.getResourceAsStream(ruta)) {
                if (in != null) {
                    texto = in.readAllBytes();
                }
            } catch (java.io.IOException e) {
                texto = null;
            }
            if (texto == null) {
                hr = (hr ^ ruta.hashCode()) * 0x01000193;
            } else {
                leidosAhora++;
                for (byte b : texto) {
                    hr = (hr ^ (b & 0xFF)) * 0x01000193;
                }
            }
            h = (h ^ hr) * 0x01000193;
        }
        leidos = leidosAhora;
        huella = h;
        return h;
    }

    private static Path dir;
    private static boolean dirChecked;

    /** Los chunks YA LEIDOS (con sus entradas comprimidas en memoria). */
    private static final Map<Long, Chunk> MEMO = new HashMap<>();

    private static long saved;
    private static long loaded;
    private static long rejected;

    /**
     * [DELTA] S5-A2 (2026-11-22) <b>LAS TRES RAMAS QUE NO CONTABAN NADA.</b>
     *
     * <p>MEDIDO en la escena `visita`: el resumen decia `servidas=0 rechazadas=0 indecidibles=0` y
     * eso se leyo como "no se consulto el cache". Pero `SIN-ENTRADA` (el fichero existe y no tiene
     * esa seccion), `fuera de rango vertical` y `datos corruptos` devolvian null SIN tocar un solo
     * contador: "cero en todo" no era "no se consulto", era "se consulto y fallo por una rama
     * invisible". Un contador por rama, o el diagnostico es una opinion. (x_x)</p>
     */
    private static long sinEntrada;

    /** [DELTA] S5-A2: la seccion cae fuera de las 24 entradas verticales del fichero. (o_-) */
    private static long fueraRango;

    /** [DELTA] S5-A2: la entrada estaba y sus bytes no valian (zlib roto o tile corto). (o_-) */
    private static long corrupto;

    // [DELTA] S5-A2: POR QUE UN HALO ES INDECIDIBLE. Tres causas, tres contadores: si no, "el cache no
    // acierta" otra vez es una sola palabra para tres averias distintas. (x_x)
    /** [DELTA] S5-A2: la seccion pedida no esta en la caja. (o_-) */
    private static long indecPropia;
    /** [DELTA] S5-A2: un vecino del halo sin sello fresco o sin dato (la rejilla va con retraso). (o_-) */
    private static long indecSello;
    /** [DELTA] S5-A2: los emisores de un vecino no estan en su anillo. (o_-) */
    private static long indecEmisor;
    /** [DELTA] P2b-1: los intentos que no se pudieron decidir (el staging no tenia el halo). (o_-) */
    private static long indecidibles;
    /** [DELTA] P2b-1: las secciones que se HORNEARON sin clave (no se guardan: el valor sale con basura). */
    private static long sinClave;
    /** [DELTA] P4-fix (2026-10-20): los errores de escritura (para el log rate-limitado). */
    private static long writeErrors;

    private OrganelliumFieldCache() {
    }

    /** Una entrada: el hash del contenido y los datos comprimidos de la seccion. */
    static final class Entry {
        long hash;
        byte[] packed;
    }

    /** Un chunk: las 16 entradas (por secY local, 0..15). */
    static final class Chunk {
        final Map<Integer, Entry> entries = new HashMap<>();
    }

    // ------------------------------------------------------------------ EL HASH DE CONTENIDO

    /**
     * [DELTA] LUMINA 2.0 P2b-1 (2026-11-19): **"ESTA CLAVE NO SE PUEDE DECIDIR (TODAVIA)".**
     *
     * <p>No es un hash: es un centinela que dice "el staging no tiene el dato de esta seccion (o el de
     * su halo), asi que no se puede afirmar ni que coincide ni que no". El que llama tiene que
     * HORNEAR, no descartar: un "no lo se" no es un "no vale". Y ademas NO se puede guardar: una seccion
     * horneada con el staging a medias produce un valor con basura, y su clave tampoco serviria.
     * (o_-)</p>
     */
    public static final long HASH_INDECIDIBLE = Long.MIN_VALUE;

    /**
     * La contribucion al hash de un vecino del halo que cae FUERA de la caja.
     *
     * <p>Constante a proposito: el horneado no lo lee (lo declara "sin dato"), asi que para la clave
     * vale lo mismo que no exista. Y es lo que hace la clave REPRODUCIBLE entre sesiones: no depende de
     * que secciones haya visitado el jugador antes, solo de lo que el horneado miro. (o_-)</p>
     */
    private static final long HASH_FUERA = 0x5EED5EED5EED5EEDL;

    /**
     * El hash de 64 bits de la seccion: el plegado de (la ocupacion + los emisores) de su HALO.
     *
     * <p>El halo son las secciones que pueden cambiar el valor horneado: el march de oclusion pasa por
     * ellas y los emisores de ellas aportan. Con el radio de vanilla (15) el halo es de +/-1 seccion
     * (3x3x3 = 27).
     *
     * <p><b>[DELTA] LUMINA 2.0 P2b-1 (2026-11-19) LA CLAVE AHORA ES FIEL AL HORNEADO. ANTES MENTIA.</b>
     *
     * <p>MEDIDO (G12, 19-11 con el formato ya arreglado): `servidas=12 horneadas=894 rechazadas=894`.
     * El formato estaba bien y el cache seguia sin servir NADA, y la causa era esta funcion: leia el
     * STAGING, que es un ANILLO indexado por la mascara de la seccion. Si la seccion de la consulta no
     * estaba en la caja -o el anillo todavia tenia la seccion anterior-, `sectionHash` devolvia el hash
     * del contenido de OTRA seccion y el de los ceros, no el del mundo. Al abrir un mundo se piden las
     * claves de las 256 secciones en el frame en que la caja se acaba de anclar: el staging estaba a
     * CERO, asi que la clave de todo era "hash de vacio", ninguna coincidia con la guardada, y las 256
     * se horneaban como si no hubiera cache. No era el disco ni la huella: era preguntarle al anillo
     * por secciones que el anillo no tenia.
     *
     * <p>La regla que lo cierra: <b>la clave tiene que ser funcion de lo que el horneado LEE.</b> Lo
     * que lee es el halo RECORTADO A LA CAJA (fuera de la caja `opacidadRel` devuelve "sin dato" y el
     * barrido de emisores del compute se salta la seccion), asi que:
     * <ul>
     *   <li>vecino FUERA de la caja =&gt; una constante ({@link #HASH_FUERA});</li>
     *   <li>vecino dentro y con su sello =&gt; su hash de contenido;</li>
     *   <li>vecino dentro SIN sello (el anillo tiene a otra seccion) =&gt; {@link #HASH_INDECIDIBLE}:
     *       el horneado tambien leeria basura, asi que ni se sirve ni se guarda.</li>
     * </ul>
     * Es lo que hace que la clave sea la MISMA antes y despues de reabrir el mundo (G12). (x_x)</p>
     */
    public static long hash(int sx, int sy, int sz) {
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE) {
            return HASH_INDECIDIBLE;       // sin caja no hay anillo: no hay nada que comparar
        }
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        long h = HASH_SEED;
        // El alcance (el falloff) tambien cambia el valor: va en el hash.
        h = mix(h, OrganelliumField.range());
        int nb = OrganelliumField.halo();
        for (int dy = -nb; dy <= nb; dy++) {
            for (int dz = -nb; dz <= nb; dz++) {
                for (int dx = -nb; dx <= nb; dx++) {
                    int nsx = sx + dx;
                    int nsy = sy + dy;
                    int nsz = sz + dz;
                    if (!VoxelOccupancyBuffer.enCaja(nsx, nsy, nsz)) {
                        if (dx == 0 && dy == 0 && dz == 0) {
                            indecPropia++;             // [DELTA] S5-A2: contado (x_x)
                            return HASH_INDECIDIBLE;   // la propia seccion fuera de la caja
                        }
                        h = mix(h, HASH_FUERA);
                        continue;
                    }
                    if (!VoxelOccupancyBuffer.selloYdato(nsx, nsy, nsz)) {
                        indecSello++;                  // [DELTA] S5-A2: la rejilla va con retraso (x_x)
                        return HASH_INDECIDIBLE;
                    }
                    long g = VoxelOccupancyBuffer.sectionHash(nsx, nsy, nsz);
                    long e = SectionEmitters.sectionHash(nsx, nsy, nsz);
                    if (g == HASH_INDECIDIBLE) {
                        indecSello++;                  // [DELTA] S5-A2: no deberia (ya se miro) (x_x)
                        return HASH_INDECIDIBLE;
                    }
                    if (e == HASH_INDECIDIBLE) {
                        indecEmisor++;                 // [DELTA] S5-A2: los emisores del vecino, no (x_x)
                        return HASH_INDECIDIBLE;
                    }
                    h = mix(h, g);
                    h = mix(h, e);
                }
            }
        }
        return h;
    }

    private static long mix(long h, long v) {
        return (h ^ v) * HASH_PRIME;
    }

    // ------------------------------------------------------------------ EL DISCO

    /**
     * [DELTA] (2026-11-15) OLVIDA LA CARPETA MEMORIZADA. Bug pre-existente: `dirChecked` se ponia a
     * true UNA vez y la ruta incluye la DIMENSION, asi que al cambiar de mundo/dimension el cache
     * seguia apuntando a la carpeta anterior => los tiles de un mundo se leian en el otro (luz de la
     * dimension equivocada, con los mismos numeros de seccion). Lo llama el enganche de mundo de
     * `LadderEmitters`.
     */
    public static synchronized void olvidarDirectorio() {
        dirChecked = false;
        dir = null;
        // [DELTA] P2b-3: **Y EL MEMO, QUE NO SE OLVIDABA.** `MEMO` guarda los chunk leidos con sus
        // entradas comprimidas. Al cambiar de mundo o de DIMENSION la carpeta cambia pero el MEMO
        // seguia con los del anterior => `save()` escribia en la carpeta nueva la lista de secciones
        // del mundo viejo, y `load()` servia tiles de la otra dimension que la clave no distingue
        // (la clave es geometria + emisores: el Nether puede coincidir). Es el mismo defecto que la
        // landmine 152, un piso mas abajo. (x_x)
        MEMO.clear();
        minSecY = Integer.MIN_VALUE;
    }

    /** La carpeta del cache: DENTRO de la carpeta del mundo (lo decidio el General). */
    public static synchronized Path dir() {        if (dirChecked) {
            return dir;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level == null) {
                // Todavia no hay mundo (el arranque): NO se marca como resuelto, se reintenta en el
                // proximo frame (si no, el cache no funcionaria en toda la sesion).
                return null;
            }
            dirChecked = true;
            // El nombre del mundo: en singleplayer lo da el servidor integrado (el Level del
            // cliente tiene un LevelData de mentira, sin nombre).
            String name = "mundo";
            if (mc.getSingleplayerServer() != null) {
                name = mc.getSingleplayerServer().getWorldData().getLevelName();
            }
            Path base = mc.gameDirectory.toPath().resolve("saves");
            Path world = base.resolve(name);
            if (!Files.isDirectory(world)) {
                // Un servidor dedicado no tiene carpeta local: el cache va al lado del juego, con el
                // nombre del nivel (para que dos servidores no se pisen).
                world = mc.gameDirectory.toPath().resolve("saves-remote").resolve(name);
            }
            String dim = mc.level.dimension().location().toString().replace(":", "_");
            dir = world.resolve(FOLDER).resolve(dim);
            Files.createDirectories(dir);
        } catch (Exception t) {
            Initializer.LOGGER.warn("[OrganelliumFieldCache] no se pudo preparar la carpeta del cache: {}",
                    t.toString());
            dir = null;
        }
        return dir;
    }

    private static Path fileOf(int cx, int cz) {
        Path d = dir();
        return d == null ? null : d.resolve(cx + "." + cz + ".bin");
    }

    private static long chunkKey(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
    }

    // ------------------------------------------------------------------ EL LADO DE LECTURA

    /**
     * La seccion del cache, o <code>null</code> si no hay o si el hash NO coincide.
     *
     * <p>El hash se recalcula con los datos VIVOS (la ocupacion y los emisores de ahora): si alguien
     * toco un bloque (o lo toco otro jugador en otra sesion), el hash cambia y la entrada se descarta
     * => la seccion se hornea normal. Esa es toda la invalidacion.
     */
    public static synchronized int[] load(int sx, int sy, int sz, long hash) {
        if (!ENABLED) {
            return null;
        }
        // [DELTA] P2b-1: "no lo se" NO es "no vale": se cuenta aparte y se hornea (ver `hash`).
        if (hash == HASH_INDECIDIBLE) {
            indecidibles++;
            return null;
        }
        // [DELTA] P2b-3: **`sx` YA ES UNA SECCION.** Aqui habia `sx >> 4`, que metia las 16 secciones
        // de un eje en el mismo fichero y las pisaba entre ellas (medido: 4 ficheros, entradas de 95
        // bytes y `rechazadas` a mansalva). El indice de chunk de una SECCION es la seccion. (x_x)
        int cx = sx;
        int cz = sz;
        int secY = secIndex(sy);
        if (secY < 0) {
            fueraRango++;                  // [DELTA] S5-A2: sin contador, esta rama era invisible (x_x)
            return null;                   // fuera del rango vertical del fichero (24 secciones)
        }
        Chunk chunk = chunkOf(cx, cz);
        if (chunk == null) {
            if (trazaFallos < 5) {
                trazaFallos++;
                net.vulkanmod.Initializer.LOGGER.info("[cache-miss] SIN-FICHERO sec=({},{},{}) chunk=({},{})",
                        sx, sy, sz, cx, cz);
            }
            return null;
        }
        Entry e = chunk.entries.get(secY);
        if (e == null || e.packed == null) {
            sinEntrada++;                  // [DELTA] S5-A2: el fichero esta, la seccion no (o_-)
            if (trazaFallos < 5) {
                trazaFallos++;
                net.vulkanmod.Initializer.LOGGER.info("[cache-miss] SIN-ENTRADA sec=({},{},{}) chunk=({},{})"
                                + " secY={} entradasEnFichero={} pedido=0x{}",
                        sx, sy, sz, cx, cz, secY, chunk.entries.size(),
                        Long.toHexString(hash));
            }
            return null;
        }
        if (e.hash != hash) {
            rejected++;
            if (trazaFallos < 5) {
                trazaFallos++;
                net.vulkanmod.Initializer.LOGGER.info("[cache-miss] OTRO-HASH sec=({},{},{}) secY={}"
                                + " pedido=0x{} guardado=0x{}",
                        sx, sy, sz, secY, Long.toHexString(hash), Long.toHexString(e.hash));
            }
            return null;                   // el mundo cambio: esta seccion ya no vale
        }
        int[] out = new int[OrganelliumField.SAMPLES_PER_SECTION];
        try {
            byte[] raw = decompress(e.packed);
            if (raw == null || raw.length < out.length * 4) {
                // [DELTA] P4-fix: un archivo corrupto (o de otra version) NO puede reventar la subida:
                // se ignora la entrada y la seccion se hornea normal.
                corrupto++;                // [DELTA] S5-A2: contado, o "no acierta" es una opinion (x_x)
                return null;
            }
            ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < out.length; i++) {
                out[i] = bb.getInt(i * 4);
            }
        } catch (RuntimeException ex) {
            corrupto++;                    // [DELTA] S5-A2: idem (x_x)
            return null;
        }
        loaded++;
        return out;
    }

    /** El chunk (leido del archivo la primera vez; despues, en memoria). */
    private static Chunk chunkOf(int cx, int cz) {
        Chunk c = MEMO.get(chunkKey(cx, cz));
        if (c != null) {
            return c;
        }
        c = readChunk(cx, cz);
        if (c == null) {
            c = new Chunk();
        }
        MEMO.put(chunkKey(cx, cz), c);
        return c;
    }

    /**
     * [DELTA] (2026-11-19, T2-A3) **EL INSTRUMENTO QUE FALTABA: POR QUE SE DESCARTA UNA LECTURA.**
     *
     * <p>MEDIDO: el cache servia secciones en la MISMA sesion (`servidas=190`) y no habia NI UN
     * fichero con el magic del cache de luz en todo el worktree (los `.bin` de la carpeta son del
     * cache de la ESCALERA, que reusa el mismo magic). Sin esta traza, "el cache no acierta" se puede
     * atribuir a la huella, al magic, a la version o a que el fichero no existe, y se arreglan
     * distinto. Se trazan las tres primeras lecturas y las dos primeras escrituras, y nada mas.
     * (x_x)</p>
     */
    private static int traceLecturas;
    private static int traceEscrituras;

    /**
     * [DELTA] S4-duodecies (2026-11-22) <b>POR QUE FALLA UNA CONSULTA: las 5 primeras, con los dos
     * numeros.</b>
     *
     * <p>MEDIDO en G12: el brazo frio guarda la caja de la camara (`secY=16: 256` entradas, tiles de
     * 1685 B) y el caliente sigue sirviendo 0, con 172 rechazos y ~970 consultas sin entrada. Sin
     * esta traza, "la clave no coincide" y "esa seccion nunca se guardo" se ven igual en el
     * resumen, y se arreglan en sitios distintos. (x_x)</p>
     */
    private static int trazaFallos;

    private static Chunk readChunk(int cx, int cz) {
        return readChunkFrom(fileOf(cx, cz));
    }

    /** La lectura de un fichero ya resuelto (lo usa la puerta del formato, sin mundo). (o_-) */
    static Chunk readChunkFrom(Path f) {
        boolean traza = traceLecturas < 3;
        if (traza) {
            traceLecturas++;
            net.vulkanmod.Initializer.LOGGER.info("[cache-trace] lee {} existe={} tam={}", f,
                    f != null && Files.isRegularFile(f),
                    (f != null && Files.isRegularFile(f)) ? f.toFile().length() : -1);
        }
        if (f == null || !Files.isRegularFile(f)) {
            return null;
        }
        Chunk c = new Chunk();
        try (RandomAccessFile raf = new RandomAccessFile(f.toFile(), "r")) {
            long len = raf.length();
            if (len < HEADER_BYTES + ENTRIES_Y * ENTRY_BYTES) {
                return null;
            }
            byte[] head = new byte[HEADER_BYTES];
            raf.readFully(head);
            ByteBuffer hb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
            if (hb.getInt(0) != MAGIC || hb.getInt(4) != VERSION || hb.getInt(16) != huellaLey()) {
                if (traza) {
                    net.vulkanmod.Initializer.LOGGER.info(
                            "[cache-trace] DESCARTA {} magic={} version={} huella={} (esperado magic={} "
                                    + "version={} huella={})",
                            f.getFileName(), Integer.toHexString(hb.getInt(0)),
                            hb.getInt(4), Integer.toHexString(hb.getInt(16)),
                            Integer.toHexString(MAGIC), VERSION, Integer.toHexString(huellaLey()));
                }
                return null;                   // version vieja, otra ley o archivo raro: se ignora
            }
            for (int i = 0; i < ENTRIES_Y; i++) {
                // [DELTA] (2026-11-19, T2-A5) **LA POSICION DEL LECTOR.** El `seek` a los datos de una
                // entrada movia el puntero, y la SIGUIENTE entrada se leia desde donde acabaron los
                // datos => EOF y `catch (IOException) => null`. Solo funcionaba si la unica entrada con
                // datos era la ultima. MEDIDO con la puerta del formato: cabecera correcta en disco y
                // `readChunkFrom` devolvia null. Cada entrada se lee en su OFFSET ABSOLUTO. (x_x)
                raf.seek(HEADER_BYTES + (long) i * ENTRY_BYTES);
                byte[] eb = new byte[ENTRY_BYTES];
                raf.readFully(eb);
                ByteBuffer bb = ByteBuffer.wrap(eb).order(ByteOrder.LITTLE_ENDIAN);
                int secY = bb.getInt(0);
                long hash = bb.getLong(4);
                long off = bb.getInt(12) & 0xFFFFFFFFL;
                int dataLen = bb.getInt(16);
                if (dataLen <= 0 || off + dataLen > len) {
                    continue;
                }
                byte[] data = new byte[dataLen];
                raf.seek(off);
                raf.readFully(data);
                Entry e = new Entry();
                e.hash = hash;
                e.packed = data;
                c.entries.put(secY, e);
            }
        } catch (IOException e) {
            return null;
        }
        return c;
    }

    // ------------------------------------------------------------------ EL LADO DE ESCRITURA

    /**
     * Guarda una seccion en el archivo de su chunk.
     *
     * <p>Se llama DESPUES del readback (o sea, con el dato ya en la CPU). La escritura al disco va en
     * un hilo aparte (el que llama decide): el render no puede bloquear por un archivo.
     */
    public static void save(int sx, int sy, int sz, long hash, int[] samples) {
        if (!ENABLED || samples == null) {
            return;
        }
        if (hash == HASH_INDECIDIBLE) {
            // [DELTA] P2b-1: una seccion horneada sin clave fiable NO se guarda. Guardarla con un hash
            // de basura no rompe nada hoy, pero ocupa una entrada que nunca acertara y hace que el
            // `hit` mienta al reves (mas "guardadas" no es mejor). (o_-)
            synchronized (OrganelliumFieldCache.class) {
                sinClave++;
            }
            return;
        }
        // [DELTA] P2b-3: **`sx` YA ES UNA SECCION** (ver `load`): el chunk de una seccion es ella misma.
        int cx = sx;
        int cz = sz;
        int secY = secIndex(sy);
        if (secY < 0) {
            return;                        // fuera del rango vertical del fichero (24 secciones)
        }
        Path f = fileOf(cx, cz);
        if (f == null) {
            return;
        }
        byte[] raw = new byte[samples.length * 4];
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < samples.length; i++) {
            bb.putInt(i * 4, samples[i]);
        }
        byte[] bytes;
        int packedLen;
        // [DELTA] P2b-2: EL LOCK SOLO CUBRE LA MEMORIA (el MEMO y los contadores). El `Files.write`
        // va fuera: el hilo de RENDER llama a `load()` (que es synchronized) desde el horneado y no
        // puede quedarse esperando a un disco. (o_-)
        synchronized (OrganelliumFieldCache.class) {
            Chunk c = chunkOf(cx, cz);
            Entry e = new Entry();
            e.hash = hash;
            e.packed = compress(raw);
            c.entries.put(secY, e);
            bytes = construirBytes(cx, cz, c);
            packedLen = e.packed.length;
            saved++;
            if (saved <= 2) {
                net.vulkanmod.Initializer.LOGGER.info("[cache-trace] SAVE sec=({},{},{}) secY={} "
                        + "packed={} total={}", sx, sy, sz, secY, packedLen, saved);
            }
        }
        try {
            escribir(f, bytes);
        } catch (Exception t) {
            // [DELTA] P4-fix (2026-10-20): el error se rate-limita. Antes se logueaba en cada
            // intento (y el intento es por frame) => miles de lineas de stack trace por segundo:
            // eso solo ya era lag. Ahora: el primero, y luego uno cada 200.
            synchronized (OrganelliumFieldCache.class) {
                writeErrors++;
                if (writeErrors == 1 || (writeErrors % 200) == 0) {
                    Initializer.LOGGER.warn("[OrganelliumFieldCache] no se pudo guardar la seccion "
                            + "({} veces): {}", writeErrors, t.toString());
                }
            }
        }
    }

    /** Escribe el archivo del chunk: cabecera + 16 entradas + los datos. (o_-) */
    static void writeChunk(Path f, int cx, int cz, Chunk c) throws IOException {
        escribir(f, construirBytes(cx, cz, c));
    }

    /**
     * [DELTA] LUMINA 2.0 P2b-2 (2026-11-19): **LOS BYTES SE ARMAN BAJO EL LOCK; EL DISCO NO.**
     *
     * <p>Antes `save()` era `synchronized` y escribia el fichero DENTRO del lock. El hilo que escribe
     * (`CACHE_WRITER`) bloquea entonces al hilo de RENDER, que es quien llama a `load()` desde el
     * horneado: un `Files.write` de 1 KB cada pocos frames, pero con la cola del render detras. Con
     * P2b-2 el guardado deja de esperar a que el mundo se pare => hay MUCHAS mas escrituras => ese
     * bloqueo pasa de raro a normal. Aqui se separa: el chunk serializado se arma bajo el lock (es
     * memoria) y el `Files.write` va FUERA. La unica escritora es un solo hilo, asi que dos escrituras
     * del mismo fichero no se pisan. (o_-)</p>
     */
    static byte[] construirBytes(int cx, int cz, Chunk c) {
        int dataSize = 0;
        for (Entry e : c.entries.values()) {
            dataSize += e.packed.length;
        }
        ByteBuffer out = ByteBuffer.allocate(HEADER_BYTES + ENTRIES_Y * ENTRY_BYTES + dataSize)
                .order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(0, MAGIC);
        out.putInt(4, VERSION);
        out.putInt(8, cx);
        out.putInt(12, cz);
        // [DELTA] (2026-11-16) el int reservado lleva la HUELLA DE LA LEY (ver `huellaLey`).
        out.putInt(16, huellaLey());
        int pos = HEADER_BYTES;
        int dataOff = HEADER_BYTES + ENTRIES_Y * ENTRY_BYTES;
        for (int i = 0; i < ENTRIES_Y; i++) {
            Entry e = c.entries.get(i);
            if (e == null) {
                out.putInt(pos, i);
                out.putLong(pos + 4, 0L);
                out.putInt(pos + 12, 0);
                out.putInt(pos + 16, 0);
            } else {
                out.putInt(pos, i);
                out.putLong(pos + 4, e.hash);
                out.putInt(pos + 12, dataOff);
                out.putInt(pos + 16, e.packed.length);
                dataOff += e.packed.length;
            }
            pos += ENTRY_BYTES;
        }
        // [DELTA] (2026-11-19, T2-A5) **EL BUG QUE DEJO EL CACHE SIN FICHEROS LEGIBLES: LA POSICION.**
        //
        // `putInt(indice, valor)` es ABSOLUTO: escribe en `indice` y NO mueve `position`. Asi que
        // despues de escribir la cabecera y las 16 entradas por indice, `position` seguia en 0 y este
        // bucle appendaba los datos comprimidos ENCIMA DE LA CABECERA.
        //
        // MEDIDO el 19-11 con la traza: `writeChunk bytes=435 head=d0ed0178` -- el primer int del
        // buffer que se iba a escribir era el `78 01` de un flujo zlib, no `OBGL`. Y en disco, el
        // tamano no cambiaba (3659 -> 3659) porque `Files.write` con opciones explicitas NO trunca.
        // Consecuencia: NINGUNA sesion pudo leer un tile del disco jamas; lo que parecia "el cache
        // acierta" era el MEMO en RAM de la MISMA sesion. Es la landmine 135 otra vez y peor.
        out.position(HEADER_BYTES + ENTRIES_Y * ENTRY_BYTES);
        for (int i = 0; i < ENTRIES_Y; i++) {
            Entry e = c.entries.get(i);
            if (e != null) {
                out.put(e.packed);
            }
        }
        return out.array();
    }

    /** El disco, SIN el lock de la clase (ver `construirBytes`). (o_-) */
    static void escribir(Path f, byte[] bytes) throws IOException {
        // [DELTA] P4-fix (2026-10-20): la carpeta se (re)crea en cada escritura. Si alguien borra la
        // carpeta del cache con el juego corriendo, `dir()` la devuelve cacheada y TODAS las
        // escrituras fallaban con NoSuchFileException (una por frame => el log Filling up).
        Path parent = f.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        // [DELTA] (2026-11-19, T2-A4) **LA RUTA ABSOLUTA Y EL PRIMER INT, ANTES Y DESPUES.**
        // MEDIDO: la traza dice `ESCRIBE 0.0.bin bytes=95` y el fichero del disco mide 3659 bytes y
        // empieza por un flujo zlib (sin la cabecera). Las dos cosas no pueden ser el mismo fichero:
        // o la ruta resuelve a otro sitio, o algo lo reescribe despues. Se imprime la ruta ABSOLUTA y
        // el tamano leido del disco justo despues de escribir. (x_x)
        boolean traza = traceEscrituras <= 4;
        if (traza) {
            net.vulkanmod.Initializer.LOGGER.info("[cache-trace] writeChunk {} abs={} bytes={} "
                            + "head={} existeAntes={}", f.getFileName(),
                    f.toAbsolutePath(), bytes.length,
                    Integer.toHexString(ByteBuffer.wrap(bytes)
                            .order(ByteOrder.LITTLE_ENDIAN).getInt(0)),
                    Files.isRegularFile(f) ? Files.size(f) : -1);
        }
        // [DELTA] T2-A5: TRUNCATE_EXISTING. Sin el, un chunk que encoge deja el rabo del anterior y
        // el fichero sigue midiendo lo que media (medido: 435 bytes escritos sobre 3659, tamano final
        // 3659). (x_x)
        Files.write(f, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
        if (traza) {
            traceEscrituras++;
            net.vulkanmod.Initializer.LOGGER.info("[cache-trace] DESPUES {} enDisco={} bytes",
                    f.getFileName(), Files.size(f));
        }
    }
    // ------------------------------------------------------------------ LA COMPRESION

    private static byte[] compress(byte[] raw) {
        Deflater def = new Deflater(Deflater.BEST_SPEED);
        try {
            def.setInput(raw);
            def.finish();
            ByteBuffer buf = ByteBuffer.allocate(raw.length + 512);
            while (!def.finished()) {
                int n = def.deflate(buf.array(), buf.position(), buf.remaining());
                if (n == 0) {
                    break;
                }
                buf.position(buf.position() + n);
            }
            byte[] out = new byte[buf.position()];
            System.arraycopy(buf.array(), 0, out, 0, out.length);
            return out;
        } finally {
            def.end();
        }
    }

    private static byte[] decompress(byte[] packed) {
        Inflater inf = new Inflater();
        try {
            inf.setInput(packed);
            ByteBuffer out = ByteBuffer.allocate(OrganelliumField.SAMPLES_PER_SECTION * 4 + 1024);
            while (!inf.finished()) {
                int n = inf.inflate(out.array(), out.position(), out.remaining());
                if (n == 0) {
                    break;
                }
                out.position(out.position() + n);
            }
            byte[] res = new byte[out.position()];
            System.arraycopy(out.array(), 0, res, 0, res.length);
            return res;
        } catch (Exception e) {
            return null;
        } finally {
            inf.end();
        }
    }

    /**
     * [DELTA] (2026-11-19, T2-A) **EL HIT, CON SU DENOMINADOR.** `guardadas`/`cargadas` solos no dicen
     * si el cache acierta: hay que compararlos con las secciones que se HORNEARON. El denominador no
     * puede vivir aqui (lo lleva el campo), asi que se pasa. Con `horneadas=0` el hit es 100 % por
     * convencion y se declara `s/d` (sin datos) para no publicar un porcentaje inventado. (o_-)
     */
    /** [DELTA] T2-A: las escrituras y las invalidaciones, para la telemetria periodica. (o_-) */
    public static long savedTotal() {
        return saved;
    }

    /** [DELTA] T2-A: idem, las entradas descartadas por hash (el mundo cambio). (o_-) */
    public static long rejectedTotal() {
        return rejected;
    }

    /** [DELTA] P2b-1: los intentos sin clave decidible (el halo no estaba en el staging). (o_-) */
    public static long indecidiblesTotal() {
        return indecidibles;
    }

    /** [DELTA] S5-A2: los accessors de la telemetria que se LEE. (o_-) */
    public static long sinEntradaTotal() {
        return sinEntrada;
    }

    public static long fueraRangoTotal() {
        return fueraRango;
    }

    public static long corruptoTotal() {
        return corrupto;
    }

    /** [DELTA] S5-A2: el desglose del motivo (para la telemetria que se LEE). (o_-) */
    public static String motivoIndecidible() {
        return "indecPropia=" + indecPropia + " indecSello=" + indecSello
                + " indecEmisor=" + indecEmisor;
    }

    public static String hit(long horneadas) {
        long servidas = loaded;
        long total = servidas + horneadas;
        if (total <= 0) {
            return "s/d";
        }
        return String.format(java.util.Locale.ROOT, "%.1f%% (%d/%d)", 100.0 * servidas / total,
                servidas, total);
    }

    /** La telemetria (el "info" del comando del General). */
    public static String stats() {
        // [DELTA] (2026-11-16) la HUELLA va en el log: si `leidos` baja de 5, la huella dejo de
        // proteger (un kernel se movio) y hay que verlo aqui, no dentro de una sesion rara. (o_-)
        return "cache: " + (ENABLED ? "ON" : "OFF") + " guardadas=" + saved + " cargadas=" + loaded
                + " rechazadas=" + rejected + " sinClave=" + sinClave
                + " indecidibles=" + indecidibles
                // [DELTA] S5-A2: el desglose de "por que no se sirvio". Sin esto, fallar por
                // SIN-ENTRADA y no consultar se ven igual (y se arreglan distinto). (x_x)
                + " sinEntrada=" + sinEntrada + " fueraRango=" + fueraRango
                + " corrupto=" + corrupto + " chunksEnMemoria=" + MEMO.size()
                + " ley=" + Integer.toHexString(huellaLey()) + "/" + kernelsLeidos();
    }
}