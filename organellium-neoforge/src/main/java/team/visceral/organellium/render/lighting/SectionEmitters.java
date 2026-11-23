// [DELTA] C1c (2026-10-19): LOS EMISORES REALES de cada seccion -- la ENTRADA del horneado.
// Ver docs/plans/luz-vigente.md (Batch 1, C1c).
//
// QUE ES: para cada seccion de la caja, la lista de bloques que EMITEN (posicion, nivel y color). Es
// lo que reemplaza al emisor sintetico de C1: el campo pasa de "una antorcha en el centro de una caja"
// a "las antorchas que el jugador realmente puso".
//
// EL COLOR SALE DE EmitterColor (promedio de los pixeles de la textura del bloque), que ya existia para
// el termino por fragmento. Es el MISMO dato usado mejor: ahi era un tinte, aca es la entrada fisica del
// horneado. Y por eso es compatible con mods POR CONSTRUCCION: no hay tabla de colores que mantener.
//
// POR QUE SE EMPAQUETA EN uint Y NO EN BYTES SUELTOS: el shader lo lee como `uint[]` (std430). Dos
// uint por emisor alcanzan:
//   u0 = x | (y << 4) | (z << 8) | (nivel << 12)     (x,y,z en 0..15 => 4 bits cada uno)
//   u1 = r | (g << 8) | (b << 16)                    (los 3 canales del color)
//
// POR QUE HAY TOPE POR SECCION: el bucle del shader tiene que tener un fin COMPILABLE, y una lista sin
// tope obliga a leerla entera. Con 8 alcanza y sobra (una seccion de 16^3 bloques con mas de 8 emisores
// es una granja de lamparas, y ahi lo que importa es que HAY luz, no cual de las 20 la puso).
//
// COSTO: 4096 lecturas de bloque por seccion, repartidas como la grilla (pocos slots por frame). El
// mundo no cambia mas rapido que eso.
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.vulkan.VkCommandBuffer;
import team.visceral.organellium.render.chunk.EmitterColor;

public final class SectionEmitters {

    /**
     * [DELTA] P4-fix (2026-10-20): TOPE POR SECCION = 32 (era 8).
     *
     * <p>POR QUE 8 ERA UN BUG (y no una optimizacion): con el tope en 8, una seccion que ya tenia 8
     * emisores NO ADMITIA mas => una antorcha nueva en esa seccion nunca entraba en la lista => su luz
     * no existia (el reporte del General: "la luz colocada no se ve en absoluto, la de mi mano si" =>
     * la que ya estaba puesta era de las 8 primeras; la nueva, la octava nona, no existia). Lo mismo
     * explicaba la lava "a medias": era el noveno emisor de su seccion.
     *
     * <p>El costo: el bucle del horneado recorre los emisores de las 27 secciones vecinas (la prueba de
     * distancia es barata; el march solo corre para los que estan en alcance) => 32 en vez de 8 sube
     * el trabajo del horneado en las zonas con muchas luces, y 256 secciones x 65 uints = 66 KB de
     * buffer (antes 17 KB). El tope sigue existiendo (el shader tiene que ser finito).
     */
    public static final int MAX_PER_SECTION = 32;

    /**
     * [DELTA] (2026-11-15) LAS CELDAS DE 4^3 DE UNA SECCION (64): el barrido guarda UN emisor por celda
     * (el de mas emision) y de ahi salen los {@link #MAX_PER_SECTION} mejores. Ver el porque en el
     * bucle de `collect`.
     */
    private static final int BUCKETS = 64;
    private static final int[] BUCKET_P0 = new int[BUCKETS];
    private static final int[] BUCKET_P1 = new int[BUCKETS];

    /**
     * [DELTA] (2026-11-16) LOS DOS TIPOS DE EMISOR: PUNTUAL y EXTENDIDO (medio).
     *
     * <p>EL BUG QUE ARREGLA (reportado por el General: "cerca de la lava las antorchas a veces no
     * iluminan", con una captura de DOS antorchas en la misma zona, una encendiendo su suelo y la otra
     * en negro): la lava es un emisor POR BLOQUE con emision 15 (el MAXIMO). Como la seleccion elegia
     * "los 32 de mas emision", en una seccion con >=32 bloques de lava las antorchas (emision 14)
     * quedaban SIEMPRE por debajo y no entraban jamas en la lista. Y como el barrido se rehace cuando
     * la caja se mueve, cual antorcha sobrevivia (si alguna) cambiaba de posicion en posicion: "a veces
     * si, a veces no". Subir el umbral de densidad no lo arreglaba porque el colapso tambien elige "el mas
     * fuerte del octante" = lava.</p>
     *
     * <p>LA LEY: la lava (y el fuego) NO son un enjambre de luces puntuales, son UN MEDIO continuo. Se
     * agrupan aparte: se colapsan a los OCHO octantes de 8^3 que ya usaba el modelo de volumen, y esos
     * octantes NUNCA compiten con los puntuales por los 32 huecos. Los puntuales (antorchas, linternas,
     * glowstone, campanas...) se reparten los huecos que sobran. Asi una antorcha junto a un lago de
     * lava SIEMPRE entra: la lava ocupa a lo sumo 8 huecos y la antorcha es la fuente mas fuerte de su
     * celda puntual.</p>
     *
     * <p>[DELTA] (2026-11-17, noche 10) <b>EL COLAPSO A OCTANTES YA NO SE APLICA A LOS PUNTUALES</b>:
     * ocho puntos en 8 bloques es demasiado grueso (dos antorchas a 2 bloques comparten octante y una
     * desaparecia), y peor: el colapso por CELDA DE 4^3 se hacia en la RECOGIDA, asi que una columna de
     * glowstone entraba como DOS emisores y su luz salia de dos puntos (los "parches" del reporte del
     * General). Ahora los puntuales entran TODOS si caben en 32 y, si no, se reparten por celda de 4^3
     * (un bosque de glow berries). Los EXTENDIDOS siguen colapsandose a octantes SIEMPRE: un lago de
     * lava es un medio continuo.</p>
     */
    private static final int MACRO_CELDAS = 8;
    private static final int[] MACRO_P0 = new int[MACRO_CELDAS];
    private static final int[] MACRO_P1 = new int[MACRO_CELDAS];

    /**
     * [DELTA] LUMINA 2.0 (2026-11-19): **EL PRESUPUESTO DE EXTENDIDOS POR SECCION** (lava/fuego).
     *
     * <p>8 = la forma de siempre (un representante por octante de 8^3 == un tablero de 8 bloques);
     * 16 = el medio se lee como medio (rejilla de 4 bloques); 32 = todas las celdas de 4^3, a costa de
     * dejar sin huecos a los puntuales. El porque y los numeros, en {@link #elegirEmisores}. Se lee de
     * `organellium.luz.extendidos` y el valor EFECTIVO sale en el log (landmine 131). (o_-)</p>
     */
    public static final int EXTENDIDOS = Math.max(MACRO_CELDAS, Math.min(MAX_PER_SECTION,
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getInt("organellium.luz.extendidos", 8)));

    /** Celdas de 4^3 ya representadas por su octante (la segunda pasada de {@link #elegirEmisores}). */
    private static final boolean[] TOMADAS = new boolean[BUCKETS];

    /**
     * [DELTA] (2026-11-16) LOS CUBOS DE LOS EMISORES EXTENDIDOS (lava, fuego): un emisor por celda de
     * 4^3, igual que los puntuales, pero en su PROPIO arreglo para que no se pisen. Se colapsan a los
     * {@link #MACRO_CELDAS} octantes al final.
     */
    private static final int[] MEDIO_P0 = new int[BUCKETS];
    private static final int[] MEDIO_P1 = new int[BUCKETS];

    /** La salida ya ordenada que se empaqueta al staging (pares p0,p1). {@link #MAX_PER_SECTION} tope. */
    private static final int[] OUT_P0 = new int[MAX_PER_SECTION];
    private static final int[] OUT_P1 = new int[MAX_PER_SECTION];

    /** Copia de trabajo de los cubos dentro de {@link #elegirEmisores} (no se mutan los originales). */
    private static final int[] TMP_P0 = new int[BUCKETS];
    private static final int[] TMP_P1 = new int[BUCKETS];

    /** 1 (count) + 2 (u0,u1) x MAX. El shader hardcodea este 17: los dos lados o ninguno. */
    /** [DELTA] P3 (2026-11-18): el bit de `p1` que marca una fuente EXTENDIDA (lava, fuego). */
    public static final int MARCA_EXTENDIDO = 24;

    /**
     * [DELTA] (2026-11-19, T3): cuantos bloques han devuelto un indice de tinte &gt;= 0 desde el
     * arranque. Es el testigo que separa "el bloque no se reconoce" de "el alfa no llega a la GPU".
     * (o_-)
     */
    private static long tinteVistos;

    /** [DELTA] T3-f: un unico vistazo a la seccion del cristal en writeSlot. */
    private static boolean testigoSeccion;

    /** [DELTA] T3-h: el contexto de la ultima writeSlot (para leerlo desde una pisada). */
    public static volatile int ctxSx;
    public static volatile int ctxSy;
    public static volatile int ctxSz;
    public static volatile int ctxRslot;
    public static volatile String ctxBloque = "?";

    /** [DELTA] T3-i: la clase del LevelReader que llega a writeSlot (cliente o servidor). */
    public static volatile String ctxLevel = "?";

    /** [DELTA] T3-h: el contexto en una linea, para el log de la pisada. (o_-) */
    public static String ctx() {
        return "seccion(" + ctxSx + "," + ctxSy + "," + ctxSz + ") rslot=" + ctxRslot
                + " level=" + ctxLevel + " bloque(0,8,0)=" + ctxBloque;
    }

    public static final int UINTS_PER_SECTION = 1 + 2 * MAX_PER_SECTION;

    /**
     * [DELTA] (2026-11-17, noche 10) **LA LISTA CRUDA DE PUNTUALES: SIN COLAPSO EN LA RECOGIDA.**
     *
     * <p>MEDIDO (reporte del General: "cuando hay varias luces en un lugar se bugea terriblemente,
     * salen muchos parches"): la recogida guardaba UN emisor por CELDA DE 4^3, asi que una columna de
     * 8 bloques de glowstone entraba como <b>DOS</b> emisores (uno por celda vertical, medido en la
     * traza: `slot=128 count=2` para una seccion con 6 bloques de glowstone). La luz salia de dos
     * puntos en vez de una superficie => un charco con forma de dos bolas y parches en el terreno.</p>
     *
     * <p>AHORA: la recogida apunta TODOS los puntuales (hasta {@link #MAX_RAW}); el reparto por celda
     * de 4^3 se aplica en la SELECCION y solo si no caben en los 32 huecos. Una torre, una pared o un
     * techo de glowstone entran enteros; un bosque de glow berries se sigue repartiendo. (o_-)</p>
     */
    public static final int MAX_RAW = 256;
    private static final int[] RAW_P0 = new int[MAX_RAW];
    private static final int[] RAW_P1 = new int[MAX_RAW];
    /** Telemetria: puntuales que no cupieron en la lista cruda (se pierden, pero se cuentan). */
    private static long rawOverflow;

    public static final int SECTIONS = VoxelOccupancyBuffer.SLOTS;
    public static final int BYTES = SECTIONS * UINTS_PER_SECTION * Integer.BYTES;

    private static StorageBuffer buffer;

    private static final ByteBuffer STAGING =
            ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final IntBuffer STAGING_I = STAGING.asIntBuffer();

    /** [DELTA] F15 (2026-11-17): la posicion REUTILIZADA del MapColor (4096 lecturas por seccion, sin alocar). */
    private static final BlockPos.MutableBlockPos MAP_POS = new BlockPos.MutableBlockPos();

    /** [DELTA] P6 (2026-10-20): la posicion mutable REUSADA se fue con el barrido rapido (el bloque se
     * lee del `LevelChunkSection`, que ya sabe sus coordenadas locales). */

    private static long collected;
    private static long sectionsWithEmitters;
    private static long missingSections;
    private static boolean traced;

    /** Cursor del refresco incremental + ultimo origen visto (si cambia, el mapeo slot->seccion es viejo). */
    private static int cursor;

    /**
     * [DELTA] (2026-11-17, noche 3) **EL ORDEN DEL BARRIDO: DEL CENTRO DE LA CAJA HACIA FUERA.**
     *
     * <p>EL SINTOMA (reportado): "al iniciar el mundo tarda un rato en obtener el color de las luces
     * cercanas". El barrido era un round-robin sobre los 256 slots EN ORDEN DE INDICE (0,1,2,...), con
     * 4 secciones por frame: la seccion de la antorcha que tienes al lado podia ser la 200 y llegaba
     * en el frame 50 -o sea, un segundo y medio, y dependiendo de donde estuviera el cursor, una
     * LOTERIA-. Con el orden por distancia al centro (el centro de la caja es donde esta el jugador,
     * ver `VoxelOccupancyProbe.anchoredOrigin`), las secciones de alrededor entran en los PRIMEROS
     * frames y, con {@link #BARRIDO_FRIO} en el primer barrido, en UNO. (o_-)</p>
     *
     * <p>El peso por eje: un escalon VERTICAL cuesta como dos horizontales. Lo que ilumina al jugador
     * esta a su altura; las secciones de arriba y abajo suelen ser aire o piedra sin emisores.</p>
     */
    private static final int[] ORDEN = new int[SECTIONS];

    /**
     * [DELTA] (2026-11-17, noche 3) Secciones por frame mientras NO se ha completado un barrido
     * completo. El coste es una lectura de paleta por bloque: 32 secciones = 131.072 lecturas, el
     * mismo pico que ya se paga al moverse la caja (128 secciones), y solo durante el primer barrido.
     */
    private static final int BARRIDO_FRIO =
            Math.max(1, Integer.getInteger("organellium.light.emitters.coldSweep", 32));

    /** Barridos completos desde el arranque: con 0 el presupuesto es {@link #BARRIDO_FRIO}. (o_-) */
    private static int barridos;

    static {
        int cx = VoxelOccupancyBuffer.BOX_X / 2;
        int cy = VoxelOccupancyBuffer.BOX_Y / 2;
        int cz = VoxelOccupancyBuffer.BOX_Z / 2;
        for (int pos = 0; pos < SECTIONS; pos++) {
            ORDEN[pos] = pos;
        }
        // Ordenacion por insercion: 256 elementos, una sola vez al cargar la clase.
        for (int i = 1; i < SECTIONS; i++) {
            int v = ORDEN[i];
            int d = distanciaAlCentro(v, cx, cy, cz);
            int j = i - 1;
            while (j >= 0 && distanciaAlCentro(ORDEN[j], cx, cy, cz) > d) {
                ORDEN[j + 1] = ORDEN[j];
                j--;
            }
            ORDEN[j + 1] = v;
        }
    }

    /** Distancia (ponderada) de un slot de la caja al centro, en secciones. (o_-) */
    private static int distanciaAlCentro(int pos, int cx, int cy, int cz) {
        int x = pos % VoxelOccupancyBuffer.BOX_X;
        int rest = pos / VoxelOccupancyBuffer.BOX_X;
        int z = rest % VoxelOccupancyBuffer.BOX_Z;
        int y = rest / VoxelOccupancyBuffer.BOX_Z;
        int dx = x - cx;
        int dy = y - cy;
        int dz = z - cz;
        return 4 * (dx * dx + dz * dz) + dy * dy;
    }
    /**
     * [DELTA] P6 (2026-10-20): EL SELLO DE CADA SECCION EN SU SLOT DEL ANILLO.
     *
     * <p>QUE ES: para cada slot del anillo, que seccion de MUNDO tiene AHORA los datos. Con el anillo
     * (el "scroll" del atlas), las secciones que SIGUEN dentro de la caja conservan sus datos cuando
     * la caja se mueve (no hay que releerlas: eso es lo que hace el anillo barato) y las que ENTRAN
     * reciben el slot de la que SALE (datos VIEJOS de otra seccion).
     *
     * <p>POR QUE HACE FALTA (el bug que dejo el near tier MUERTO): antes, cuando la caja se movia,
     * el barrido VOLVIA A EMPEZAR POR EL PRINCIPIO (cursor = 0). El barrido son 256 secciones y el
     * presupuesto son 4 por frame: si la caja se mueve cada pocos segundos, el barrido NUNCA
     * terminaba =&gt; los emisores de las secciones nuevas no llegaban NUNCA al compute =&gt; el campo
     * de irradiancia quedaba NEGRO (sin luz de bloques, sin sombras y sin color: exactamente lo que
     * reporto el General). Con el sello, el barrido NO se reinicia: primero refresca las secciones
     * VIEJAS (las que entraron) y despues sigue con el resto.
     */
    private static final long[] slotStamp = new long[SECTIONS];

    /**
     * [DELTA] P10b-2 (2026-11-18): EL SELLO IMPOSIBLE. {@link #sectionStamp} empaqueta 21 bits por eje
     * = 63 bits (0..62), asi que el bit 63 NUNCA se enciende: {@code Long.MIN_VALUE} no lo produce
     * ninguna seccion del mundo. Se usa para invalidar todos los sellos en el cambio de mundo sin
     * tocar el formato del sello (que es el mismo en el shader y en la CPU). (o_-)
     */
    public static final long SELLO_INVALIDO = Long.MIN_VALUE;
    /** Cursor de la busqueda de secciones viejas (recorre las 256 posiciones de la caja). */
    private static int staleCursor;

    /**
     * [DELTA] P6 (2026-10-20): Empaqueta una seccion de mundo en 63 bits (21 por eje).
     *
     * <p>POR QUE SIN SIGNO: los negativos tambien tienen que tener sello propio (con el signo, el
     * bit alto se contaminaria entre ejes y dos secciones distintas podrian dar el mismo sello).
     */
    public static long sectionStamp(int sx, int sy, int sz) {
        return ((long) (sx & 0x1FFFFF) << 42) | ((long) (sy & 0x1FFFFF) << 21) | (sz & 0x1FFFFF);
    }

    /** [DELTA] (2026-11-19, T3-s): 21 bits por eje, con signo. El sello empaqueta con mascara. (o_-) */
    private static int ejeDeSello(long sello, int desplazamiento) {
        int v = (int) ((sello >>> desplazamiento) & 0x1FFFFF);
        return (v ^ 0x100000) - 0x100000;         // extiende el bit 20 (complemento a dos)
    }

    /**
     * [DELTA] (2026-11-19, T3-s) **LA SECCION DE UN SLOT, PREGUNTADA AL SELLO. NO DEDUCIDA.**
     *
     * <p>El slot del anillo es una MASCARA de las coordenadas de mundo
     * ({@code ((sy&3)*8 + (sz&7))*8 + (sx&7)}), asi que de un slot NO se puede reconstruir la seccion:
     * hay infinitas secciones con las mismas mascaras. Hasta hoy `uploadAlbedo` lo intentaba
     * combinando el slot con el origen de la caja, y funcionaba solo cuando la seccion seguia estando
     * en la caja y el origen estaba alineado.</p>
     *
     * <p>Pero el sello SI la sabe: es lo que se escribe en {@code writeSlot} y lo que usa el barrido
     * para no repetir trabajo. Esta funcion es el inverso de {@link #sectionStamp}.</p>
     *
     * @param rslot el slot del anillo
     * @param out   recibe (sx, sy, sz); debe tener 3 huecos
     * @return false si el slot no tiene sello valido (nunca se escribio, o se invalido por cambio de
     *         mundo): en ese caso no hay seccion que subir. (x_x)
     */
    public static boolean seccionDeSlot(int rslot, int[] out) {
        if (rslot < 0 || rslot >= SECTIONS) {
            return false;
        }
        long sello = slotStamp[rslot];
        if (sello == SELLO_INVALIDO) {
            return false;
        }
        out[0] = ejeDeSello(sello, 42);
        out[1] = ejeDeSello(sello, 21);
        out[2] = ejeDeSello(sello, 0);
        return true;
    }

    private static int lastOriginSx = Integer.MIN_VALUE;
    private static int lastOriginSy;
    private static int lastOriginSz;
    private static long uploads;
    private static long emittersTotal;
    private static boolean tracedFirst;
    /** [DELTA] 2026-10-19 (noche): la traza de todos los slots (ver `traceEmittersOnce`). */
    private static boolean tracedAll;
    /** [DELTA] 2026-10-19 (noche): el ultimo resumen impreso (para no inundar el log). */
    private static long ultimoResumen = Long.MIN_VALUE;

    private SectionEmitters() {
    }

    /**
     * Recolecta los emisores de UNA seccion de la caja y los deja en el staging.
     *
     * <p>El orden de recorrido es y -> z -> x para que coincida con el empaquetado de bits de
     * {@link VoxelOccupancy} ({@code idx = (y << 8) | (z << 4) | x}): no hace falta que coincida para
     * que funcione, pero si para poder leer las dos cosas en paralelo cuando algo no cierra.
     *
     * <p>[DELTA] F0 (2026-10-19): {@code sx, sy, sz} son la seccion de MUNDO (el recorrido sigue
     * siendo sobre las secciones de la caja) y el dato se escribe en el slot del ANILLO de esa seccion
     * ({@link VoxelOccupancyBuffer#ringSlot}). Antes se escribia en el slot de la posicion en la caja:
     * al mover la caja, todas las secciones cambiaban de slot y habia que re-hornear las 256.
     */
    public static void writeSlot(LevelReader level, int slot, int sx, int sy, int sz) {
        // [DELTA] (2026-11-19, T3-g) **UNA SECCION FUERA DE LA CAJA NO TIENE SLOT: SU ANILLO ES DE
        // OTRA.** El slot del anillo es `ringSlot = ((sy&3)*8 + (sz&7))*8 + (sx&7)`, un mapeo POR
        // MASCARA: solo es biyectivo DENTRO de la caja actual. `refreshSection` valida la caja
        // (devuelve si esta fuera), pero aqui no habia nada, y `applyPendingBlockChanges` llama a
        // este metodo con la seccion de CUALQUIER cambio de bloque pendiente.
        //
        // MEDIDO el 19-11 (escena del cristal, 4 fotos): la pared de `blue_stained_glass` se leia
        // BIEN (`SECCION DEL CRISTAL: rslot=0 bloque(0,200,0)=blue_stained_glass`), y 18 s despues
        // una escritura NEUTRA borraba su alfa 235 en la MISMA muestra (`s=2048`, bloque 0,200,0)
        // con la pila `applyPendingBlockChanges -> writeSlot -> pon(-1)`. La causa: el banco
        // teletransporta la camara a (6,232,-2), la caja se mueve a (-3,13,-4) y la seccion del
        // cristal (0,12,0) -que ya NO esta en la caja- conserva su mascara => rslot 0 => pisaba
        // la seccion que SI ocupa el slot 0. Resultado: el albedo quedaba a 0 (aire) en toda la
        // pared y el tinte no tenia color que leer. NO era la GPU ni el shader. (x_x)
        //
        // Esto tambien era un bug de LUZ, no solo del color: los emisores de una seccion buena se
        // borraban por un cambio de bloque ocurrido en otra parte del mundo. (o_-)
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE
                || sx < ox || sx >= ox + VoxelOccupancyBuffer.BOX_X
                || sy < VoxelOccupancyBuffer.originSy()
                || sy >= VoxelOccupancyBuffer.originSy() + VoxelOccupancyBuffer.BOX_Y
                || sz < VoxelOccupancyBuffer.originSz()
                || sz >= VoxelOccupancyBuffer.originSz() + VoxelOccupancyBuffer.BOX_Z) {
            return;                       // fuera de la caja: el slot es de otra seccion
        }
        int rslot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
        // [DELTA] (2026-11-19, T3-h) **EL CONTEXTO DE LA ULTIMA ESCRITURA.** Cuando `pon` detecta
        // una pisada hay que saber QUE seccion la produce y QUE bloque ve en la celda testigo, y
        // `pon` no lo sabe. Se guarda aqui (mismo hilo, barato) y se imprime desde alli. (x_x)
        ctxSx = sx;
        ctxSy = sy;
        ctxSz = sz;
        ctxRslot = rslot;
        ctxBloque = "?";
        ctxLevel = level == null ? "null" : level.getClass().getSimpleName();
        int base = rslot * UINTS_PER_SECTION;
        int count = 0;
        // [DELTA] (2026-11-17, noche 10): los PUNTUALES de esta seccion, sin colapsar (ver MAX_RAW).
        int rawCount = 0;
        boolean changed = false;
        if (level != null) {
            // [DELTA] P6 (2026-10-20): EL BARRIDO USA EL CAMINO RAPIDO (el chunk UNA vez por seccion).
            //
            // ANTES: `level.getBlockState(POS)` por bloque => 4096 busquedas de chunk POR SECCION (la
            // busqueda de chunk es la parte cara: un hash + una comprobacion de limites por bloque).
            // Con 4 secciones por frame eso son 16.384 busquedas de chunk por frame => el "lag
            // tremendo" que reporto el General, y (PEOR) el juego a 20 fps => el barrido de 256
            // secciones (64 frames) NUNCA terminaba => los emisores no llegaban nunca al compute =>
            // el near tier entero en negro.
            //
            // AHORA: el chunk se pide UNA vez por seccion y los bloques se leen del `LevelChunkSection`
            // (la paleta) => el mismo trabajo que hace `VoxelOccupancy.build` (que ya era rapido).
            ChunkAccess access = level.getChunk(sx, sz, ChunkStatus.FULL, false);
            LevelChunkSection section = null;
            if (access instanceof LevelChunk chunk) {
                int index = level.getSectionIndexFromSectionY(sy);
                if (index >= 0 && index < chunk.getSectionsCount()) {
                    section = chunk.getSection(index);
                }
            }
            if (section == null) {
                // Sin chunk (no cargado) o sin seccion: no hay emisores. Se escribe una lista VACIA
                // (no se deja la anterior: un bloque fantasma de otra seccion).
                //
                // [DELTA] P6 (2026-10-20): Y SE PONE EN LA COLA DE REINTENTO. El sello se pone igual
                // (si no, el barrido se quedaria atascado reintentando una seccion sin chunk y las
                // demas no se leerian nunca), pero la seccion se vuelve a intentar cuando el chunk
                // llegue: sin esto, una seccion vista antes de que cargara su chunk se quedaba NEGRA
                // hasta que la caja se moviera.
                if (STAGING_I.get(base) != 0) {
                    changed = true;
                }
                STAGING_I.put(base, 0);
                slotStamp[rslot] = sectionStamp(sx, sy, sz);
                // [DELTA] S5-A3: "no hay chunk" NO es "no hay emisores": no se apunta hash, para que
                // la clave del cache diga "no lo se" y la seccion se hornee en vez de servirse con
                // una clave de lista vacia que podria coincidir con la de una seccion de aire. (x_x)
                HASH_SECCION.remove(net.minecraft.core.SectionPos.asLong(sx, sy, sz));
                pushRetry(sx, sy, sz);
                writtenSinceReset++;
                collected++;
                return;
            }
            int bx0 = sx * 16;
            int by0 = sy * 16;
            int bz0 = sz * 16;
            // [DELTA] (2026-11-19, T3-f) EL TESTIGO QUE LOCALIZO LA COLISION: cuando la seccion del
            // cristal se escribe, se deja en el log QUE bloque ve (una vez por sesion). Con la guarda
            // de caja ya no hay pisadas, pero si algun dia vuelve a pasar, aqui esta el punto de vista
            // de `writeSlot`. (o_-)
            if (sx == 0 && sy == 12 && sz == 0 && !testigoSeccion) {
                testigoSeccion = true;
                Initializer.LOGGER.info("[SectionEmitters] SECCION DEL CRISTAL: rslot={} "
                        + "bloque(0,200,0)={} level={}", rslot, section.getBlockState(0, 8, 0),
                        level.getClass().getSimpleName());
            }
            // [DELTA] (2026-11-15) EL TOPE YA NO ES "LOS PRIMEROS 32 EN ORDEN DE BARRIDO".
            //
            // EL BUG (reportado por el General: "en lagos de lava a partir de cierta altura no se
            // iluminan correctamente, y un bloque de luz que pongas tampoco"): los tres bucles cortaban
            // en `count < MAX_PER_SECTION` recorriendo y,z,x => una seccion LLENA de lava (un lago)
            // gastaba el tope en los primeros bloques de la esquina INFERIOR y el resto de la seccion
            // no existia como emisor (escalones duros en la piedra de al lado) y, peor, un glowstone
            // colocado en esa seccion NO entraba en la lista porque ya estaba llena.
            //
            // LA FORMA: se recorre la seccion ENTERA (es el coste normal del barrido: 16.384 lecturas
            // por frame) y se guarda UN emisor por CELDA DE 4^3 (64 celdas), quedandose con el de mas
            // emision. Despues se eligen los MAX_PER_SECTION mejores: el volumen queda repartido en vez
            // de amontonado en un rincon, y un bloque de luz nuevo gana su celda.
            java.util.Arrays.fill(BUCKET_P0, 0);
            java.util.Arrays.fill(MEDIO_P0, 0);
            // [DELTA] (2026-11-16) cuantos bloques emisores HAY, SEPARADOS por tipo: los extendidos
            // (lava/fuego) se colapsan siempre; los puntuales no se colapsan aqui (ver `MAX_RAW`).
            int emitPointTotal = 0;
            int emitMedioTotal = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState state = section.getBlockState(x, y, z);
                        int emission = state.getLightEmission();
                        // [DELTA] F15 (2026-11-17, noche 9): EL ALBEDO DEL BLOQUE, en la MISMA pasada.
                        //
                        // El rebote fino necesita saber que color refleja cada superficie, y eso ya lo
                        // resuelve vanilla para el MAPA: `getMapColor` (piedra gris, hierba verde del
                        // bioma, redstone rojo puro). AQUI y no en otra pasada porque writeSlot ya lee
                        // estos 4096 bloques: una lectura mas no abre una segunda vuelta por la seccion.
                        // El indice de muestra es el del atlas: `lx | (lz << 4) | (ly << 8)`.
                        if (x == 0 && y == 8 && z == 0) {
                            ctxBloque = state.getBlock().toString();
                        }
                        MAP_POS.set(bx0 + x, by0 + y, bz0 + z);
                        // [DELTA] P10b-1 (2026-11-18): el MISMO color, y ademas si TINE. La
                        // condicion es `VoxelOccupancy.tineLaLuz` (cristal transparente con MapColor
                        // propio) y viaja en el ALFA del albedo: 254 = tine, 255 = neutro.
                        net.minecraft.world.level.material.MapColor mapa =
                                state.getMapColor(level, MAP_POS);
                        // [DELTA] (2026-11-19) el INDICE del color de tinte (o -1). El color ya no
                        // se deduce del MapColor del bloque: para el cristal tenido ese MapColor es
                        // NONE y la condicion nunca se cumplia (era el bug de "el tinte no hace
                        // nada"). Sale de `BeaconBeamBlock.getColor()`. (o_-)
                        // [DELTA] (2026-11-19, T3) **EL INDICE, EN UNA VARIABLE Y CON TESTIGO.**
                        //
                        // `tenidos=0` en un mundo CON cristal azul y el flag en ON significa que el
                        // indice no llega a `pon`. Este contador y el primer testigo dicen si el fallo
                        // es la CLASE del bloque (el `instanceof`), el color (`getColor`) o que el
                        // bloque no se este leyendo. Sin esto, "el tinte no se ve" admite cuatro
                        // culpables y ninguno se puede descartar desde el log. (x_x)
                        int tinte = VoxelOccupancy.TINTE ? VoxelOccupancy.indiceDeTinte(state) : -1;
                        if (tinte >= 0 && tinteVistos++ == 0) {
                            Initializer.LOGGER.info("[SectionEmitters] PRIMER TINTE visto: bloque={} "
                                    + "clase={} tinte={}", state.getBlock(),
                                    state.getBlock().getClass().getSimpleName(), tinte);
                        }
                        SectionAlbedo.pon(rslot, x | (z << 4) | (y << 8), mapa.col, tinte);
                        // [DELTA] LUMINA (2026-10-21): LAS REGLAS DE LORE.
                        //
                        // Hay bloques que DEBERIAN iluminar y vanilla no les da luz porque su estado no
                        // cambia (o no tiene "estado encendido"): el polvo de redstone ENCENDIDO, el
                        // cubo de magma ENCENDIDO, el cristal del End y el torchflower. El General los
                        // pidio por lore (2026-10-21).
                        //
                        // EL CHEQUEO BARATO: `isCandidate` son 4 comparaciones de bloque, y el caso
                        // comun es que el bloque no sea ninguno => no se paga ni el `getBlockState` del
                        // bloque de abajo (que SI es caro: sale de la seccion).
                        float[] loreColor = null;
                        if (emission <= 0 && LoreEmitters.isCandidate(state)) {
                            // OJO: a `belowOf` se le pasan las RELATIVAS a la seccion (x, y, z) y las
                            // ABSOLUTAS (bx0+x, ...): `LevelChunkSection.getBlockState` pide las
                            // relativas (con las absolutas reventaba el paletado: crash medido el
                            // 2026-10-21 al encender el redstone).
                            int loreLevel = LoreEmitters.level(state, level,
                                    LoreEmitters.belowOf(section, level, x, y, z,
                                            bx0 + x, by0 + y, bz0 + z));
                            if (loreLevel > 0) {
                                emission = loreLevel;
                                loreColor = LoreEmitters.color(state);
                            }
                        }
                        if (emission <= 0) {
                            continue;
                        }
                        // [DELTA] P7 (2026-10-20): EL COLOR CON TINTE (ver `EmitterColor.of`).
                        //
                        // POR QUE: hay bloques cuyo color NO esta en la textura (lo pone el codigo del
                        // mod o el bioma). El caso que reporto el General: el Hanging Prismarite de
                        // Regions Unexplored (sprite BLANCO, color por posicion) => nuestra luz salia
                        // BLANCA. `BlockColors.getColor` es la misma via que el render de vanilla =>
                        // el color es el que se ve en el mundo, y cambia con la posicion.
                        float[] c = loreColor != null
                                ? loreColor
                                : EmitterColor.of(state, level, bx0 + x, by0 + y, bz0 + z);
                        int r = clamp255(Math.round(c[0] * 255.0f));
                        int g = clamp255(Math.round(c[1] * 255.0f));
                        int b = clamp255(Math.round(c[2] * 255.0f));
                        // [DELTA] LUMINA 2.0 (2026-11-19, T5) **EL COLOR VIAJA PURO: LA ENERGIA SE
                        // DEVUELVE EN LA COMPOSICION, NO AQUI.**
                        //
                        // Aqui vivia `PaseLuz.tonoCompensado255` (2026-11-17, noche 8): dividia el color
                        // por su luminancia para devolverle la energia de vanilla -la antorcha tiene
                        // luma 0,70 y la luz de bloque es casi blanca (0,975), asi que el charco
                        // entregaba el 70 %-. En FLOTANTE eso es un escalar y no toca el tono; en 8
                        // BITS es un recorte por canal: (384,238,46) -> (255,238,46) y la antorcha sale
                        // con el verde al 93 % del rojo => "las antorchas son casi verdosas" (reporte
                        // del General, 19-11). MEDIDO en su cliente: `torch -> rgb=(1.0, 0.619,
                        // 0.1197)` y lo que llegaba al shader era (1.0, 0.93, 0.18).
                        //
                        // Ahora: `tonoSaturado` (la perilla `organellium.luz.croma`, IDENTIDAD en 1,0)
                        // empieza del color de la fuente y solo puede BAJAR los canales no dominantes,
                        // y la energia la reparte `orgPropio` en el shader con un escalar
                        // `k = max(canal)/luma` (1,0 a 2,0). Mismo brillo, sin cambio de matiz. (⌒‿⌒)
                        int[] tn = PaseLuz.tonoSaturado255(r, g, b);
                        r = tn[0];
                        g = tn[1];
                        b = tn[2];
                        int p0 = x | (y << 4) | (z << 8) | (emission << 12);
                        int p1 = r | (g << 8) | (b << 16);
                        // [DELTA] (2026-11-16) LA LAVA NO COMPITE CON LAS ANTORCHAS: los emisores
                        // extendidos (lava/fuego) van a su PROPIO cubo de 4^3 y la seleccion los
                        // colapsa a octantes sin gastar los 32 huecos de los puntuales.
                        // [DELTA] (2026-11-17, noche 10) **Y LOS PUNTUALES YA NO SE COLAPSAN AQUI.**
                        //
                        // Aqui estaba `cubo0[bucket] = p0` (UN emisor por celda de 4^3, el mas fuerte)
                        // para LOS DOS: por eso una columna de 8 glowstone entraba como DOS emisores y
                        // su luz salia de dos puntos (los "parches" del reporte del General, medidos en
                        // la traza: `slot=128 count=2` con 6 bloques de glowstone en la seccion). El
                        // reparto por celda de los puntuales se aplica ahora en `elegirEmisores`, y
                        // solo si no caben en los 32 huecos: una torre o una pared entran enteras.
                        if (esMedio(state)) {
                            emitMedioTotal++;
                            int bucket = (x >> 2) | ((y >> 2) << 2) | ((z >> 2) << 4);
                            if (MEDIO_P0[bucket] == 0 || (MEDIO_P0[bucket] >>> 12) < emission) {
                                MEDIO_P0[bucket] = p0;
                                // [DELTA] LUMINA 2.0 P3 (2026-11-18): LA MARCA DE FUENTE EXTENDIDA,
                                // en el bit 24 de `p1` (los tres canales de color usan 0..23 y NADIE
                                // lee mas alla del 16 con mascara, verificado en los cinco shaders).
                                //
                                // POR QUE: la penumbra de un CONO de un bloque solo es cierta donde
                                // la fuente MIDE al menos un bloque. La lava y el fuego son un medio
                                // continuo (8 octantes de 8^3), asi que su penumbra es de verdad de
                                // bloques. La llama de una antorcha mide ~0,15 bloques: su penumbra es
                                // SUB-BLOQUE y el campo tiene 1 muestra por bloque => inventarla seria
                                // un engaño que se ve borroso, no una mejora. Con esta marca el cono
                                // se aplica donde es fisica y no donde es maquillaje. (o_-)
                                MEDIO_P1[bucket] = p1 | (1 << MARCA_EXTENDIDO);
                            }
                        } else {
                            emitPointTotal++;
                            if (rawCount < MAX_RAW) {
                                RAW_P0[rawCount] = p0;
                                RAW_P1[rawCount] = p1;
                                rawCount++;
                            } else {
                                rawOverflow++;
                            }
                        }
                    }
                }
            }
            // [DELTA] (2026-11-16) LA SELECCION: PRIMERO LOS EXTENDIDOS (colapsados a octantes), DESPUES
            // LOS PUNTUALES con los huecos que sobran.
            //
            // POR QUE EN ESE ORDEN: los extendidos (lava/fuego) se colapsan SIEMPRE a los 8 octantes (un
            // medio es uniforme por definicion), asi que nunca gastan mas de 8 huecos; y como se escriben
            // PRIMERO, los puntuales conservan al menos MAX-8 = 24 huecos. Si una seccion es solo lava
            // (sin puntuales), quedan los 8 octantes que ya daba el modelo de volumen. Si una seccion es
            // solo antorchas, venian y siguen viniendo los 32 mejores por emision (y si no caben, se
            // reparten por celda de 4^3).
            //
            // LO QUE NO ES: no es una integral del volumen. Es "la fuente mas fuerte del octante
            // representa al octante", que para un medio continuo es exactamente lo que se ve.
            count = elegirEmisores(RAW_P0, RAW_P1, rawCount,
                    MEDIO_P0, MEDIO_P1, emitMedioTotal, OUT_P0, OUT_P1);
            for (int k = 0; k < count; k++) {
                int p0 = OUT_P0[k];
                int p1 = OUT_P1[k];
                if (STAGING_I.get(base + 1 + k * 2) != p0
                        || STAGING_I.get(base + 2 + k * 2) != p1) {
                    changed = true;
                }
                STAGING_I.put(base + 1 + k * 2, p0);
                STAGING_I.put(base + 2 + k * 2, p1);
            }
        } else {
            missingSections++;
            // [DELTA] F15 (2026-11-17, noche 9): SIN CHUNK NO HAY ALBEDO, y el del slot anterior NO
            // sirve (es de OTRA seccion): se limpia => el splat lo descarta y no rebota basura.
            SectionAlbedo.limpiar(rslot);
        }
        if (STAGING_I.get(base) != count) {
            changed = true;
        }
        STAGING_I.put(base, count);
        // [DELTA] P6 (2026-10-20): EL SELLO. A partir de aqui, este slot tiene los datos de ESTA
        // seccion de mundo => el barrido ya no lo tiene que refrescar (hasta que la caja se mueva y
        // otra seccion le robe el slot).
        slotStamp[rslot] = sectionStamp(sx, sy, sz);
        // [DELTA] S5-A3: el hash de ESTA seccion, por coordenada (el anillo puede mover el slot) (o_-)
        long kHash = net.minecraft.core.SectionPos.asLong(sx, sy, sz);
        if (HASH_SECCION.size() >= HASH_SECCION_MAX && !HASH_SECCION.containsKey(kHash)) {
            HASH_SECCION.clear();          // se pierde memoria => indecidible => hornea (o_-)
        }
        HASH_SECCION.put(kHash, hashDelSlot(rslot));
        if (changed) {
            OrganelliumField.markDirtyAroundWorld(sx, sy, sz);
        }
        writtenSinceReset++;
        if (count > 0) {
            sectionsWithEmitters++;
            emittersTotal += count;
        }
        collected++;
    }

    /**
     * [DELTA] (2026-11-16) ES UN EMISOR EXTENDIDO (medio) y no un punto suelto.
     *
     * <p>LA REGLA: un medio es lo que aparece EN MASA de forma natural y cuya luz es la de un VOLUMEN,
     * no la de un punado de luces: la LAVA (un fluido) y el FUEGO ({@link BaseFireBlock}). Una antorcha,
     * una linterna, un bloque de glowstone o una fogata son PUNTOS: uno (o pocos) por sitio, y su
     * posicion importa. Por eso los extendidos se colapsan a octantes y los puntuales conservan sus
     * huecos: si la lava gastara los 32 huecos (emision 15, la maxima), las antorchas (14) se quedarian
     * fuera y "junto a la lava no iluminan" (el bug del General, 16-11).</p>
     *
     * <p>EL AGUA NO ENTRA: su emision es 0, asi que nunca llega aqui. Un fluido de un mod que emita luz
     * SI se trata como medio, que es lo correcto: se comporta como un lago.</p>
     */
    static boolean esMedio(BlockState state) {
        if (!state.getFluidState().isEmpty()) {
            return true;                        // lava (y cualquier fluido que emita)
        }
        return state.getBlock() instanceof BaseFireBlock;   // fuego y fuego de almas
    }

    /** La celda de 8^3 (octante) de una celda de 4^3 ({@code x>>2 | y>>2<<2 | z>>2<<4}). */
    static int octanteDe(int celda4) {
        return ((celda4 & 3) >> 1)
                | ((((celda4 >> 2) & 3) >> 1) << 1)
                | ((((celda4 >> 4) & 3) >> 1) << 2);
    }

    /**
     * [DELTA] (2026-11-16) ELEGIR LOS EMISORES DE UNA SECCION: puro y testeable (no toca el staging ni
     * lee el mundo), para poder fijar en un gate que "una antorcha junto a la lava SI entra".
     *
     * <p>Orden: PRIMERO los extendidos ({@code medioP*}, colapsados siempre a {@link #MACRO_CELDAS}
     * octantes, nunca mas de 8 huecos), DESPUES los puntuales ({@code pointP*}): <b>entran TODOS si
     * caben</b> en los huecos que sobran (una columna o una pared de glowstone es una SUPERFICIE) y,
     * si no caben, el mas fuerte de cada celda de 4^3 (un bosque de glow berries). Llena
     * {@code outP0/outP1} con pares (p0,p1) y devuelve cuantos escribio.</p>
     *
     * <p>NO MUTA LOS ARREGLOS DE ENTRADA (los copia a {@link #TMP_P0}/{@link #TMP_P1} antes de
     * consumirlos): el barrido limpia los cubos una vez por seccion, no por emisor.</p>
     */
    static int elegirEmisores(int[] pointP0, int[] pointP1, int puntos,
                              int[] medioP0, int[] medioP1, int medios,
                              int[] outP0, int[] outP1) {
        return elegirEmisores(pointP0, pointP1, puntos, medioP0, medioP1, medios, outP0, outP1,
                EXTENDIDOS);
    }

    /**
     * [DELTA] LUMINA 2.0 (2026-11-19) **EL MEDIO ES UN VOLUMEN, NO OCHO PUNTOS.**
     *
     * <p><b>EL DEFECTO QUE ABRE</b> (reportado por el General el 19-11, jugando): *"la lava a veces no
     * ilumina en su totalidad, como que hay partes donde no ilumina para nada y partes que si; en un
     * lago de lava o una cascada se ve bastante mal"*.</p>
     *
     * <p>La luz de una fuente se toma como el MAXIMO por muestra, asi que un lago de lava iluminado por
     * 8 puntos por seccion (uno por octante de 8^3) es un tablero: en el punto el nivel es 15 (255) y en
     * el medio de la celda -a 5,66 bloques del mas cercano- el de la curva de vanilla es
     * `w*255/(60-3w)` = **74/255 (29 %)**. Un cociente de 3,4x entre el punto y el hueco, a escala de 8
     * bloques, es exactamente un parche. Con una rejilla de 4 bloques el medio vale 132 (52 %, cociente
     * 1,9x) y con 2 bloques, 180 (71 %).</p>
     *
     * <p><b>LA FORMA</b>: el medio conserva su reparto por octante (los 8 primeros, que garantizan
     * reparto y no amontonamiento) y, si sobran huecos, se anaden los mejores de las celdas de 4^3 que
     * no esten ya representadas. {@code maxExtendidos} es el presupuesto: 8 = el comportamiento de
     * siempre, 16 = el medio se lee como medio, 32 = todas las celdas (y deja los puntuales fuera, que
     * es la razon por la que no es el default). Es una perilla de JUEGO
     * ({@code organellium.luz.extendidos}) porque el compromiso es color/parche contra slots de
     * antorcha. (o_-)</p>
     */
    static int elegirEmisores(int[] pointP0, int[] pointP1, int puntos,
                              int[] medioP0, int[] medioP1, int medios,
                              int[] outP0, int[] outP1, int maxExtendidos) {
        int n = 0;
        // 1) EXTENDIDOS: primero los octantes (reparto), despues mas celdas si el medio lo pide.
        if (medios > 0) {
            int topeExt = Math.max(MACRO_CELDAS, Math.min(MAX_PER_SECTION, maxExtendidos));
            java.util.Arrays.fill(MACRO_P0, 0);
            java.util.Arrays.fill(MACRO_P1, 0);
            for (int b = 0; b < BUCKETS; b++) {
                if (medioP0[b] == 0) {
                    continue;
                }
                int m = octanteDe(b);
                if (MACRO_P0[m] == 0 || (MACRO_P0[m] >>> 12) < (medioP0[b] >>> 12)) {
                    MACRO_P0[m] = medioP0[b];
                    MACRO_P1[m] = medioP1[b];
                }
            }
            n = mejores(MACRO_P0, MACRO_P1, MACRO_CELDAS, MACRO_CELDAS, outP0, outP1, n);
            // La segunda pasada: las celdas de 4^3 que NO son ya la representante de su octante.
            if (n < topeExt) {
                java.util.Arrays.fill(TOMADAS, false);
                for (int k = 0; k < n; k++) {
                    TOMADAS[celdaDe(outP0[k])] = true;
                }
                java.util.Arrays.fill(TMP_P0, 0);
                java.util.Arrays.fill(TMP_P1, 0);
                for (int b = 0; b < BUCKETS; b++) {
                    if (medioP0[b] == 0 || TOMADAS[b]) {
                        continue;
                    }
                    TMP_P0[b] = medioP0[b];
                    TMP_P1[b] = medioP1[b];
                }
                n = mejores(TMP_P0, TMP_P1, BUCKETS, topeExt - n, outP0, outP1, n);
            }
        }
        // 2) PUNTUALES: [DELTA] (2026-11-17, noche 10) **ENTRAN TODOS SI CABEN; EL REPARTO POR
        // CELDA ES SOLO PARA CUANDO NO CABEN.**
        //
        // EL DEFECTO (reporte del General, "varias luces en un lugar se bugea: salen parches"): el
        // colapso a UN emisor por celda de 4^3 se hacia en la RECOGIDA, asi que una columna de 8
        // glowstone se modelaba con DOS puntos y su luz salia de dos bolas en vez de una superficie.
        // Con la lista cruda, una seccion con 8, 16 o 32 emisores los conserva TODOS (la mayoria de
        // las secciones de un mundo real tienen menos de 32) y el reparto por celda solo aparece en
        // un enjambre de verdad (un bosque de glow berries), donde lo que importa es que HAY luz
        // repartida, no cual de las 200 la puso.
        //
        // EL COLAPSO A OCTANTES DE 8^3 DESAPARECE PARA LOS PUNTUALES: ocho puntos en 8 bloques es
        // demasiado grueso (dos antorchas a 2 bloques comparten octante y una desaparecia). Los
        // EXTENDIDOS lo siguen usando porque un lago de lava SI es un medio continuo.
        int huecos = MAX_PER_SECTION - n;
        if (huecos > 0 && puntos > 0) {
            if (puntos <= huecos) {
                for (int k = 0; k < puntos && n < MAX_PER_SECTION; k++) {
                    if ((pointP0[k] >>> 12) == 0) {
                        continue;           // entrada vacia (nivel 0): no es un emisor
                    }
                    outP0[n] = pointP0[k];
                    outP1[n] = pointP1[k];
                    n++;
                }
            } else {
                java.util.Arrays.fill(TMP_P0, 0);
                java.util.Arrays.fill(TMP_P1, 0);
                for (int k = 0; k < puntos; k++) {
                    int b = celdaDe(pointP0[k]);
                    if (TMP_P0[b] == 0 || (TMP_P0[b] >>> 12) < (pointP0[k] >>> 12)) {
                        TMP_P0[b] = pointP0[k];
                        TMP_P1[b] = pointP1[k];
                    }
                }
                n = mejores(TMP_P0, TMP_P1, BUCKETS, Math.min(BUCKETS, huecos), outP0, outP1, n);
            }
        }
        return n;
    }

    /**
     * [DELTA] (2026-11-17, noche 10): la CELDA DE 4^3 de un emisor empaquetado (`x | y<<4 | z<<8`),
     * con el MISMO indice que usaba la recogida (`(x>>2) | ((y>>2) << 2) | ((z>>2) << 4)`).
     * ESPEJO de `field_bake.csh`? NO: el shader no agrupa, solo recorre la lista. (o_-)
     */
    static int celdaDe(int p0) {
        return ((p0 & 15) >> 2) | ((((p0 >> 4) & 15) >> 2) << 2) | ((((p0 >> 8) & 15) >> 2) << 4);
    }

    /** Los {@code max} cubos de mas emision; los consume (pone a 0) para no repetirlos. */
    private static int mejores(int[] s0, int[] s1, int celdas, int max,
                               int[] outP0, int[] outP1, int n) {
        for (int k = 0; k < max; k++) {
            int mejor = -1;
            int mejorE = -1;
            for (int b = 0; b < celdas; b++) {
                int e = s0[b] >>> 12;
                if (s0[b] != 0 && e > mejorE) {
                    mejorE = e;
                    mejor = b;
                }
            }
            if (mejor < 0) {
                break;
            }
            outP0[n] = s0[mejor];
            outP1[n] = s1[mejor];
            n++;
            s0[mejor] = 0;
        }
        return n;
    }

    /**
     * [DELTA] P6 (2026-10-20): LA COLA DE REINTENTO (las secciones cuyo chunk todavia no estaba
     * cargado cuando se leyeron).
     *
     * <p>Son pocas (el juego ya tiene cargados los chunks alrededor del jugador) y el reintento es
     * de a dos por frame: si el chunk llega, la seccion se relee y su luz aparece; si no, se queda
     * en la cola (con un tope, para que no crezca sin fin).
     */
    private static final int RETRY_MAX = 128;
    private static final int[] RETRY = new int[RETRY_MAX * 3];
    private static int retryCount;
    private static int retryCursor;

    private static void pushRetry(int sx, int sy, int sz) {
        if (retryCount >= RETRY_MAX) {
            // La cola esta llena: se descarta la mas vieja (la mas lejana, casi seguro).
            System.arraycopy(RETRY, 3, RETRY, 0, (RETRY_MAX - 1) * 3);
            retryCount = RETRY_MAX - 1;
        }
        RETRY[retryCount * 3] = sx;
        RETRY[retryCount * 3 + 1] = sy;
        RETRY[retryCount * 3 + 2] = sz;
        retryCount++;
    }

    /** Reintenta un par de secciones de la cola (las que no se pudieron leer). */
    private static void retryPending(LevelReader level) {
        if (retryCount <= 0) {
            return;
        }
        // [DELTA] (2026-11-17, noche 3) 8 POR FRAME MIENTRAS NO SE HA COMPLETADO UN BARRIDO: al cargar
        // un mundo, las secciones del borde de la caja suelen leerse ANTES de que su chunk este en FULL
        // => se van a la cola de reintento y con 2 por frame el color de esas luces llegaba tarde. Ya
        // esta pagado (es el mismo trabajo, repartido en menos frames). (o_-)
        int n = Math.min(barridos == 0 ? 8 : 2, retryCount);
        for (int i = 0; i < n; i++) {
            int idx = (retryCursor + i) % retryCount;
            int sx = RETRY[idx * 3];
            int sy = RETRY[idx * 3 + 1];
            int sz = RETRY[idx * 3 + 2];
            // Si la seccion ya no esta en la caja, su dato no importa (lo releera el barrido).
            int ox = VoxelOccupancyBuffer.originSx();
            int oy = VoxelOccupancyBuffer.originSy();
            int oz = VoxelOccupancyBuffer.originSz();
            if (ox == Integer.MIN_VALUE) {
                return;
            }
            if (sx < ox || sx >= ox + VoxelOccupancyBuffer.BOX_X
                    || sy < oy || sy >= oy + VoxelOccupancyBuffer.BOX_Y
                    || sz < oz || sz >= oz + VoxelOccupancyBuffer.BOX_Z) {
                continue;
            }
            ChunkAccess access = level.getChunk(sx, sz, ChunkStatus.FULL, false);
            if (!(access instanceof LevelChunk chunk)) {
                continue;
            }
            int index = level.getSectionIndexFromSectionY(sy);
            if (index < 0 || index >= chunk.getSectionsCount() || chunk.getSection(index) == null) {
                continue;
            }
            // El chunk YA esta: se relee (writeSlot vuelve a escribir los emisores y marca el cambio).
            writeSlot(level, -1, sx, sy, sz);
            // Y sale de la cola de reintento.
            removeRetry(idx);
        }
        retryCursor = (retryCursor + n) % Math.max(1, retryCount);
    }

    private static void removeRetry(int idx) {
        int last = retryCount - 1;
        if (idx != last) {
            System.arraycopy(RETRY, (idx + 1) * 3, RETRY, idx * 3, (last - idx) * 3);
        }
        retryCount = last;
        if (retryCursor > retryCount) {
            retryCursor = 0;
        }
    }

    /**
     * [DELTA] LUMINA 2.0 P10b-2 (2026-11-18): **EL RESETEO DEL CAMBIO DE MUNDO (G16/G19).**
     *
     * <p><b>EL BUG LATENTE QUE CIERRA</b>: el sello de un slot del anillo es
     * {@link #sectionStamp}{@code (sx, sy, sz)} -SOLO coordenadas, sin mundo ni dimension-. La seccion
     * (0,0,0) del Overworld y la (0,0,0) del Nether dan el MISMO sello, asi que al cambiar de dimension
     * el barrido las daba por frescas y <b>el campo horneaba con los emisores del OTRO mundo</b>: luz
     * que no existe, en el sitio donde en el mundo nuevo hay una pared. Eso no es "un poco peor que
     * vanilla", es una mentira visible.</p>
     *
     * <p><b>LA CURA</b>: los sellos se INVALIDAN a un valor que {@code sectionStamp} no puede producir
     * (bit 63; la estampa ocupa 63 bits), el staging se pone a CERO (lo que la GPU va a leer es "esta
     * seccion no tiene emisores", no los del mundo anterior) y el origen se olvida para que el proximo
     * tick refresque la caja ENTERA de golpe en vez de esperar al barrido de 4/frame.</p>
     *
     * <p>Coste: una pasada de 256 secciones (~500.000 lecturas de paleta) en UN frame, una vez por
     * cambio de mundo. Es el mismo pico que ya se paga al mover la caja, y cae detras de la pantalla de
     * carga. (o_-)</p>
     */
    public static void reiniciarMundo() {
        for (int i = 0; i < STAGING_I.capacity(); i++) {
            STAGING_I.put(i, 0);
        }
        java.util.Arrays.fill(slotStamp, SELLO_INVALIDO);
        HASH_SECCION.clear();      // [DELTA] S5-A3: otro mundo, otra memoria de contenido (o_-)
        lastOriginSx = Integer.MIN_VALUE;
        lastOriginSy = 0;
        lastOriginSz = 0;
        cursor = 0;
        staleCursor = 0;
        barridos = 0;
        retryCount = 0;
        retryCursor = 0;
        // [DELTA] P10b-2: el barrido vuelve a estar VIRGEN => la proxima pasada es de arranque, y para
        // eso `barridos == 0` ya dispara el presupuesto frio (BARRIDO_FRIO).
    }

    /** El trabajo por frame: recolecta unos slots (round-robin) y sube el buffer. */
    public static void tick(LevelReader level, int originSx, int originSy, int originSz,
                            VkCommandBuffer cb, int slotsPerFrame) {
        traceOnce();
        // La caja se MUEVE con el jugador: si el origen cambio, el mapeo slot -> seccion quedo viejo y
        // hay que rehacerlo. Se reinicia el cursor (amortizado: la caja entera tarda ~1 s a 60 fps) en
        // vez de rehacerla de golpe, que serian 256 x 4096 lecturas de bloque en un frame.
        if (originSx != lastOriginSx || originSy != lastOriginSy || originSz != lastOriginSz) {
            lastOriginSx = originSx;
            lastOriginSy = originSy;
            lastOriginSz = originSz;
            // [DELTA] P6 (2026-10-20): EL BARRIDO NO SE REINICIA.
            //
            // ANTES: `cursor = 0` => el barrido entero (256 secciones, 4 por frame = 64 frames)
            // volvia a empezar con cada movimiento de la caja. Con la caja moviendose cada 3-10 s y
            // el juego a 20-30 fps, el barrido NUNCA terminaba => los emisores de las secciones nuevas
            // NO LLEGABAN NUNCA al compute => el campo de irradiancia quedaba NEGRO: sin luz de
            // bloques, sin sombras de bloques y sin color. Era el near tier entero, muerto.
            //
            // AHORA: el cursor sigue (las secciones que siguen dentro conservan sus emisores: para eso
            // es el anillo) y las secciones VIEJAS (las que entraron en la caja) se refrescan PRIMERO
            // (ver `nextStaleSlot`), que es lo que hace falta para que la luz exista.
            staleCursor = 0;
            // [DELTA] (2026-11-17, noche 3) y el barrido vuelve a ir con el presupuesto de arranque: las
            // secciones que ENTRARON son las que rodean al jugador (ver {@link #ORDEN}).
            barridos = 0;
            // [DELTA] P7-fix (2026-10-20): LA RAFAJA DE EMISORES (la capa que entra, ENTERA).
            //
            // POR QUE: la seccion que ENTRA en la caja necesita SUS emisores ANTES de que se
            // hornee (si no, se hornea con los de la seccion que salio => su luz sale de otro sitio o
            // sale NEGRA). Y el horneado de esa capa es una RAFAJA (un solo frame, ver
            // `OrganelliumField.bake`) => los emisores tienen que estar listas ANTES, en el mismo
            // frame. El orden del frame lo garantiza: `VulkanDynLightFeed` llama a este tick ANTES
            // que `OrganelliumField.tick`.
            //
            // EL COSTO: 64-128 secciones x 4096 bloques (la paleta) = ~500.000 lecturas en un frame.
            // Es un pico de CPU de unos pocos ms, UNA vez por movimiento de caja.
            refreshStaleNow(level, originSx, originSy, originSz);
        }
        int n = Math.max(1, Math.min(slotsPerFrame, SECTIONS));
        if (barridos == 0) {
            // [DELTA] (2026-11-17, noche 3) EL PRIMER BARRIDO VA RAPIDO: sin esto el color de las luces
            // cercanas tardaba ~1 s (ver {@link #ORDEN}). (x_x)
            n = Math.max(n, Math.min(BARRIDO_FRIO, SECTIONS));
        }
        int done = 0;
        // (1) LAS VIEJAS PRIMERO: las secciones que ENTRARON en la caja (su slot del anillo tiene los
        // datos de la seccion que salio). Sin esto, su luz seria la de otro sitio (la "filtracion").
        //
        // EL PRESUPUESTO DOBLE (y el barrido de seguridad en pausa): durante la recuperacion hay que
        // catchar hasta 192 secciones (las que entran cuando la caja se mueve 2 secciones) y con 4 por
        // frame serian 48 frames (~0,8 s de luz faltante en el borde de la caja). Con 8 por frame son
        // 24 frames. En el regimen normal (nada viejo) el trabajo es el de siempre: 4 por frame.
        //
        // [DELTA] P7-fix (2026-10-20): EL PRESUPUESTO SE ADAPTA A CUANTAS HAY. Con el arreglo del
        // movimiento de caja (solo se re-hornEAN las secciones que ENTRAN) el numero de viejas es
        // el de la capa que entra (64 en un movimiento vertical) => con 8 por frame tardaban 8 frames
        // en tener sus emisores => el horneado de esa capa usaba los emisores de la seccion que
        // habia salido (luz filtrada) durante esos frames. Con el presupuesto adaptable (16) son 4.
        int stale = countStale(originSx, originSy, originSz);
        int staleBudget = Math.max(n * 2, Math.min(16, stale));
        while (done < staleBudget) {
            int pos = nextStaleSlot(originSx, originSy, originSz);
            if (pos < 0) {
                break;
            }
            int x = pos % VoxelOccupancyBuffer.BOX_X;
            int rest = pos / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            writeSlot(level, pos, originSx + x, originSy + y, originSz + z);
            done++;
        }
        // (2) El barrido de seguridad: los cambios del mundo que NO pasan por un evento (explosiones,
        // pistones, fluidos). Es el round-robin de siempre (y NO corre mientras hay secciones viejas:
        // esas tienen prioridad, su luz es la que falta).
        while (done < n) {
            // [DELTA] (2026-11-17, noche 3) POR EL ORDEN DEL CENTRO (ver {@link #ORDEN}).
            int slot = ORDEN[cursor];
            cursor = (cursor + 1) % SECTIONS;
            if (cursor == 0) {
                barridos++;             // un barrido completo: el presupuesto vuelve al normal
            }
            int x = slot % VoxelOccupancyBuffer.BOX_X;
            int rest = slot / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            writeSlot(level, slot, originSx + x, originSy + y, originSz + z);
            done++;
        }
        if (cb != null) {
            buffer().reset();
            buffer().recordCopyCmd(staging());
            uploads++;
        }
        // [DELTA] P6 (2026-10-20): los reintentos de las secciones cuyo chunk no estaba cargado.
        retryPending(level);
    }

    /**
     * [DELTA] P7-fix (2026-10-20): REFRESCA AHORA TODAS LAS SECCIONES VIEJAS DE LA CAJA.
     *
     * <p>Se llama en el frame en que la caja se mueve: las secciones que ENTRAN necesitan sus
     * emisores antes de que se horneen (la rafaja de horneado es de un solo frame).
     */
    private static void refreshStaleNow(LevelReader level, int ox, int oy, int oz) {
        for (int pos = 0; pos < SECTIONS; pos++) {
            int x = pos % VoxelOccupancyBuffer.BOX_X;
            int rest = pos / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            int sx = ox + x;
            int sy = oy + y;
            int sz = oz + z;
            int rslot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
            if (slotStamp[rslot] == sectionStamp(sx, sy, sz)) {
                continue;                   // ya esta al dia (su slot tiene sus datos)
            }
            writeSlot(level, pos, sx, sy, sz);
        }
    }

    /**
     * [DELTA] P7-fix (2026-10-20): CUANTAS SECCIONES DE LA CAJA TIENEN EN SU SLOT LOS DATOS DE OTRA
     * seccion (las "viejas": las que entraron y todavia no se refrescaron).
     *
     * <p>Es un recorrido de 256 comparaciones (gratis) y sirve para ajustar el presupuesto del
     * refresco: si hay muchas, hay que refrescarlas mas rapido (su luz es la de otro sitio hasta
     * que se refrescan).
     */
    private static int countStale(int ox, int oy, int oz) {
        int n = 0;
        for (int pos = 0; pos < SECTIONS; pos++) {
            int x = pos % VoxelOccupancyBuffer.BOX_X;
            int rest = pos / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            int sx = ox + x;
            int sy = oy + y;
            int sz = oz + z;
            int rslot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
            if (slotStamp[rslot] != sectionStamp(sx, sy, sz)) {
                n++;
            }
        }
        return n;
    }

    /**
     * [DELTA] P6 (2026-10-20): LA SIGUIENTE SECCION VIEJA de la caja.
     *
     * <p>Devuelve la POSICION dentro de la caja (-1 si no hay ninguna). "Vieja" = su slot del anillo
     * tiene los datos de otra seccion de mundo (la que salio de la caja).
     *
     * <p>POR QUE UN CURSOR Y NO UN BARRIDO COMPLETO: recorrer las 256 posiciones por frame es
     * barato (256 comparaciones) y el cursor hace que el caso normal (nada viejo) cueste 256
     * comparaciones, no 256 lecturas de seccion.
     */
    private static int nextStaleSlot(int ox, int oy, int oz) {
        for (int i = 0; i < SECTIONS; i++) {
            int pos = (staleCursor + i) % SECTIONS;
            int x = pos % VoxelOccupancyBuffer.BOX_X;
            int rest = pos / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            int sx = ox + x;
            int sy = oy + y;
            int sz = oz + z;
            int rslot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
            if (slotStamp[rslot] != sectionStamp(sx, sy, sz)) {
                staleCursor = (pos + 1) % SECTIONS;
                return pos;
            }
        }
        return -1;
    }

    /**
     * [DELTA] P6 (2026-10-20): CUANTOS EMISORES HAY AHORA en la caja (el estado ACTUAL, no el
     * acumulado desde el arranque).
     *
     * <p>Es el numero que dice si el near tier tiene materia prima: si es 0, el campo de
     * irradiancia esta NECESARIAMENTE negro (y con el, no hay luz de bloques, ni sombras de bloques,
     * ni color).
     */
    public static int totalInBox() {
        int n = 0;
        for (int slot = 0; slot < SECTIONS; slot++) {
            n += count(slot);
        }
        return n;
    }

    /** [DELTA] P6 (2026-10-20): cuantas secciones de la caja tienen AL MENOS un emisor. */
    public static int sectionsWithEmittersInBox() {
        int n = 0;
        for (int slot = 0; slot < SECTIONS; slot++) {
            if (count(slot) > 0) {
                n++;
            }
        }
        return n;
    }

    /**
     * [DELTA] P6 (2026-10-20): CUANTAS SECCIONES ESTAN VIEJAS (su slot tiene datos de otra seccion).
     *
     * <p>Si este numero no baja a 0, el near tier no tiene los datos del mundo => su luz no puede
     * existir. Es el numero que hace falta para distinguir "no hay antorchas cerca" de "el barrido
     * no llega".
     */
    public static int staleInBox(int ox, int oy, int oz) {
        int n = 0;
        for (int pos = 0; pos < SECTIONS; pos++) {
            int x = pos % VoxelOccupancyBuffer.BOX_X;
            int rest = pos / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            int sx = ox + x;
            int sy = oy + y;
            int sz = oz + z;
            int rslot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
            if (slotStamp[rslot] != sectionStamp(sx, sy, sz)) {
                n++;
            }
        }
        return n;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /**
     * Lo que el shader va a leer, empaquetado. Es la MISMA fuente que usa la referencia de CPU.
     *
     * <p>[DELTA] F0 (2026-10-19): {@code slot} es el slot del ANILLO de la seccion de MUNDO
     * ({@link VoxelOccupancyBuffer#ringSlot}), no la posicion dentro de la caja.
     */
    public static int packed(int slot, int index) {
        return STAGING_I.get(slot * UINTS_PER_SECTION + index);
    }

    /** [DELTA] F0 (2026-10-19): {@code slot} es el slot del ANILLO (ver {@link #packed}). */
    public static int count(int slot) {
        return STAGING_I.get(slot * UINTS_PER_SECTION);
    }

    public static StorageBuffer buffer() {
        if (buffer == null) {
            buffer = new StorageBuffer(BYTES, MemoryTypes.HOST_MEM);
        }
        return buffer;
    }

    /**
     * [DELTA] P4 (2026-10-20): EL HASH DE CONTENIDO DE UNA SECCION (64 bits).
     *
     * <p>Es la otra mitad de la invalidacion del cache de la iluminacion: si los emisores de una
     * seccion (o de su halo) cambian, el valor horneado cambia y la entrada del cache se descarta.
     * Se calcula sobre el STAGING (lo que se subio a la GPU).
     *
     * <p><b>[DELTA] LUMINA 2.0 P2b-1 (2026-11-19): EL SELLO MANDA.</b> Igual que en
     * {@link VoxelOccupancyBuffer#sectionHash}: el slot es una mascara y, si el sello no dice que es de
     * ESTA seccion, su contenido es el de otra. Se devuelve
     * {@link OrganelliumFieldCache#HASH_INDECIDIBLE} y el llamante hornea. (x_x)</p>
     */
    /**
     * [DELTA] S5-A3 (2026-11-22) <b>EL MISMO ARREGLO QUE EN LA GRILLA: EL HASH ES DE LA SECCION.</b>
     *
     * <p>El sello del slot no puede ser la puerta de la clave del cache: el anillo se reasigna y el
     * vecino de una seccion pasa a tener, en su slot, el contenido de otra (medido: `indecSello`
     * dominaba el diagnostico del cache). El hash se apunta por coordenada de seccion al LEERLA.
     * (⌒‿⌒)</p>
     */
    public static long sectionHash(int sx, int sy, int sz) {
        if (!VoxelOccupancyBuffer.enCaja(sx, sy, sz)) {
            return OrganelliumFieldCache.HASH_INDECIDIBLE;
        }
        Long v = HASH_SECCION.get(net.minecraft.core.SectionPos.asLong(sx, sy, sz));
        return v == null ? OrganelliumFieldCache.HASH_INDECIDIBLE : v;
    }

    /** [DELTA] S5-A3: el hash de lo que este slot ACABA de recibir (se apunta por seccion). (o_-) */
    private static long hashDelSlot(int slot) {
        long h = 0x9E3779B97F4A7C15L;
        int n = Math.min(count(slot), MAX_PER_SECTION);
        for (int i = 0; i <= n * 2; i++) {
            h = (h ^ (packed(slot, i) & 0xFFFFFFFFL)) * 0x100000001B3L;
        }
        return h;
    }

    /** [DELTA] S5-A3: el registro por SECCION (ver `VoxelOccupancyBuffer.HASH_SECCION`). (o_-) */
    private static final java.util.HashMap<Long, Long> HASH_SECCION = new java.util.HashMap<>();

    private static final int HASH_SECCION_MAX = 8192;

    /** El ByteBuffer listo para `recordCopyCmd` (posicion 0, limite = BYTES). */
    public static ByteBuffer staging() {
        STAGING.position(0).limit(BYTES);
        return STAGING;
    }

    public static void traceOnce() {
        if (traced) {
            return;
        }
        traced = true;
        Initializer.LOGGER.info("[SectionEmitters] emisores por seccion: tope={} uints/seccion={} bytes={}",
                MAX_PER_SECTION, UINTS_PER_SECTION, BYTES);
        Initializer.LOGGER.info("[SectionEmitters] cristal: atenuacion={} tinte={} (el alfa {} del "
                        + "albedo marca las celdas de color; atenuacion=-Dorganellium.light.cristal, "
                        + "tinte=-Dorganellium.light.cristal.tinte)",
                VoxelOccupancy.CRISTAL ? "on" : "off", VoxelOccupancy.TINTE ? "on" : "off",
                SectionAlbedo.ALFA_TINTE_BASE);
        Initializer.LOGGER.info("[SectionEmitters] seleccion: tope={} crudos={} "
                + "(extendidos=lava/fuego -> {} huecos: primero octantes y luego celdas de 4^3;"
                + " puntuales -> todos si caben en {} y, si no, los mejores por celda de 4^3)",
                MAX_PER_SECTION, MAX_RAW, EXTENDIDOS, MAX_PER_SECTION);
        // [DELTA] (2026-11-19) EL VALOR EFECTIVO DEL CROMA: es la perilla de saturacion de la luz y,
        // sin esta linea, "se ve mas saturado" y "el flag no llego" son la misma foto (landmine 131).
        Initializer.LOGGER.info("[LUMINA] croma={} (organellium.luz.croma: 1,0 = color de la fuente "
                + "intacto; <1 lo acerca al blanco; >1 lo profundiza. NO toca la energia: el brillo lo"
                + " reparte el escalar k = max/luma de orgPropio)",
                PaseLuz.CROMA);
    }

    /**
     * Traza del PRIMER emisor empaquetado, con sus valores crudos.
     *
     * <p>Existe por una razon medida: la primera corrida de C1c dio {@code conEmisores=3} y el campo
     * TODO EN CERO. O sea: la recoleccion encontraba emisores y la lectura no los veia, y "el dato no
     * llego" y "el dato llego con otro empaquetado" se ven IDENTICO (cero). Con u0/u1 en el log se
     * distingue de una: si u0 tiene el nivel en los bits 12..15, el empaquetado esta bien.
     */
    /**
     * [DELTA] 2026-10-19 (noche): TRAZA DE TODOS LOS SLOTS CON EMISORES, con la posicion de MUNDO
     * del primer emisor de cada uno.
     *
     * <p>POR QUE (medido): el log anterior solo decia "hay N emisores" y no WHERE. Con eso no se puede
     * distinguir "la antorcha NO se detecto" de "se detecto pero en otra seccion" (y son fallos
     * opuestos). Este instrumento dice, por slot, la seccion de MUNDO y la posicion exacta del
     * emisor: con eso se ve de una sola vez donde esta (o no esta) la luz.
     */
    public static void traceEmittersOnce() {
        // [DELTA] 2026-10-19 (noche): la traza se repite en CADA tick de la sonda (no solo la
        // primera): la primera vez puede caer ANTES de que la escena este montada => mostraba el
        // spawn y no la escena (medido: asi se estuvo un rato buscando un emisores que si estaba).
        // PERO con un tope: sin el, el log se inunda (600 lineas por corrida) y el dato importante
        // se pierde en el ruido. Solo se imprime si el RESUMEN (la suma de los emisores) cambio.
        int ox = VoxelOccupancyBuffer.originSx();
        long resumen = 0L;
        for (int slot = 0; slot < SECTIONS; slot++) {
            resumen = resumen * 31L + count(slot);
        }
        if (resumen == ultimoResumen) {
            return;
        }
        ultimoResumen = resumen;
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        Initializer.LOGGER.info("[SectionEmitters] TRAZA: origen de la caja (secciones) = ({}, {}, {})",
                ox, oy, oz);
        for (int slot = 0; slot < SECTIONS; slot++) {
            int c = count(slot);
            if (c <= 0) {
                continue;
            }
            // El INVERSO del anillo: los residuos de la seccion de mundo dentro de la caja.
            int rx = slot & (VoxelOccupancyBuffer.BOX_X - 1);
            int rest = slot / VoxelOccupancyBuffer.BOX_X;
            int rz = rest & (VoxelOccupancyBuffer.BOX_Z - 1);
            int ry = (rest / VoxelOccupancyBuffer.BOX_Z) & (VoxelOccupancyBuffer.BOX_Y - 1);
            // La seccion de MUNDO: el residuo + el multiplo de BOX que deja la caja.
            int wx = ox + ((rx - ox) & (VoxelOccupancyBuffer.BOX_X - 1));
            int wy = oy + ((ry - oy) & (VoxelOccupancyBuffer.BOX_Y - 1));
            int wz = oz + ((rz - oz) & (VoxelOccupancyBuffer.BOX_Z - 1));
            int u0 = packed(slot, 1);
            int ex = wx * 16 + (u0 & 15);
            int ey = wy * 16 + ((u0 >> 4) & 15);
            int ez = wz * 16 + ((u0 >> 8) & 15);
            int level = (u0 >> 12) & 15;
            Initializer.LOGGER.info("[SectionEmitters]   slot={} count={} seccion=({}, {}, {}) "
                    + "emisor0=({}, {}, {}) nivel={}", slot, c, wx, wy, wz, ex, ey, ez, level);
        }
    }

    public static void traceFirstEmitter() {
        if (tracedFirst) {
            return;
        }
        tracedFirst = true;
        for (int slot = 0; slot < SECTIONS; slot++) {
            int c = count(slot);
            if (c > 0) {
                int u0 = packed(slot, 1);
                int u1 = packed(slot, 2);
                Initializer.LOGGER.info("[SectionEmitters] primer slot con emisores: slot={} count={} "
                                + "u0=0x{} (x={} y={} z={} nivel={}) u1=0x{} (r={} g={} b={})",
                        slot, c, Integer.toHexString(u0),
                        u0 & 15, (u0 >> 4) & 15, (u0 >> 8) & 15, (u0 >> 12) & 15,
                        Integer.toHexString(u1), u1 & 255, (u1 >> 8) & 255, (u1 >> 16) & 255);
                return;
            }
        }
        Initializer.LOGGER.info("[SectionEmitters] NINGUN slot con emisores todavia (slots={})", collected);
    }

    /** Slots escritos desde el ultimo cambio de caja: cuando llega a SECTIONS, TODO el buffer tiene datos. */
    private static int writtenSinceReset;

    /**
     * true cuando la recoleccion dio al menos una vuelta completa (los 256 slots tienen datos).
     *
     * <p>Existe por una razon MEDIDA: la recoleccion es amortizada (~1 s) y la sonda disparaba a los
     * ~3 frames => comparaba CERO CONTRA CERO y decia OK. Un gate trivialmente verdadero es peor que no
     * tener gate, porque se cita como prueba. El consumidor que necesite datos reales espera a esto.
     *
     * <p>[DELTA] P6 (2026-10-20): el criterio ya NO es "dimos una vuelta" sino "NO HAY SECCIONES
     * VIEJAS": con el anillo, los datos de las secciones que siguen dentro se conservan, y las que
     * entran se refrescan por el sello. Comparar contra el contador de escrituras daba "settled"
     * cuando en realidad faltaba la mitad de la caja.
     */
    public static boolean settled() {
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE) {
            return false;
        }
        return staleInBox(ox, VoxelOccupancyBuffer.originSy(), VoxelOccupancyBuffer.originSz()) == 0;
    }

    public static String stats() {
        return "emisores: slots=" + collected + " conEmisores=" + sectionsWithEmitters
                + " emisoresTotales=" + emittersTotal + " tinteVistos=" + tinteVistos
                + " seccionesFaltantes=" + missingSections + " bytes=" + BYTES;
    }

    /** [DELTA] (2026-11-19, T3): cuantos bloques han devuelto un indice de tinte &gt;= 0. (o_-) */
    public static long tinteVistos() {
        return tinteVistos;
    }
}
