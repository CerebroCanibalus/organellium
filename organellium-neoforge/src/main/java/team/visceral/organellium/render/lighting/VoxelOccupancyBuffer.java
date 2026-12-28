// [DELTA] L1 (2026-10-19): la grilla de ocupacion EN LA GPU. Ver docs/plans/luz-fases.md.
// [DELTA] 2026-10-19: LA GRILLA REFLEJA LOS CAMBIOS DE BLOQUE (antes se congelaba: la cache por
// seccion no se invalidaba NUNCA) y hay un refresco instantaneo de una seccion (`refreshSection`).
//
// POR QUE UNA CAJA FIJA Y NO UN HASH:
//   El shader tiene que encontrar la seccion que contiene una posicion de MUNDO. Con un hash habria
//   que implementarlo en GLSL (y que coincida EXACTAMENTE con el de Java: dos verdades). Con una caja
//   de NX x NY x NZ secciones el indice es aritmetica directa:
//       sx = floor((worldX - originX) / 16)  =>  slot = ((sy * BOX_Z) + sz) * BOX_X + sx
//   Sin busqueda, sin hash, sin desajuste posible entre los dos lados.
//
// POR QUE 128 KB Y NO MAS: 256 secciones x 128 uint32 x 4 B = 131.072 B. El presupuesto de luz puntual
// es LOCAL (la luz llega ~32 bloques) => una caja de 128x64x128 bloques sobra, y 128 KB es calderilla
// al lado de la geometria (cientos de MB).
//
// POR QUE SE SUBE POR EVENTO Y NO POR FRAME: la caja solo cambia cuando el JUGADOR cambia de seccion.
// Reconstruirla por frame seria pagar 256 x 128 lecturas de chunk 60 veces por segundo para escribir
// lo mismo. `dirty` es todo el control de flujo que hace falta.
//
// [DELTA] F0 (2026-10-19): EL INDICE ES EL ANILLO DE LA SECCION DE MUNDO, NO LA POSICION EN LA CAJA.
// El slot de una seccion de mundo es una FUNCION de la seccion (periodo BOX en cada eje) => cada
// seccion del mundo cae SIEMPRE en el mismo slot. Al mover la caja, las secciones que SIGUEN dentro
// no cambian de slot => su luz no hay que re-hornear (eso era el 0,53 s medido y el "la luz fluctua").
// Espejo exacto: `orgRingSlot` del include `organellium_field.glsl` y del compute `field_bake.csh`.
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;

import net.minecraft.world.level.LevelReader;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * La {@link VoxelOccupancy} empaquetada en un {@link StorageBuffer} para que el shader la lea.
 *
 * <p>Layout (std430): {@code uint words[256][256]} — 256 uint32 por seccion (16 voxeles de 2 bits cada uno, 2 bits por voxel = opacidad 0..3), en el MISMO orden de bits
 * que el {@code long[]} de CPU (vista little-endian). El indice de slot lo calcula el shader con la
 * formula del encabezado.
 */
public final class VoxelOccupancyBuffer {

    // [DELTA] S4 (2026-11-20) **LA CAJA PASA DE 8x4x8 A 16x4x16 SECCIONES: +-128 bloques en XZ.**
    //
    // POR QUE: la escalera (`field_ladder.csh`, celdas de 4 bloques, 64x64) era la unica cosa que
    // iluminaba mas alla de +-64, y su trabajo lo puede hacer el campo a 1 muestra por bloque si la
    // caja llega hasta donde llegaba ella (256 bloques de lado = +-128). Con esto S3 (borrar la
    // escalera) deja de abrir un agujero: el near tier ya cubre ese rango y ademas con la oclusion
    // EXACTA (1 bloque), que es justo lo que la cola no tenia.
    //
    // EL PRECIO (declarado): con caja 20 el atlas del campo es 4.096x8.000 texeles (131 MB
    // por imagen) y el horneado cubre 8.000 secciones. Las mascaras ya NO usan `& (BOX-1)`:
    // la caja se recorre con `%` (`orgModCaja`, positiva para cualquier tamano). (o_-)
    //
    // [DELTA] LUMINA PERF (2026-12-02): **LA CAJA ES ELEGIBLE** (`organellium.light.field.box`).
    //
    // El numero ya no esta cableado: sale del archivo del motor, con estos valores probados:
    //   16 = 4.096 secciones, atlas 4.096x4.096   (67 MB)  -> tarjetas de 2-3 GB
    //   20 = 8.000 secciones, atlas 4.096x8.000  (131 MB)  -> el de siempre (default)
    //   24 = 13.824 secciones, atlas 4.096x13.824 (226 MB) -> el MAYOR que cabe sin repartir el
    //        atlas: pide 13.824 px de alto y muchas tarjetas paran en 16.384; 26^3 pediria 17.584.
    //
    // OJO: se lee UNA vez, al arrancar. Cambiarla exige reiniciar (los shaders se compilan con
    // este numero y el atlas se dimensiona con el).
    private static final int CAJA_ELEGIDA = cajaElegida();
    public static final int BOX_X = CAJA_ELEGIDA;
    public static final int BOX_Y = CAJA_ELEGIDA;
    public static final int BOX_Z = CAJA_ELEGIDA;
    /** 256 secciones: 128x64x128 bloques. */
    public static final int SLOTS = BOX_X * BOX_Y * BOX_Z;
    public static final int INTS_PER_SLOT = VoxelOccupancy.WORDS32_PER_SECTION;
    /** [DELTA] (2026-11-14) 256 KB (antes 128 KB): 2 bits por voxel, no 1. (o_-) */
    public static final int BYTES = SLOTS * INTS_PER_SLOT * Integer.BYTES;

    /**
     * [DELTA] LUMINA PERF (2026-12-02) <b>LOS DEFINES QUE EL COMPILADOR INYECTA EN LOS SHADERS.</b>
     *
     * <p><b>POR QUE</b>: la caja estaba escrita a mano en el include GLSL (`const int BOX_X = 20`) y
     * aqui. Dos espejos del mismo numero: cambiar uno deja el otro con el valor viejo y la luz cae en
     * la seccion equivocada (landmines 106/111: compila, corre y dibuja otra cosa). Ahora el shader
     * declara `const int BOX_X = ORG_BOX_X;` y este metodo es la UNICA fuente del valor.</p>
     *
     * <p><b>QUIEN LO INSTALA</b>: el cliente, al arrancar (`OrganelliumCliente.onModSetup`) y el propio
     * campo antes de crear sus pipelines. Si nadie lo instalara (los tests de SPIR-V compilan el
     * fuente tal cual), el `#ifndef` del include deja los valores de siempre: un shader se compila
     * solo y no depende de una clase que quizas no se ha cargado. (o_-)</p>
     */
    public static String definesDeCaja() {
        // [DELTA] LUMINA PERF (2026-12-02): tambien las FILAS DEL ATLAS DE SOMBRA, que era otro espejo
        // cableado (`const int SHADOW_TILES_ROW = 90;`, el ceil(sqrt(8000)) de la caja vieja). Con la
        // caja a 24 son 118: si el shader se queda en 90, coloca los tiles de sombra en otro sitio que
        // Java y cada seccion lee la sombra de otra (la luz sale corrida, y el sintoma parece del
        // horneado). Es `ceil(sqrt(SLOTS))`, el mismo numero que `OrganelliumField.SHADOW_TILES_ROW`.
        int filasSombra = (int) Math.ceil(Math.sqrt(SLOTS));
        return "#define ORG_CAJA_X " + BOX_X
                + "\n#define ORG_CAJA_Y " + BOX_Y
                + "\n#define ORG_CAJA_Z " + BOX_Z
                + "\n#define ORG_SOMBRA_FILAS " + filasSombra;
    }

    /** [DELTA] LUMINA PERF (2026-12-02): la clave del archivo del motor que elige la caja. */
    public static final String CLAVE_CAJA = "organellium.light.field.box";

    /**
     * El tamano pedido en el archivo del motor, normalizado.
     *
     * <p>Se lee UNA vez (en el clinit de esta clase) y manda para todo: `SLOTS`, el atlas, los buffers
     * y los `#define` que reciben los shaders. Cambiarla exige reiniciar el cliente.</p>
     */
    private static int cajaElegida() {
        int pedida = team.visceral.organellium.glue.config.OrganelliumFlags
                .getInt(CLAVE_CAJA, 20);
        // [DELTA] MEMORIA (2026-12-14): LA CAJA NO PAGA MAS QUE LA VISTA. La esfera visible de la
        // render distance R cabe en un cubo de lado 2R (y un cubo de lado 2R solo aprovecha el
        // 52 % de su volumen). Si el jugador ve menos que la caja, los slots de fuera sobran: se
        // queda el MENOR tamano probado que cubre 2R, y nunca por encima de lo pedido. El borde
        // con fade cae como mucho en el limite de la vista (en plena niebla). (o_-)
        // Interruptor `organellium.light.field.box.vista` (OFF por defecto): apagado, la caja es la
        // del archivo tal cual. Se midio (14-12, planicie pareada) que bajar a caja 16 APAGA y
        // DESATURA los pozos de las antorchas (min 176,4 -> 138,7; calidez R-B 91 -> 23): el detalle
        // se pierde. El General lo rechazo. Queda solo como brazo de experimento. (o_O)
        int vista = team.visceral.organellium.glue.config.OrganelliumFlags
                .getBoolean("organellium.light.field.box.vista", false) ? vistaEnChunks() : -1;
        if (vista > 0) {
            pedida = Math.min(pedida, cajaQueCubre(2 * vista));
        }
        return normalizarCaja(pedida);
    }

    /** La render distance en chunks, o -1 si el juego no esta (tests unitarios). (o_-) */
    private static int vistaEnChunks() {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                return mc.options.renderDistance().get();
            }
        } catch (Throwable ignorado) {
            // sin juego: manda el archivo del motor
        }
        return -1;
    }

    /** El menor tamano probado de caja que cubre un cubo de lado `diametro` secciones. (o_-) */
    private static int cajaQueCubre(int diametro) {
        if (diametro <= 16) {
            return 16;
        }
        if (diametro <= 20) {
            return 20;
        }
        return 24;
    }

    /**
     * **NORMALIZA LA CAJA A LOS TAMANOS PROBADOS: 16, 20 o 24.**
     *
     * <p>Por que no cualquier numero: cada valor mueve el atlas (13.824 secciones piden 13.824 px de
     * alto, y muchas tarjetas paran en 16.384), la memoria (67 / 131 / 226 MB por imagen) y el trabajo
     * del horneado. Los tres estan medidos; un 17 o un 23 no aportan nada y no estan probados, asi que
     * se redondean al siguiente conocido. Un valor absurdo cae en 16 o 24, nunca rompe el arranque.
     * (o_-)</p>
     */
    public static int normalizarCaja(int pedida) {
        if (pedida <= 16) {
            return 16;
        }
        if (pedida <= 20) {
            return 20;
        }
        return 24;
    }

    private static StorageBuffer buffer;

    /** Staging reusado: ⊘se asigna por subida (la subida ya es rara, pero ⊘hay razon para basura). */
    private static final ByteBuffer STAGING_BYTES =
            ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
    /**
     * Vista de ints del MISMO contenido que {@link #STAGING_BYTES}. Son dos objetos con posicion y
     * limite INDEPENDIENTES pero memoria COMPARTIDA: por eso hay que rebobinar los dos. (⊘se puede
     * castear uno al otro: son clases hermanas, el cast ni compila.)
     */
    private static final IntBuffer STAGING = STAGING_BYTES.asIntBuffer();

    private static final int[] SCRATCH = new int[INTS_PER_SLOT];

    private static int originSx = Integer.MIN_VALUE;
    private static int originSy;
    private static int originSz;
    private static boolean dirty = true;
    /** Slot por el que va el refresco incremental. -1 = la caja cambio y hay que rehacerla. */
    private static int rebuildCursor;

    /**
     * [DELTA] P7 (2026-10-20): TELEMETRIA DEL CAMBIO DE BLOQUE.
     *
     * <p>`refreshCalls` = cuantas veces se refresco una seccion de la grilla; `solidityChanges` = en
     * cuantas de esas la solidez CAMBIO de verdad (=> el campo se re-hornea). Es el instrumento del
     * reporte del General: "la luz atraviesa el muro que construi yo y nunca se actualizan las
     * sombras" => si `refreshCalls` no sube cuando el jugador construye, el hook no llega; si sube y
     * `solidityChanges` no, la grilla no se esta invalidando.
     */
    private static long refreshCalls;
    private static long solidityChanges;

    public static long refreshCalls() {
        return refreshCalls;
    }

    public static long solidityChanges() {
        return solidityChanges;
    }

    /**
     * [DELTA] P6 (2026-10-20): EL SELLO DE CADA SECCION EN SU SLOT DEL ANILLO.
     *
     * <p>Mismo mecanismo que en {@link SectionEmitters}: el anillo conserva, en cada slot, los datos de
     * la seccion de MUNDO que le toca por el modulo. Cuando la caja se mueve, las secciones que SIGUEN
     * dentro conservan su grilla (no hay que releer 4096 bloques) y las que ENTRAN tienen la grilla de
     * la que SALE (VIEJA: la luz se cuela por las paredes de la seccion nueva hasta que se refresca).
     *
     * <p>POR QUE EL SELLO Y NO UN CURSOR QUE SE REINICIE: el barrido entero son 256 secciones y el
     * presupuesto son 4 por frame; si la caja se mueve cada pocos segundos, reiniciar el cursor hacia
     * que el barrido no terminase nunca =&gt; la grilla se quedaba con los datos de secciones viejas
     * (y de secciones que ya no existian) =&gt; la luz atravesaba las paredes.
     */
    private static final long[] slotStamp = new long[SLOTS];

    /**
     * [DELTA] S4-terdecies (2026-11-22) <b>¿ESTE SLOT TIENE DATO DE VERDAD, O ES LA SECCION VACIA
     * QUE SE MANDA CUANDO EL CHUNK NO ESTA CARGADO?</b>
     *
     * <p>MEDIDO (traza `[cache-miss]`): la clave que el cache PIDE era la MISMA constante
     * (`0x6861eb96faa75032`) para cinco secciones distintas, mientras la guardada era distinta en cada
     * una. Con eso el acierto es 0 % por construccion.</p>
     *
     * <p>La causa estaba aqui: si `copySection32` falla (chunk sin cargar) se manda la seccion VACIA y
     * se sella el slot igual, asi que el estaging no distingue "esta seccion es aire" de "no se su
     * nada de esta seccion". La clave del cache (que es el hash del HALO) se calculaba con esas
     * secciones ciegas y devolvia un valor uniforme; el horneado posterior, ya con el chunk cargado,
     * guardaba la clave buena. Las dos nunca coinciden.</p>
     *
     * <p>Ahora la clave de una seccion sin dato es {@code HASH_INDECIDIBLE}: no se sirve ni se guarda
     * (landmine 169: "no lo se HORNEA, no descarta"), y en cuanto el chunk llega y la rejilla lo lee,
     * la seccion se marca sucia y se vuelve a preguntar con la clave real. (x_x)</p>
     */
    private static final boolean[] slotDato = new boolean[SLOTS];

    /**
     * [DELTA] S5-A3 (2026-11-22) <b>EL HASH DE CONTENIDO ES DE LA SECCION, NO DEL SLOT.</b>
     *
     * <p>MEDIDO (escena `visita`, telemetria con desglose): al volver a una zona el cache tenia la
     * caja ENTERA en disco y `servidas=12`. El motivo dominante no era la clave ni la cobertura: era
     * `indecSello=3910`, o sea el halo de la seccion sin sello fresco. El sello vive en el SLOT del
     * anillo, y el anillo se REASIGNA: mientras la caja se recoloca, el vecino de una seccion tiene
     * en su slot el contenido de otra, y la clave del cache (el hash del halo) no se puede calcular.
     * Un horneado que llega en ese hueco se paga y no se sirve.</p>
     *
     * <p>LA FORMA: la seccion se lee UNA vez (en `writeSlot`) y su hash de contenido se guarda
     * <b>por coordenada de seccion</b>. El anillo puede reasignar slots sin llevarse el hash: lo que
     * importa es lo que la seccion TIENE, no donde vive ahora. Se invalida al cambiar un bloque
     * (`refreshSection`) y en el reset del mundo. La caja (8192 entradas) es holgada: el halo util
     * son las secciones de la caja mas su borde. (⌒‿⌒)</p>
     */
    // [DELTA] LUMINA PERF (2026-12-20): mapa PRIMITIVO (fastutil). Medido con JFR en el A/B vs Sodium:
    // `HashMap<Long,Long>.getNode` + `Long.valueOf` + `Long.equals` eran ~23 % de las muestras del
    // Render thread porque `sinDatoFresco()` hace 8.000 `get` por frame. Fin del boxing. (o_O)
    private static final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap HASH_SECCION =
            new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();

    static {
        HASH_SECCION.defaultReturnValue(OrganelliumFieldCache.HASH_INDECIDIBLE);
    }

    /**
     * [DELTA] S5-V4 (2026-11-23) **EL TOPE DEL MAPA NO PUEDE SER MENOR QUE LA CAJA.**
     *
     * <p>Era 8192 con 8000 secciones en la caja y el halo pidiendo ademas las de fuera: se llenaba y
     * se VACIABA entero cada pocas secciones, asi que el hash de medio mundo era indecidible. MEDIDO
     * en la partida del General: `sinDato=7196` de 8000 y `hit=4.1%` del cache de disco (que sin
     * hash no puede decidir y hornea otra vez). Se deriva de la caja (2x) para que agrandarla no
     * vuelva a dejar el tope corto (landmine 175/186: el mismo numero en dos sitios). (x_x)</p>
     */
    private static final int HASH_SECCION_MAX = SLOTS * 2;

    /** [DELTA] S5-A3: apunta el hash de contenido de una seccion (o lo olvida si no hubo dato). (o_-) */
    private static void recordarHash(int sx, int sy, int sz, long h) {
        long k = net.minecraft.core.SectionPos.asLong(sx, sy, sz);
        boolean dentro = enCaja(sx, sy, sz);
        long old = HASH_SECCION.get(k);
        if (h == OrganelliumFieldCache.HASH_INDECIDIBLE) {
            if (old != OrganelliumFieldCache.HASH_INDECIDIBLE) {
                HASH_SECCION.remove(k);        // sin dato: esta seccion no se puede hashear (aun)
                if (dentro) {
                    sinDatoCache++;
                }
            }
            return;
        }
        if (HASH_SECCION.size() >= HASH_SECCION_MAX && old == OrganelliumFieldCache.HASH_INDECIDIBLE) {
            // [DELTA] LUMINA (2026-12-01): PODAR LO QUE YA NO ESTA EN LA CAJA, no vaciar el mapa.
            // Un `clear()` tiraba las 16.000 claves (las 8.000 utiles incluidas) y el cache de disco
            // pasaba a "indecidible" para toda la caja en un frame. Lo que sobra son las secciones de
            // las cajas ANTERIORES: se van por coordenada y lo util se queda. Si aun asi no cabe, se
            // vacia (el comportamiento viejo, que nunca es peor). (x_x)
            podarFueraDeCaja();
            if (HASH_SECCION.size() >= HASH_SECCION_MAX) {
                podaEntradas = -1;
                HASH_SECCION.clear();
                sinDatoCache = SLOTS;
                old = OrganelliumFieldCache.HASH_INDECIDIBLE;
            }
        }
        if (old == OrganelliumFieldCache.HASH_INDECIDIBLE && dentro && sinDatoCache > 0) {
            sinDatoCache--;
        }
        HASH_SECCION.put(k, h);
    }

    /**
     * [DELTA] LUMINA (2026-12-01): tira las entradas cuya seccion quedo FUERA de la caja (con un
     * margen de 1 seccion, que es el halo que el horneado todavia puede pedir).
     *
     * <p>Es O(n) y solo corre cuando el mapa esta lleno (cada ~8.000 secciones NUEVAS vistas, o sea
     * cada varios minutos andando): no es un coste de frame. (o_-)</p>
     */
    private static void podarFueraDeCaja() {
        if (originSx == Integer.MIN_VALUE) {
            return;
        }
        int x0 = originSx - 1;
        int y0 = originSy - 1;
        int z0 = originSz - 1;
        int x1 = originSx + BOX_X;
        int y1 = originSy + BOX_Y;
        int z1 = originSz + BOX_Z;
        int antes = HASH_SECCION.size();
        var it = HASH_SECCION.long2LongEntrySet().iterator();
        while (it.hasNext()) {
            long k = it.next().getLongKey();
            int sx = net.minecraft.core.SectionPos.x(k);
            int sy = net.minecraft.core.SectionPos.y(k);
            int sz = net.minecraft.core.SectionPos.z(k);
            if (sx < x0 || sx >= x1 || sy < y0 || sy >= y1 || sz < z0 || sz >= z1) {
                it.remove();
            }
        }
        podaEntradas = antes - HASH_SECCION.size();
        podasHash++;
    }

    /** [DELTA] LUMINA (2026-12-01): los dos contadores del barrido y del mapa de hashes. (o_-) */
    public static String medidor() {
        // [DELTA] LUMINA PERF (2026-12-02): el motivo del reintento, desglosado. `reintentosGrilla`
        // solo cuenta ya las que esperan un CHUNK; las de "fuera de la altura del mundo" se declaran
        // vacias y su cuenta va aparte (`fueraDelMundo`).
        return "reintentosGrilla=" + reintentosSinDato
                + " fueraMundo=" + fueraDelMundo
                + " sembradas=" + sembradas
                + " podaHash=" + podasHash + " podaEntradas=" + podaEntradas;
    }

    /** [DELTA] S5-A3: el hash apuntado para una seccion (INDECIDIBLE si no se leyo). (o_-) */
    private static long hashApuntado(int sx, int sy, int sz) {
        return HASH_SECCION.get(net.minecraft.core.SectionPos.asLong(sx, sy, sz));
    }

    /** [DELTA] S5-A3: un bloque de esta seccion cambio => su hash apuntado ya no vale. (o_-) */
    private static void olvidarHash(int sx, int sy, int sz) {
        long k = net.minecraft.core.SectionPos.asLong(sx, sy, sz);
        long old = HASH_SECCION.get(k);
        if (old != OrganelliumFieldCache.HASH_INDECIDIBLE) {
            HASH_SECCION.remove(k);
            if (enCaja(sx, sy, sz)) {
                sinDatoCache++;
            }
        }
    }
    /** Cursor de la busqueda de secciones viejas (recorre las 256 posiciones de la caja). */
    private static int staleCursor;



    /**
     * [DELTA] LUMINA PERF (2026-12-03, corte 2): el techo de la recuperacion (las secciones que
     * ACABAN de entrar en la caja).
     *
     * <p>Estaba en 64 y cada una cuesta ~0,5 ms en frio (paleta + clasificacion de opacidad) => 32 ms
     * por frame, medido como `grilla` de 26-45 ms en 14 frames de la entrada. A 16 son ~8 ms. OJO con
     * la leccion de S5-A2: por debajo de 8/frame el anillo tardaba tanto que el cache de disco se
     * tiraba (`guardadas=1034, servidas=0`); con la rejilla en disco buena parte de la recuperacion
     * ya es una semilla de 6 us, pero se deja en 16 para no repetir aquel experimento.
     * `organellium.light.field.recoveryPerFrame`.</p>
     */
    private static final int RECUPERACION_POR_FRAME =
            Math.max(4, team.visceral.organellium.glue.config.OrganelliumFlags.getInt(
                    "organellium.light.field.recoveryPerFrame", 512));

    /**
     * [DELTA] LUMINA PERF (2026-12-21) **EL TECHO DE TIEMPO DE LA RECUPERACION, CON SUELO.**
     *
     * <p>MEDIDO al entrar al mundo (21-12): con 16/frame fijas, las 6.400 secciones que estaban sin
     * chunk cuando el rebuild paso a los 60 ms tardaban ~400 frames (3-4 s) en recuperarse cuando los
     * chunks llegaban. Subir el tope a 512 sin reloj violaria el presupuesto en las secciones caras
     * (0,5 ms), y poner un reloj sin suelo fue el experimento `t3-on` que dio 6 secciones/frame
     * (peor que 16). Aqui las dos cosas: al menos 16 por frame (lo de siempre) y hasta 512 mientras
     * quepan en `RECUPERACION_MS`. Las de aire/piedra uniforme cuestan O(1). (^o^)</p>
     */
    private static final float RECUPERACION_MS = Math.max(0.25f,
            team.visceral.organellium.glue.config.OrganelliumFlags.getFloat(
                    "organellium.light.field.recoveryMs", 3.0f));

    /**
     * [DELTA] LUMINA PERF (2026-12-03, corte 3) **EL ARRANQUE SE BARRE CON TECHO DE TIEMPO, NO DE
     * CUENTA, Y DESDE EL CENTRO.**
     *
     * <p>La historia de este numero, toda medida: (1) las 8.000 de golpe eran `pico=32,19 ms`; (2)
     * repartirlas en 8 tramos de 1.024 dio 93-279 ms (las secciones caras son las que YA tienen
     * chunk); (3) NO barrer y dejarlo a la recuperacion de 16/frame dio la partida del General:
     * `sinGrillaHornado=13.715` y la luz de una antorcha 5-10 s tarde. El reparto por CUENTA no
     * reparte el COSTE; el techo de TIEMPO si. Y se empieza por el CENTRO (la seccion del jugador y
     * su 3x3x3), que es donde el jugador pone la antorcha. `organellium.light.field.rebuildMs`.</p>
     */
    private static final float REBUILD_MS =
            Math.max(0.5f, team.visceral.organellium.glue.config.OrganelliumFlags.getFloat(
                    "organellium.light.field.rebuildMs", 3.0f));

    /** [DELTA] LUMINA PERF (2026-12-03): por donde va el `rebuildCompleto` (con vuelta desde el centro). */
    private static int rebuildCursorGran;



    private static long uploads;
    private static long missingSections;

    /**
     * [DELTA] LUMINA (2026-11-30): veces que un slot NO se certifico porque su rejilla era la de
     * cortesia (el chunk no estaba cargado). Es el contador del fantasma: si sube, este es el
     * numero de secciones que el horneado va a leer como AIRE. (x_x)
     */
    private static long certificadosSinDato;

    /**
     * [DELTA] LUMINA (2026-12-01): secciones refrescadas SIN chunk (rejilla de cortesia) que se dejan
     * SIN SELLO a proposito para reintentarlas. Si este numero sube sin parar y `estado::sinGrilla`
     * no baja, el mundo no tiene esos chunks (no es un bug del barrido). (x_x)
     */
    private static long reintentosSinDato;

    /**
     * [DELTA] LUMINA PERF (2026-12-02): secciones declaradas VACIAS por estar fuera de la altura del
     * mundo (arriba de 320 o abajo de -64). No se reintentan: ahi no hay nada y no va a haberlo.
     * (o_-)
     */
    private static long fueraDelMundo;

    /**
     * [DELTA] LUMINA PERF (2026-12-03): LA SEMILLA DEL DISCO, POR SLOT.
     *
     * <p>{@code true} = la rejilla de este slot vino del disco en esta vuelta, asi que la SIGUIENTE
     * vuelta del barrido tiene que releer el mundo y comparar (la verificacion). Sin este estado, el
     * disco se sembraria en cada vuelta y la rejilla de la sesion anterior no se corregiria nunca.</p>
     */
    private static final boolean[] SEMBRADO = new boolean[SLOTS];

    /** [DELTA] LUMINA PERF (2026-12-03): este slot ya tiene su rejilla escrita en disco en esta sesion. */
    private static final boolean[] ESCRITA = new boolean[SLOTS];

    /**
     * [DELTA] LUMINA PERF (2026-12-03): este slot YA se leyo en este movimiento de caja (del disco o
     * del mundo). Sin esto la semilla se repite en cada vuelta y el barrido alterna disco/mundo.
     */
    private static final boolean[] SABIDA = new boolean[SLOTS];

    /** [DELTA] LUMINA PERF (2026-12-03): semillas servidas del disco (contador de la telemetria). (o_-) */
    private static long sembradas;

    /**
     * [DELTA] LUMINA PERF (2026-12-03): LA COLA DE VERIFICACION.
     *
     * <p>Posiciones de la CAJA que se sembraron del disco y a las que hay que releer el mundo para
     * comprobar que la rejilla sigue siendo la de ahora. Se sirven ANTES del round-robin para que la
     * duda dure segundos y no medio minuto. (x_x)</p>
     */
    private static final int[] VERIF = new int[SLOTS];
    private static int verifHead;
    private static int verifCount;

    /**
     * [DELTA] LUMINA PERF (2026-12-03): cuantas semillas se verifican por frame.
     *
     * <p>MEDIDO en `fin-hot`: con el presupuesto de recuperacion (64/frame) la verificacion dejaba 13
     * frames de 30-43 ms, o sea el MISMO tiron solo que aplazado. A 4/frame son ~2 ms por frame y las
     * 8.000 caen en ~2 s. Flag: `organellium.light.field.verifyPerFrame`.</p>
     */
    private static final int VERIF_POR_FRAME =
            Math.max(1, team.visceral.organellium.glue.config.OrganelliumFlags.getInt(
                    "organellium.light.field.verifyPerFrame", 4));

    /**
     * [DELTA] LUMINA PERF (2026-12-03): si se puede tirar del disco en este momento.
     *
     * <p>Apagado durante el `rebuildCompleto` (8.000 secciones en un frame: sembrar ahi son 8.000
     * lecturas dentro del mismo frame) y encendido en el barrido con presupuesto. (x_x)</p>
     */
    private static boolean SEMBRAR = true;


    /**
     * [DELTA] LUMINA (2026-12-01): veces que el mapa de hashes se lleno y se PODARON las secciones
     * fuera de la caja en vez de vaciarlo entero.
     *
     * <p>Antes: al llegar a {@code SLOTS*2} entradas se hacia {@code clear()} => las 8.000 claves del
     * cache de disco del jugador se perdian DE GOLPE y todas sus consultas pasaban a indecidibles
     * (medido: {@code indecSello=558.993} y {@code hit=18,4 %} en la partida del 01-12). Andando, el
     * mapa se llenaba con las secciones que ya habian quedado atras y se vaciaba cada pocos minutos:
     * es el "vuelve a hornear todo al entrar". (x_x)</p>
     */
    private static long podasHash;

    /** Entradas que se tiraron en la ultima poda (0 = la poda no basto y hubo `clear`). (o_-) */
    private static int podaEntradas;

    /**
     * [DELTA] LUMINA (2026-11-30): secciones cuyo dato llego DESPUES de haber pedido horneado
     * (paso "no lo se -> lo se"). Cada una re-hornea su halo: es el contador que dice si el
     * "horneado a ciegas" existe y cuanto. (x_x)
     */
    private static long datosLlegaron;

    /** [DELTA] LUMINA (2026-11-30): las certificaciones que se NEGARON (ver `certificadosSinDato`). (x_x) */
    public static long certificadosSinDato() {
        return certificadosSinDato;
    }

    /**
     * [DELTA] LUMINA (2026-11-30): refrescos que encontraron la seccion SIN CHUNK (la rejilla de
     * cortesia). Es el denominador del fantasma: dice si el problema es "no hay chunk" o "no se
     * barrio". (x_x)
     */
    public static long faltantes() {
        return missingSections;
    }

    /** [DELTA] LUMINA (2026-11-30): los "no lo se -> lo se" del paso del dato tardio. (x_x) */
    public static long datosTardios() {
        return datosLlegaron;
    }

    /**
     * [DELTA] LUMINA (2026-11-30): <b>CUANDO UN TILE HORNEADO DEJA DE VALER.</b>
     *
     * <p>Dos motivos, y el segundo era el que faltaba: (1) el CONTENIDO cambio (una pared, una
     * explosion: cambia la oclusion); (2) el dato LLEGO despues de haberse pedido el horneado. El
     * caso (2) no se ve en el contenido -una seccion de AIRE pasa de ceros de cortesia a ceros de
     * verdad-, asi que comparando solo contenido el tile horneado a ciegas se quedaba para siempre,
     * con la luz que atraveso la piedra dentro. Gate: {@code CertificadoOcupacionTest}. (x_x)</p>
     */
    static boolean invalidaTile(boolean changed, boolean hayDato, boolean antesDato) {
        return changed || (hayDato && !antesDato);
    }

    /** [DELTA] (2026-11-14) Hay cambios en el staging que la GPU todavia no tiene. (o_-) */
    private static boolean subidaPendiente = true;

    // [DELTA] LUMINA PERF (2026-12-01) **LA VERSION DE LA GRILLA Y LOS CONTADORES DEL PICO.**
    //
    // POR QUE LA VERSION: `VoxelOccupancyTexture.upload` se llamaba EN CADA FRAME y subia 256 KB de
    // textura (512x128 palabras) aunque no hubiera cambiado un solo bit. Cada subida abre un command
    // buffer, transiciona el layout, copia al staging y registra sincronizacion: MEDIDO en el A/B
    // corto, `validez` (que incluye esta subida) vale 0,7-0,9 ms de media y 5-9,5 ms en el pico. Con
    // la version, la textura se sube SOLO cuando el contenido cambia.
    //
    // POR QUE LOS CONTADORES: el pico de la rejilla fue `grilla=40,32 ms` en un frame. Hay dos
    // explicaciones y NO son la misma: (a) ESPERA a un chunk que se esta generando, (b) VOLUMEN de
    // secciones escritas de golpe (64 viejas, o las 8.000 del rebuild completo). Estos numeros dicen
    // cual: cuantas secciones entraron en el bloque mas caro y cuanto tardo. (x_x)
    private static long versionGrilla = 1;
    private static long ventanaNs;
    private static long ventanaSecciones;
    private static long ventanaFrames;
    private static long picoNs;
    private static long picoSecciones;

    // [DELTA] LUMINA PERF (2026-12-01) **EL REINTENTO SIN FIN ES REAL, Y EL BACKOFF NO ES EL ARREGLO.**
    //
    // MEDIDO (q3-on8): `rejilla[secciones=64.0/frame pico=23.69ms@64]` y `chunks: pedidos=502510
    // ausentes=412840` => el **82 %** de las secciones pedidas no tienen chunk (la caja es de 32x32
    // columnas y el mundo solo tiene cargadas las de la vista). Esas 1.785 se escriben vacias, se
    // sellan como sin dato y vuelven a la cola en el frame siguiente: `viejas` nunca baja de 64 y el
    // regimen de 4 no se alcanza NUNCA. El pico de 23,69 ms es VOLUMEN, no espera.
    //
    // INTENTADO Y DESCARTADO CON NUMERO (q4-on8): una espera de 2 s por seccion antes de reintentar,
    // para que la cola se vaciara sola. Resultado: `listo=0 sinGrilla=8000` DURANTE TODA LA CORRIDA
    // (contra `listo=6141` del mismo brazo sin el cambio). El `rebuildCompleto` del arranque escribe
    // las 8.000 cuando el mundo aun no tiene chunks, todas entran en espera, y el barrido de
    // seguridad (4/frame) tarda 33 s en dar la vuelta: la caja se queda SIN OCLUSION (la luz
    // atravesaria las paredes) y el fps no mejora (162 contra 169). Un arranque que se rompe no se
    // paga con 0,5 ms.
    //
    // LO QUE HACE FALTA (siguiente intento, sin prisa): un bit por slot "su columna no esta cargada"
    // alimentado por el evento de carga de chunk, para que el presupuesto no cuente esas secciones
    // SIN que el arranque dependa de la espera. (x_x)

    /** Version del contenido de la grilla: cambia cuando cambia algun bit. (o_-) */
    public static long versionGrilla() {
        return versionGrilla;
    }

    // [DELTA] LUMINA PERF (2026-12-01) **LA GRILLA NO LLEVA TECHO DE TIEMPO, Y ESTA ES LA PRUEBA.**
    //
    // Se probo (t3-on) el mismo techo de 3 ms que si funciona en `SectionEmitters`, y salio al
    // reves: `horneado=46,44 ms` de media, frames de 128-566 ms y 183 frames en 9 s (contra 837
    // del brazo sin techo). El motivo es el ACOPLAMIENTO: el horneado saca de su cola toda seccion
    // cuya grilla no esta lista (`sinGrillaHornado`) y la reencola; si la grilla avanza mas despacio,
    // ese churn dura mas y el horneado se come el frame. Un techo en un PRODUCTOR del que depende otro
    // consumidor no reparte trabajo: lo atasca.
    //
    // Su pico normal es 1-2 ms (medido en t2-on: `grilla=2,07 ms`). El unico grande es el
    // `rebuildCompleto` del arranque (8.000 de golpe), que es UNA vez por mundo y por eso se queda.
    // El techo vive SOLO en los emisores. (x_x)

    private VoxelOccupancyBuffer() {
    }

    /**
     * Fija la caja centrada en la seccion dada. Si el origen cambio, marca sucio.
     *
     * @return {@code true} si la caja cambio
     */
    public static boolean ensureAnchor(int anchorSx, int anchorSy, int anchorSz) {
        int ox = anchorSx - BOX_X / 2;
        int oy = anchorSy - BOX_Y / 2;
        int oz = anchorSz - BOX_Z / 2;
        if (ox != originSx || oy != originSy || oz != originSz) {
            originSx = ox;
            originSy = oy;
            originSz = oz;
            dirty = true;
            // [DELTA] LUMINA PERF (2026-12-21): LA RECUPERACION SI EMPIEZA POR EL CENTRO. Su orden es
            // `SectionEmitters.ORDEN` y el cursor se reinicia al mover la caja: lo que rodea al
            // jugador es lo primero que se rellena cuando llegan los chunks (la luz de lo visible
            // deja de esperar a las 7.000 secciones de atras). (o_-)
            staleCursor = 0;
            // [DELTA] LUMINA (2026-12-01) **EL BARRIDO DE SEGURIDAD NO SE REINICIA.**
            //
            // Aqui estaba `rebuildCursor = 0`, y era la mitad del defecto del fantasma y de la luz que
            // "se queda atascada": el barrido round-robin avanza 4-8 secciones por frame sobre 8.000,
            // o sea 1.000-2.000 frames para dar una vuelta (33-66 s a 30 fps). El jugador cruza una
            // frontera de seccion cada 16 bloques (~3,7 s andando), asi que el cursor se ponia a cero
            // MUCHO antes de llegar al final: el barrido solo recorria las primeras ~400 posiciones de
            // la caja y las otras 7.600 no se releian NUNCA. Es el MISMO bug que `SectionEmitters`
            // documento y cerro en P6 ("EL BARRIDO NO SE REINICIA"). Sin reinicio, el anillo conserva
            // lo que sigue dentro y el cursor sigue donde iba. (x_x)
            return true;
        }
        return false;
    }

    public static int originSx() {
        return originSx;
    }

    public static int originSy() {
        return originSy;
    }

    public static int originSz() {
        return originSz;
    }

    /**
     * [DELTA] S5-V (2026-11-23): ¿el slot tiene la rejilla de ESTA seccion? Es la pregunta que
     * contesta {@link ValidezSlots} para la GPU: sin ella, un slot recien reciclado se lee como
     * "aire" y la luz (y el bloom) atraviesan el muro que todavia no se ha barrido. (o_-)
     */
    public static boolean slotAlDia(int rslot, int sx, int sy, int sz) {
        return rslot >= 0 && rslot < SLOTS
                && slotStamp[rslot] == SectionEmitters.sectionStamp(sx, sy, sz);
    }

    /**
     * [DELTA] S5-V4 (2026-11-23) <b>LA GRILLA DE ESTE SLOT, ?ES DATO DEL MUNDO O EL VACIO DE
     * CORTESIA?</b>
     *
     * <p>{@code refreshSection} manda la seccion VACIA cuando el chunk no esta cargado (perder
     * sombra es el error que se acepta y se diagnostica). Pero un consumidor que decide "?esto
     * tapa?" no puede confundir ese vacio con aire medido: es la misma politica que la mascara de
     * validez de la GPU, "un no lo se NO deja pasar luz". (x_x)</p>
     */
    public static boolean slotConDato(int rslot) {
        return rslot >= 0 && rslot < SLOTS && slotDato[rslot];
    }

    /**
     * El trabajo por frame: refresca {@code slotsPerFrame} slots (round-robin) y sube el buffer.
     *
     * <p><b>Por que incremental y ⊘"por evento"</b>: la version anterior subia la caja solo cuando el
     * jugador cambiaba de seccion, y eso deja la grilla VIEJA cuando cambia el mundo (poner un bloque,
     * romperlo, una explosion). Rehacerla entera de golpe son 256 x 4096 = 1,05M lecturas de bloque
     * (~7 ms): ⊘se puede por frame. Repartida en 4 slots/frame son ~16k lecturas (~0,1 ms), y la caja
     * entera se refresca en ~1 segundo a 60 fps. El mundo ⊘cambia mas rapido que eso.
     *
     * <p><b>Por que la subida SIEMPRE</b>: {@code recordCopyCmd} APPENDEA ({@code usedBytes += size}),
     * asi que sin {@code reset()} el buffer crece sin techo. 128 KB de memcpy son ~10 us contra un
     * frame de 16 ms = 0,06%. Es el mismo patron que el vendor en {@code LodCulling.prepareAabbFrame}.
     */
    public static void tick(LevelReader level, int anchorSx, int anchorSy, int anchorSz,
                            VkCommandBuffer cb, int slotsPerFrame) {
        // [DELTA] S5-V (2026-11-23): si la caja se movio, los slots que ahora representan otra
        // seccion dejan de ser validos (y los que siguen dentro conservan su bit). Una pasada de
        // 8.000 comparaciones, UNA vez por movimiento, no por frame. (⌒‿⌒)
        if (ensureAnchor(anchorSx, anchorSy, anchorSz)) {
            ValidezSlots.recalcular(originSx, originSy, originSz);
            // [DELTA] LUMINA PERF (2026-12-03): caja nueva => cada slot vuelve a ser candidato a UNA
            // semilla del disco (y a su verificacion). Son 3 memsets de 8 KB, una vez por movimiento.
            java.util.Arrays.fill(SABIDA, false);
            java.util.Arrays.fill(SEMBRADO, false);
            java.util.Arrays.fill(ESCRITA, false);
        }
        // [DELTA] LUMINA PERF (2026-12-01): cronometro del bloque y CUANTAS secciones entraron. El
        // pico de la rejilla (40,32 ms medidos) tiene dos explicaciones y no son la misma: espera al
        // chunk o volumen de secciones. Esto las separa sin adivinar. (x_x)
        long tBloque = System.nanoTime();
        int n = Math.max(1, Math.min(slotsPerFrame, SLOTS));
        int done = 0;
        boolean rebuildEnCurso = false;
        if (rebuildCompleto) {
            // [DELTA] P10b-2 (2026-11-18): el mundo es otro.
            //
            // [DELTA] LUMINA PERF (2026-12-03, corte 3) **SE BARRE, PERO CON TECHO DE TIEMPO Y
            // DESDE EL CENTRO.** Los tres intentos anteriores estan en el javadoc de `REBUILD_MS`:
            // de golpe (32 ms), por cuenta (93-279 ms) y no barrer (la luz 5-10 s tarde). Este
            // barre `REBUILD_MS` por frame empezando por la seccion del jugador y envolviendo con
            // modulo, asi que el 3x3x3 de alrededor (donde se pone la antorcha) queda listo en los
            // primeros frames y el resto de la caja se rellena sin un frame caro. Con el atajo de
            // las secciones uniformes (O(1)) la mayoria de las 8.000 son casi gratis. (^o^)
            long tRebuild = System.nanoTime();
            long presupuestoRebuild = (long) (REBUILD_MS * 1_000_000.0f);
            int centro = (BOX_X / 2) + BOX_X * ((BOX_Z / 2) + BOX_Z * (BOX_Y / 2));
            while (rebuildCursorGran < SLOTS) {
                int pos = (centro + rebuildCursorGran) % SLOTS;
                rebuildCursorGran++;
                writeSlot(level, pos);
                done++;
                if (System.nanoTime() - tRebuild > presupuestoRebuild) {
                    break;
                }
            }
            if (rebuildCursorGran >= SLOTS) {
                rebuildCompleto = false;
                rebuildCursorGran = 0;
            } else {
                // [DELTA] LUMINA PERF (2026-12-21): mientras el rebuild recorre la caja ENTERA no se
                // ejecutan la recuperacion ni el barrido de seguridad: esos dos volvian a escribir
                // las mismas posiciones (el sello todavia no se ponia) y sumaban su costo al pico de
                // entrada (medido: `rejilla pico=25,5 ms` en el arranque). (o_-)
                rebuildEnCurso = true;
            }
        }
        if (!rebuildEnCurso) {
        // [DELTA] P6 (2026-10-20): LAS SECCIONES VIEJAS PRIMERO (las que ENTRARON en la caja: su slot
        // del anillo tiene la grilla de la seccion que salio). Es lo que hace que la grilla (y por
        // tanto la SOMBRA de bloques) sea correcta en las secciones nuevas sin releer las 256.
        // El presupuesto DOBLE es solo durante la recuperacion (el regimen normal sigue en 4/frame).
        // [DELTA] S5-A2 (2026-11-22) **EL PRESUPUESTO DE RECUPERACION SE ADAPTA A CUANTAS FALTAN.**
        //
        // Cuando la caja se MUEVE (o se salta 19 secciones, como el `tp` de la escena `visita`) hay
        // 1024 slots viejos, y con 8 por frame el anillo tarda 128 frames (~4 s a 30 fps). En ese
        // hueco cada horneado pide la clave del cache con el halo sin sello: indecidible => se
        // hornea => el trabajo del DISCO se tira (medido: `guardadas=1034`, `servidas=0`).
        //
        // Con 64 por frame son 16 frames. El pico son 64 x 4096 lecturas (~130k, ~1 ms): el MISMO
        // peaje que `SectionEmitters.refreshStaleNow` ya declara y paga UNA vez por movimiento. En
        // regimen (nada viejo) esto sigue siendo n*2, exactamente como antes. (⌒‿⌒)
        int viejas = sinDatoFresco();
        int presupuestoViejas = Math.max(n * 2, Math.min(viejas, RECUPERACION_POR_FRAME));
        // [DELTA] LUMINA PERF (2026-12-01) **EL TECHO DE TIEMPO, CON SUELO DE 16.**
        //
        // Se probo (t3-on) un techo de 3 ms SIN suelo y el resultado fue 6 secciones/frame (peor que
        // las 16 de antes) y el horneado se atascaba esperando la rejilla. Ahora el techo solo corta
        // DESPUES de las 16 de siempre: las secciones de aire/piedra uniforme cuestan O(1) y el tope
        // de 512 se alcanza en < 1,5 ms; las caras conservan el ritmo viejo. (^o^)
        int minRec = Math.max(n * 2, 16);
        int hechasRec = 0;
        long tRec = System.nanoTime();
        long capRec = (long) (RECUPERACION_MS * 1_000_000.0f);
        while (done < presupuestoViejas) {
            if (hechasRec >= minRec && System.nanoTime() - tRec > capRec) {
                break;
            }
            int pos = nextStaleSlot();
            if (pos < 0) {
                break;
            }
            writeSlot(level, pos);
            done++;
            hechasRec++;
        }
        // El barrido de seguridad (los cambios del mundo que no pasan por un evento). Contador
        // propio: si la recuperacion llena su cupo, el cursor de seguridad tiene que seguir girando.
        int hechasSeguridadGrid = 0;
        while (hechasSeguridadGrid < n) {
            writeSlot(level, rebuildCursor);
            rebuildCursor = (rebuildCursor + 1) % SLOTS;
            done++;
            hechasSeguridadGrid++;
        }
        // [DELTA] LUMINA PERF (2026-12-03): LA VERIFICACION DE LAS SEMILLAS, CON SU PROPIO
        // PRESUPUESTO. 4 por frame (~2 ms) => las 8.000 en ~2 s sin un solo frame caro.
        verificarSembradas(level, VERIF_POR_FRAME);
        }   // fin de !rebuildEnCurso (o_-)
        // [DELTA] LUMINA PERF (2026-12-03): el disco va por detras, con tope propio (2 columnas de
        // 24 KB por frame). Se hace AQUI porque este es el tick que corre una vez por frame.
        GridCache.flush();
        // [DELTA] LUMINA PERF (2026-12-01): se cierra la ventana del bloque. `done` = secciones
        // escritas en ESTE frame (4 de regimen, hasta 64 de recuperacion, 8.000 el rebuild completo).
        long dtBloque = System.nanoTime() - tBloque;
        ventanaNs += dtBloque;
        ventanaSecciones += done;
        ventanaFrames++;
        if (dtBloque > picoNs) {
            picoNs = dtBloque;
            picoSecciones = done;
        }
        if (cb != null) {
            // [DELTA] (2026-11-14) LA SUBIDA ES BAJO DEMANDA. Antes se copiaban 128 KB CADA FRAME
            // aunque no hubiera cambiado nada (~8 MB/s de memcpy para escribir lo mismo). Ahora solo
            // se copia cuando un slot cambio de verdad (`refreshSection` lo marca). OJO con el
            // motivo por el que estaba: `recordCopyCmd` APPENDEA (`usedBytes += size`), asi que sin
            // `reset()` el buffer crece sin techo; al saltarse las dos llamadas juntas, no hay nada
            // que resetear ni que apendea. (o_-)
            if (subidaPendiente) {
                buffer().reset();
                buffer().recordCopyCmd(staging());
                subidaPendiente = false;
                uploads++;
            }
        }
        // [DELTA] LUMINA PERF (2026-12-01) **EL CENSO DE LAS COLUMNAS: ¿HAY MUNDO DEBAJO DE LA CAJA?**
        //
        // MEDIDO con los contadores por consumidor (`q-chunks`): el 71 % de los pedidos del barrido de
        // la rejilla vuelven SIN chunk, y el brazo con el campo encendido no aguanta una sesion de
        // 40 s mientras el apagado hace 39 s a 385 fps. Antes de arreglar la politica de reintento hay
        // que saber si la caja esta sobre terreno sin cargar (un defecto de TAMANO) o si pedimos mal
        // (un defecto de POLITICA). Son arreglos distintos y este numero los separa: cuantas de las
        // 400 columnas de la caja tienen chunk AHORA MISMO. (x_x)
        long ahoraCenso = System.nanoTime();
        // [DELTA] LUMINA PERF (2026-12-21): 500 ms en vez de 1 s. Al entrar al mundo los chunks
        // llegan durante 2-3 s y el censo es lo que quita del barrido las columnas que aun no
        // existen: con 1 s las columnas recien cargadas esperaban hasta medio segundo de mas.
        // Son 400 `hasChunk` por refresco (nanosegundos, no un frame). (o_-)
        if (ahoraCenso - censoNs > 100_000_000L) {
            censoNs = ahoraCenso;
            refrescarCenso(level);
        }
    }

    /** El ultimo censo de columnas de la caja ("columnas=presentes/400"). (o_-) */
    public static String censoColumnas() {
        return censoCols;
    }

    private static final int COLS = BOX_X * BOX_Z;
    private static final boolean[] COL_HAY = new boolean[COLS];
    private static boolean censoListo;
    private static long saltadosSinMundo;
    private static String censoCols = "columnas=?";
    private static long censoNs;

    /**
     * [DELTA] LUMINA PERF (2026-12-01) **EL CENSO DE LAS COLUMNAS, Y PARA QUE SIRVE.**
     *
     * <p>MEDIDO (`censo`, mundo congelado): `columnas=303/400`. La caja es un CUADRADO de 20x20
     * columnas y el mundo cargado es un CIRCULO (la distancia de vista del servidor integrado, 10
     * chunks) => las esquinas del cuadrado NO tienen mundo. 303/400 = 76 %, que es pi/4: la firma
     * geometrica del defecto.</p>
     *
     * <p>Y esas esquinas sin mundo se reintentaban PARA SIEMPRE: su sello queda invalido, el barrido
     * las vuelve a pedir, `hasChunk` dice que no, y vuelta a empezar. MEDIDO con los contadores por
     * consumidor: el 71 % de los 25.042 pedidos del barrido de la rejilla iban a parar a columnas sin
     * chunk, y ese es el presupuesto que le falta al resto de la caja. Con la caja en ese estado el
     * brazo con el campo encendido no aguanta una sesion de 40 s (el apagado hace 39 s a 385 fps).</p>
     *
     * <p>Este censo cuesta 400 `hasChunk` cada 1 s (nada) y es la unica fuente de "esta columna tiene
     * mundo": el barrido lo consulta antes de gastar un intento. (x_x)</p>
     */
    private static void refrescarCenso(LevelReader level) {
        if (originSx == Integer.MIN_VALUE || !(level instanceof net.minecraft.world.level.Level lvl)) {
            censoListo = false;
            censoCols = "columnas=?";
            return;
        }
        net.minecraft.world.level.chunk.ChunkSource src = lvl.getChunkSource();
        int hay = 0;
        for (int x = 0; x < BOX_X; x++) {
            for (int z = 0; z < BOX_Z; z++) {
                boolean h = src.hasChunk(originSx + x, originSz + z);
                COL_HAY[z * BOX_X + x] = h;
                if (h) {
                    hay++;
                }
            }
        }
        censoListo = true;
        censoCols = "columnas=" + hay + "/" + COLS + " saltados=" + saltadosSinMundo;
    }

    /** [DELTA] LUMINA PERF (2026-12-21): el censo de columnas para `SectionEmitters.nextStaleSlot`. (o_-) */
    static boolean columnaConMundoCaja(int x, int z) {
        return columnaConMundo(x, z);
    }

    /** La columna de esa posicion de caja tiene mundo (y si no lo sabemos, se deja pasar). (o_-) */
    private static boolean columnaConMundo(int x, int z) {
        if (!censoListo) {
            return true;                       // sin censo todavia: no se filtra nada
        }
        return COL_HAY[z * BOX_X + x];
    }

    /**
     * [DELTA] P6 (2026-10-20): LA SIGUIENTE SECCION VIEJA de la caja (-1 si no hay).
     *
     * <p>"Vieja" = su slot del anillo tiene la grilla de otra seccion de mundo.
     */
    /**
     * [DELTA] S5-A2 (2026-11-22) <b>CUANTAS SECCIONES DE LA CAJA NO TIENEN DATO FRESCO.</b>
     *
     * <p>Lo pide el CACHE: su clave es el hash del HALO, y mientras el slot de una seccion tenga el
     * contenido de OTRA, ese hash es indecidible y la consulta no puede decidir. MEDIDO en la escena
     * `visita` (una sola sesion): la caja se guarda entera (`guardadas=1034`) y al volver
     * `servidas=0`, porque los horneados del regreso llegan ANTES que el refresco del anillo (4-8
     * slots por frame son 128 frames para 1024). (x_x)</p>
     */
    /**
     * [DELTA] S5-A2: el predicado de UNA seccion que usa el hash del cache: su slot es suyo Y su
     * contenido es del mundo (no la seccion vacia de cortesia). Separarlo de `sectionHash` es lo que
     * permite CONTAR por que un halo es indecidible. (o_-)
     */
    public static boolean selloYdato(int sx, int sy, int sz) {
        // [DELTA] S5-A3: "tiene dato" es "su hash de contenido esta apuntado". El sello del slot ya
        // no decide: un anillo reasignado no borra lo que la seccion TIENE. (⌒‿⌒)
        return hashApuntado(sx, sy, sz) != OrganelliumFieldCache.HASH_INDECIDIBLE;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-20): MAPA posicion-de-caja -> slot/stamp/clave precalculado por
     * origen. Medido con JFR en el A/B vs Sodium: `sinDatoFresco`/`nextStaleSlot`/`countStale`
     * hacian `pos % BOX_X`, `ringSlot` (3 floorMod) y `sectionStamp` 8.000 veces por frame; eso
     * era ~10 % de las muestras del Render thread. Se recalcula UNA vez por movimiento de caja. (o_-)
     */
    private static final long[] MAPA_KEY = new long[SLOTS];
    private static final int[] MAPA_RSLOT = new int[SLOTS];
    private static final long[] MAPA_STAMP = new long[SLOTS];
    private static int mapaOx = Integer.MIN_VALUE;
    private static int mapaOy;
    private static int mapaOz;

    static void asegurarMapaPos(int ox, int oy, int oz) {
        if (mapaOx == ox && mapaOy == oy && mapaOz == oz) {
            return;
        }
        for (int pos = 0; pos < SLOTS; pos++) {
            int x = pos % BOX_X;
            int rest = pos / BOX_X;
            int z = rest % BOX_Z;
            int y = rest / BOX_Z;
            int sx = ox + x;
            int sy = oy + y;
            int sz = oz + z;
            MAPA_RSLOT[pos] = ringSlot(sx, sy, sz);
            MAPA_STAMP[pos] = SectionEmitters.sectionStamp(sx, sy, sz);
            MAPA_KEY[pos] = net.minecraft.core.SectionPos.asLong(sx, sy, sz);
        }
        // [DELTA] LUMINA PERF (2026-12-20): el recuento de "sin hash" se mantiene INCREMENTAL
        // (`recordarHash`/`olvidarHash`) y solo se rehace aqui, al mover la caja: antes se hacia un
        // barrido de 8.000 consultas al mapa en CADA frame. (o_-)
        int sin = 0;
        for (int pos = 0; pos < SLOTS; pos++) {
            if (HASH_SECCION.get(MAPA_KEY[pos]) == OrganelliumFieldCache.HASH_INDECIDIBLE) {
                sin++;
            }
        }
        sinDatoCache = sin;
        mapaOx = ox;
        mapaOy = oy;
        mapaOz = oz;
    }

    private static int sinDatoCache = SLOTS;

    static int mapaRslot(int pos) {
        return MAPA_RSLOT[pos];
    }

    static long mapaStamp(int pos) {
        return MAPA_STAMP[pos];
    }

    static long mapaKey(int pos) {
        return MAPA_KEY[pos];
    }

    public static int sinDatoFresco() {
        if (originSx == Integer.MIN_VALUE) {
            return SLOTS;
        }
        asegurarMapaPos(originSx, originSy, originSz);
        // [DELTA] LUMINA PERF (2026-12-20): incrementa en `recordarHash`/`olvidarHash` y se rehace
        // solo al mover la caja (`asegurarMapaPos`). Antes: 8.000 `get` al mapa por frame. (o_-)
        return sinDatoCache;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-03): relee hasta `tope` secciones sembradas del disco y las
     * compara con el mundo (el camino normal marca sucio si cambiaron). Presupuesto PROPIO: no corre
     * prisa, porque el dato ya se esta mostrando.
     */
    private static void verificarSembradas(LevelReader level, int tope) {
        int hechas = 0;
        while (hechas < tope && verifCount > 0) {
            int pos = VERIF[verifHead];
            verifHead = (verifHead + 1) % VERIF.length;
            verifCount--;
            if (pos < 0 || pos >= SLOTS) {
                continue;
            }
            int x = pos % BOX_X;
            int rest = pos / BOX_X;
            int z = rest % BOX_Z;
            int y = rest / BOX_Z;
            int rslot = ringSlot(originSx + x, originSy + y, originSz + z);
            if (!SEMBRADO[rslot]) {
                continue;                  // la caja se movio o ya se releyo: esta entrada no aplica
            }
            writeSlot(level, pos);
            hechas++;
        }
    }

    private static int nextStaleSlot() {
        if (originSx == Integer.MIN_VALUE) {
            return -1;
        }
        // [DELTA] LUMINA PERF (2026-12-03) **LA VERIFICACION NO VA POR AQUI: TIENE SU PROPIO
        // PRESUPUESTO (ver `verificarSembradas`).** MEDIDO en `fin-hot`: servirla con el presupuesto
        // de recuperacion (64/frame) dejaba 13 frames de 30-43 ms, o sea el MISMO tiron de antes,
        // solo que con el trabajo aplazado un frame. La verificacion no corre prisa (el dato ya se
        // esta mostrando, viene del disco): se hace a 4 por frame y no se ve. (x_x)
        asegurarMapaPos(originSx, originSy, originSz);
        // [DELTA] LUMINA PERF (2026-12-21): EL CURSOR AVANZA EN CADA POSICION EXAMINADA.
        //
        // Antes solo avanzaba cuando devolvia una seccion vieja (`continue` dejo el cursor clavado
        // en el primer hueco sin mundo): con 6.500 secciones fuera de las columnas cargadas, cada
        // llamada volvia a recorrerlas todas desde el principio => O(8000) por seccion recuperada.
        // Ahora es un barrido circular: cada posicion se mira UNA vez por vuelta y las columnas sin
        // mundo no se reevaluan hasta la siguiente. (^o^)
        for (int i = 0; i < SLOTS; i++) {
            // [DELTA] LUMINA PERF (2026-12-21): ORDEN CENTRO-AFUERA (el mismo de los emisores).
            // Con el barrido en orden de indice, las secciones del jugador podian ser las ultimas en
            // llegar cuando los chunks aparecen => el horneado las saltaba (`sinGrillaHornado`) y la
            // luz de lo que se ve tardaba segundos. (^o^)
            int pos = SectionEmitters.ORDEN[staleCursor];
            staleCursor = staleCursor + 1;
            if (staleCursor >= SLOTS) {
                staleCursor = 0;
            }
            int rslot = MAPA_RSLOT[pos];
            if (slotStamp[rslot] != MAPA_STAMP[pos]) {
                // [DELTA] LUMINA PERF (2026-12-01): **SI LA COLUMNA NO TIENE MUNDO, NO SE GASTA UN
                // INTENTO.** MEDIDO: las esquinas del cuadrado de la caja caen fuera del circulo de
                // chunks cargados (303/400 columnas), y ahi el barrido gastaba el 71 % de sus 25.042
                // peticiones: pedir `hasChunk` y `getChunk` de una seccion que no puede tener dato,
                // una y otra vez, porque su sello se queda invalido para siempre. Aqui se salta con
                // una consulta al censo (un boolean, coste cero) y el presupuesto se queda para las
                // secciones que SI pueden hornearse. (x_x)
                int x = pos % BOX_X;
                int z = (pos / BOX_X) % BOX_Z;
                if (!columnaConMundo(x, z)) {
                    saltadosSinMundo++;
                    continue;
                }
                return pos;
            }
        }
        return -1;
    }

    /**
     * [DELTA] F0 (2026-10-19): EL ANILLO. El slot del atlas (y de esta grilla) de una seccion de MUNDO.
     *
     * <p>POR QUE UN ANILLO Y NO LA POSICION EN LA CAJA: con la posicion en la caja, mover la caja
     * cambiaba el slot de TODAS las secciones =&gt; habia que re-hornear las 256 (0,53 s medidos) y
     * durante ese tiempo el atlas describia OTRA seccion =&gt; "la luz fluctua" y "se filtra luz cerca
     * mio" (los dos reportes del General). Con el anillo, el slot es una funcion de la seccion de
     * MUNDO: al mover la caja, las secciones que siguen dentro conservan su slot (y su luz) y solo
     * hay que re-hornear la columna que entra.
     *
     * <p>LAS MASCARAS EXIGEN QUE LAS CAJAS SEAN POTENCIAS DE 2 (hoy 8/4/8). En Java el {@code &} sobre
     * int funciona igual para negativos (two's complement) y en GLSL tambien =&gt; las dos formulas
     * coinciden (espejo: `orgRingSlot` del include y del compute).
     *
     * <p>El orden es el mismo que el de la caja (y = el mas significantemente lento): el slot del
     * atlas es {@code ((sy * BOX_Z) + sz) * BOX_X + sx}, o sea el MISMO numero que antes, solo que
     * ahora con la seccion de MUNDO en vez de la posicion dentro de la caja.
     */
    public static int ringSlot(int sx, int sy, int sz) {
        // [DELTA] S5-L128: LA CAJA YA NO ES POTENCIA DE DOS (20), asi que el anillo NO se puede
        // despejar con `& (BOX-1)`: con 20 ese AND COLISIONA (dos secciones a 20 de distancia caen en
        // el mismo tile y la luz sale de otro sitio). Se usa floorMod, que da 0..BOX-1 tambien para
        // secciones NEGATIVAS (el `%` de Java truncaria hacia cero). ESPEJO exacto de `orgRingSlot`
        // (`organellium_atlas.glsl` / `organellium_field.glsl`). (x_x)
        return ((Math.floorMod(sy, BOX_Y) * BOX_Z) + Math.floorMod(sz, BOX_Z)) * BOX_X
                + Math.floorMod(sx, BOX_X);
    }

    /**
     * Escribe un slot del staging desde la grilla de CPU.
     *
     * <p>[DELTA] F0 (2026-10-19): el `slot` es la POSICION DENTRO DE LA CAJA (la de siempre: el cursor
     * recorre las 256), pero el dato se ESCRIBE en el slot del ANILLO de la seccion de MUNDO que
     * corresponde. El mapeo (posicion en la caja -&gt; seccion de mundo -&gt; anillo) es el del shader.
     */
    private static void writeSlot(LevelReader level, int slot) {
        int x = slot % BOX_X;
        int rest = slot / BOX_X;
        int z = rest % BOX_Z;
        int y = rest / BOX_Z;
        // [DELTA] 2026-10-19: el trabajo real esta en `refreshSection` (que invalida la cache antes de
        // copiar: sin eso el barrido comparaba contra una copia VIEJA y NUNCA detectaba un cambio del
        // mundo => la grilla se congelaba => "la luz atraviesa las paredes", no un segundo: para
        // siempre). El costo es el que ya estaba PRESUPUESTADO en el encabezado de `tick` (16k
        // lecturas de bloque por frame, ~0,1 ms).
        //
        // [DELTA] P8 (2026-10-21): el barrido USA LA CACHE (no invalida): la cache esta al dia
        // (la invalida el cambio de bloque, que es el unico que puede ensuciarla) => el barrido no
        // relee el mundo => el costo del barrido es el de antes (copiar 128 ints por seccion).
        refreshSection(level, originSx + x, originSy + y, originSz + z, false);
    }

    /**
     * [DELTA] 2026-10-19: REFRESCA UNA SECCION DE MUNDO EN EL STAGING, AL INSTANTE.
     *
     * <p>POR QUE HACE FALTA (el bug de "la luz atraviesa las paredes"): la grilla se refrescaba con
     * un barrido de 4 secciones por frame (=> ~1 s para dar la vuelta) y, ADEMAS, la copia venia de
     * una CACHE por seccion que NUNCA se invalidaba => la grilla no reflejaba un cambio de bloque
     * NUNCA (ni en un segundo, ni en un minuto). Con este metodo, el cambio de bloque se refleja en
     * el MISMO frame.
     *
     * <p>POR QUE LA SECCION ENTERA Y NO UN BIT: el staging esta indexado por el ANILLO de la seccion
     * de mundo, y el anillo tiene periodo BOX => un slot del anillo lo ocupa UNA seccion de la caja.
     * Cuando la caja se mueve, el slot del anillo de la seccion que entra todavia tiene los datos de
     * la que sale => parchear UN bit ahi mezclaria dos secciones. La seccion entera no tiene ese
     * problema (y son 4096 lecturas, ~0,1 ms: un cambio de bloque es un evento RARO).
     *
     * <p>EL ESPEJO: el staging es lo que lee el shader (subida por `vkCmdCopyBuffer`) Y lo que lee el
     * espejo de CPU (`solidRel`) => los dos lados ven el mismo dato sin ningun paso intermedio.
     *
     * @param invalidateCache {@code true} = la cache de CPU de esta seccion se invalida ANTES de
     *        copiar (=> se relee el mundo: es lo que hace falta cuando el mundo cambio). {@code false}
     *        = se copia desde la cache (BARATO: no relee el mundo). El barrido de seguridad usa
     *        {@code false} (la cache esta al dia: la invalida el cambio de bloque) => sin el, el
     *        barrido releeria 4-8 secciones x 4096 bloques POR FRAME (~1-2 ms) para nada.
     */
    public static void refreshSection(LevelReader level, int wx, int wy, int wz, boolean invalidateCache) {
        refreshCalls++;
        if (originSx == Integer.MIN_VALUE) {
            return;                           // la caja todavia no existe
        }
        int rx = wx - originSx;
        int ry = wy - originSy;
        int rz = wz - originSz;
        if (rx < 0 || rx >= BOX_X || ry < 0 || ry >= BOX_Y || rz < 0 || rz >= BOX_Z) {
            return;                           // fuera de la caja: sin dato (y la luz no la cubre)
        }
        // [DELTA] 2026-10-19: SE INVALIDA LA CACHE ANTES DE COPIAR. Sin esto la copia venia de una
        // version VIEJA de la seccion (la cache por seccion no se invalidaba nunca) => la grilla se
        // congelaba con lo que habia la primera vez que se vio cada seccion.
        //
        // [DELTA] P8 (2026-10-21): OJO CON LAS COORDENADAS. `wx,wy,wz` son de SECCION (esta clase
        // trabaja en secciones) => hay que llamar a `invalidateSection` (que NO convierte). La
        // version anterior llamaba a `invalidate(x,y,z)` (que espera BLOQUES y hace
        // `blockToSectionCoord` por dentro) => invalidaba la seccion 16x16x16 bloques mas alla =>
        // la cache real NUNCA se invalidaba => el bloque nuevo del jugador NUNCA entraba en la
        // grilla => LA LUZ LO ATRAVESABA (y la dinamica tambien: comparten el march).
        if (invalidateCache) {
            VoxelOccupancy.invalidateSection(wx, wy, wz);
            olvidarHash(wx, wy, wz);       // [DELTA] S5-A3: su hash apuntado ya no vale (o_-)
        }
        // [DELTA] LUMINA PERF (2026-12-03) **LA REJILLA SE SIEMBRA DEL DISCO, Y SE VERIFICA DESPUES.**
        //
        // MEDIDO: barrer una seccion EN FRIO cuesta ~0,5 ms (4.096 lecturas de paleta + la
        // clasificacion de opacidad por estado); leer su rejilla del disco cuesta una lectura de 1 KB.
        // Al entrar al mundo se barren las 8.000 => ~4 s de CPU a empujones. Con la semilla, la
        // primera vuelta lee el disco y la SIGUIENTE relee el mundo y compara (ver `pedirVerificacion`),
        // asi que una rejilla vieja de la sesion anterior se corrige sola en una vuelta del barrido.
        //
        // OJO: sembrar NO llena la cache en RAM (`VoxelOccupancy.SECTIONS`) a proposito: la proxima
        // vuelta TIENE que leer el mundo, que es la verificacion. Si se llenara, no se verificaria
        // nunca. (x_x)
        final int rslotSiembra = ringSlot(wx, wy, wz);
        final int estadoRejilla;
        final boolean sembrada;
        // [DELTA] LUMINA PERF (2026-12-03) **LA SEMILLA ES UNA VEZ POR SECCION Y MOVIMIENTO.**
        //
        // MEDIDO (`fin-cold`): con las marcas de antes, una seccion leida del MUNDO volvia a
        // sembrarse del disco en la vuelta siguiente (la marca solo decia "la ultima vez vino del
        // disco"), asi que el barrido alternaba disco/mundo PARA SIEMPRE: 17.651 semillas en una
        // corrida con el cache vacio y lecturas de disco en regimen. Ahora `SABIDA` dice "esta seccion
        // ya se leyo (del disco o del mundo) en este movimiento de caja": la semilla ocurre UNA vez y
        // despues manda la cache en RAM. (x_x)
        if (!invalidateCache && !SABIDA[rslotSiembra] && !SEMBRADO[rslotSiembra] && SEMBRAR) {
            int[] desdeDisco = GridCache.cargar(wx, wy, wz);
            if (desdeDisco != null) {
                System.arraycopy(desdeDisco, 0, SCRATCH, 0, SCRATCH.length);
                estadoRejilla = VoxelOccupancy.REJILLA_DATO;
                sembrada = true;
                sembradas++;
                GridCache.pedirVerificacion();
                // Y a la cola de verificacion, para que la relectura no espere al round-robin.
                if (verifCount < VERIF.length) {
                    VERIF[(verifHead + verifCount) % VERIF.length] =
                            rx + BOX_X * (rz + BOX_Z * ry);
                    verifCount++;
                }
            } else {
                estadoRejilla = VoxelOccupancy.copySection32Estado(level, wx, wy, wz, SCRATCH);
                sembrada = false;
            }
        } else {
            estadoRejilla = VoxelOccupancy.copySection32Estado(level, wx, wy, wz, SCRATCH);
            sembrada = false;
        }
        SEMBRADO[rslotSiembra] = sembrada;      // la proxima vuelta del barrido sera la verificacion
        SABIDA[rslotSiembra] = true;            // ya se leyo: no se vuelve a sembrar en este movimiento
        // [DELTA] LUMINA PERF (2026-12-02) **"FUERA DEL MUNDO" ES UN DATO, NO UNA DUDA.**
        //
        // MEDIDO en la entrada al mundo (02-12): `reintentosGrilla=489.557` en 30 s y 4-8 ms por
        // frame de barrido. La mitad de esas secciones estaban POR ENCIMA (o por debajo) de la altura
        // del mundo: no hay chunk que esperar, no hay bloque que leer y no hay futuro en el que
        // contesten. Se declaran VACIAS (rejilla a cero, sello puesto, hash de ceros) y el barrido no
        // las vuelve a mirar. Solo `SIN_CHUNK` se reintenta. (x_x)
        final boolean hayDato = estadoRejilla != VoxelOccupancy.REJILLA_SIN_CHUNK;
        if (estadoRejilla == VoxelOccupancy.REJILLA_FUERA) {
            fueraDelMundo++;
        }
        // [DELTA] LUMINA PERF (2026-12-01): una seccion sin chunk entra en ESPERA (2 s) en vez de
        // volver a la cola en el frame siguiente. Sin esto la caja (32x32 columnas) reintenta para
        // siempre las que estan fuera de la vista y el presupuesto de recuperacion se queda en 64
        // por frame (medido: 82 % de pedidos sin chunk). (x_x)
        if (!hayDato) {
            // Chunk ⊘cargado: se manda la seccion VACIA, ⊘se deja el contenido anterior. Motivo:
            // dejar lo anterior pone bloques fantasma de otro lado del mundo; el vacio solo pierde
            // sombra, que es el error que se ve y se puede diagnosticar.
            missingSections++;
            Arrays.fill(SCRATCH, 0);
        }
        // [DELTA] C3 (2026-10-19): DETECCION DE CAMBIO -> el CAMPO se re-hornea SOLO si la solidez
        // cambio. Importa aunque no haya ningun emisor nuevo: una pared nueva cambia las SOMBRAS (es
        // el termino de oclusion del horneado). Se compara contra el staging, que ES el estado
        // anterior. [DELTA] F0: la comparacion es contra el slot del ANILLO.
        int base = ringSlot(wx, wy, wz) * INTS_PER_SLOT;
        boolean changed = false;
        for (int i = 0; i < INTS_PER_SLOT; i++) {
            if (STAGING.get(base + i) != SCRATCH[i]) {
                changed = true;
                break;
            }
        }
        STAGING.position(base);
        STAGING.put(SCRATCH);
        // [DELTA] LUMINA PERF (2026-12-03): SI LA REJILLA SE LEYO DEL MUNDO, SE GUARDA.
        //
        // Solo cuando NO vino del disco (si vino, ya esta igual o la verificacion lo dira) y solo si
        // cambio o es la primera vez de la sesion para ese slot: reescribir 8.000 ficheros por vuelta
        // del barrido seria mover 8 MB cada 2 s para nada. La escritura va encolada y con tope de 4
        // por frame (`GridCache.flush`). (o_-)
        if (!sembrada && estadoRejilla == VoxelOccupancy.REJILLA_DATO
                && (changed || !ESCRITA[rslotSiembra])) {
            GridCache.guardar(wx, wy, wz, SCRATCH);
            ESCRITA[rslotSiembra] = true;
        }
        // [DELTA] P6 (2026-10-20): EL SELLO. Este slot del anillo tiene ahora la grilla de ESTA
        // seccion de mundo => el barrido no la tiene que volver a leer (hasta que la caja se mueva y
        // otra seccion le robe el slot).
        int rslotRefresh = ringSlot(wx, wy, wz);
        // [DELTA] LUMINA (2026-12-01) **UN SELLO SOLO SE PONE CON DATO.**
        //
        // Aqui se ponia SIEMPRE, tambien cuando el chunk no estaba cargado (arriba se rellena la
        // rejilla a CERO porque dejar la anterior inventa bloques de otro sitio). Consecuencia medida
        // en la partida del 01-12 (`run-client.log`, 12:53:34): `certificadosSinDato=59.883`,
        // `estado: listo=18 sinGrilla=7982 de 8000` y `sinGrillaHornado=46684` secciones sacadas de la
        // cola del horneado. El sello decia "esta seccion esta al dia" con una rejilla de CERO, y
        // `nextStaleSlot` no la volvia a mirar: la unica via de reintento era el round-robin cuyo
        // cursor se reiniciaba en cada movimiento de caja. O sea: una seccion vista antes de que
        // cargara su chunk se quedaba SIN GRILLA (y por tanto sin luz propia) hasta que la caja se
        // moviera lo suficiente, que andando es nunca.
        //
        // Es el arreglo que `SectionEmitters.writeSlot` ya tenia desde S5-V41 (landmine 229): sin
        // chunk NO se sella, y el barrido la reintenta cada vuelta hasta que el chunk llega. El coste
        // es una lectura fallida de `getChunk` por vuelta y por seccion pendiente, no un frame. (x_x)
        final boolean antesDato = slotDato[rslotRefresh];
        if (hayDato) {
            slotStamp[rslotRefresh] = SectionEmitters.sectionStamp(wx, wy, wz);
        } else {
            slotStamp[rslotRefresh] = SectionEmitters.SELLO_INVALIDO;
            reintentosSinDato++;
        }
        // [DELTA] S5-V (2026-11-23): este slot tiene la rejilla de SU seccion => la oclusion puede
        // fiarse de el. Hasta este instante el shader lo trataba como opaco ("no lo se"). (o_-)
        //
        // [DELTA] LUMINA (2026-11-30) **UN "NO LO SE" NO SE CERTIFICA, Y ESTE BIT LO HACIA.**
        //
        // El bit se ponia SIEMPRE, tambien cuando el chunk no estaba cargado (arriba se rellena la
        // rejilla A CERO en ese caso). Resultado: la GPU recibia "fiate de esta rejilla" con una
        // rejilla vacia dentro, que el horneado lee como AIRE => la luz de un emisor bajo tierra
        // ATRAVIESA la piedra y aparece en la superficie (el reporte del General: "un monton de
        // luces donde no hay fuentes", en superficie). Y el mismo slot estaba en DOS verdades
        // distintas: `ValidezSlots.recalcular` lo apagaba (`tieneOcupacion` exige `slotConDato`) y
        // esta funcion lo encendia acto seguido. Ahora la unica verdad es `hayDato`, que es
        // exactamente la que ya usaba `EstadoSeccion`. (x_x)
        if (EstadoSeccion.certificaOcupacion(hayDato)) {
            ValidezSlots.marcar(rslotRefresh, ValidezSlots.BIT_OCUPACION);
        } else {
            ValidezSlots.limpiar(rslotRefresh, ValidezSlots.BIT_OCUPACION);
            certificadosSinDato++;
        }
        // [DELTA] S4-terdecies: y si el contenido es REAL (el chunk estaba cargado). Sin esto la
        // clave del cache no distingue "aire" de "no se" y sale uniforme para medio mundo. (x_x)
        //
        // [DELTA] LUMINA (2026-11-30) **EL DATO QUE LLEGA TARDE TIENE QUE TIRAR EL TILE VIEJO.** Un
        // tile horneado mientras la rejilla NO se sabia (los ceros de cortesia) lleva luz que
        // atraveso la piedra, y NO se rehacia nunca: el re-horneo de `changed` compara CONTENIDO, y
        // "ceros -> ceros" no es un cambio (el chunk que llega con AIRE deja el staging igual). MEDIDO
        // en la escena `fantasma1`: `nivel=7` y `luma=0.093` a UN bloque por encima de una losa
        // sellada de dos bloques, con la unica antorcha DENTRO. Por eso el paso "no lo se -> lo se"
        // marca sucio el halo igual que un cambio de solidez. (x_x)
        // [DELTA] LUMINA (2026-12-01): `antesDato` se lee ARRIBA, junto al sello: es la misma pregunta
        // y las dos tienen que ver el valor anterior al `slotDato[rslot] = hayDato` de la linea de
        // abajo. (o_-)
        slotDato[rslotRefresh] = hayDato;
        if (hayDato && !antesDato) {
            datosLlegaron++;
        }
        // [DELTA] S5-A3: el hash de CONTENIDO de la seccion, por coordenada (sobrevive al anillo).
        // Sin dato no se apunta: "no se" no es "aire". (x_x)
        long hashContenido = OrganelliumFieldCache.HASH_INDECIDIBLE;
        if (hayDato) {
            hashContenido = 0x9E3779B97F4A7C15L;
            for (int i = 0; i < INTS_PER_SLOT; i++) {
                hashContenido = (hashContenido ^ (SCRATCH[i] & 0xFFFFFFFFL)) * 0x100000001B3L;
            }
        }
        recordarHash(wx, wy, wz, hashContenido);
        if (invalidaTile(changed, hayDato, antesDato)) {
            if (changed) {
                solidityChanges++;
            }
            // [DELTA] (2026-11-14) lo que cambio hay que subirlo (ver `tick`). (o_-)
            subidaPendiente = true;
            versionGrilla++;                // [DELTA] LUMINA PERF: la textura se sube solo si cambia (o_-)
            OrganelliumField.markDirtyAroundWorld(wx, wy, wz);
        }
    }

    /**
     * Checksum del contenido ACTUAL del staging: {@code {suma de palabras, bits solidos, palabras no
     * cero}}. Es contra lo que se compara lo que la GPU leyo.
     *
     * <p>Se calcula sobre el STAGING y no sobre la grilla de CPU a proposito: lo que hay que verificar
     * es lo que <b>se subio</b>, no lo que hay en la cache.
     */
    public static long[] checksum() {
        // [DELTA] L1: la suma se acumula en 32 BITS (int, con vuelta), NO en 64.
        //
        // MEDIDO (costo 1 corrida): el shader suma en `uint` (32 bits, con vuelta) y la CPU sumaba en
        // 64 => los dos numeros NO PUEDEN coincidir. El sintoma fue exactamente ese y es diagnostico
        // por si solo: `bits` y `nonZero` coincidian EXACTO (no tienen vuelta) y `sum` no. O sea: la
        // verificacion estaba mal, el transporte estaba bien. (o_O)
        int sum32 = 0;
        long bits = 0L;
        long nonZero = 0L;
        for (int i = 0; i < SLOTS * INTS_PER_SLOT; i++) {
            int w = STAGING.get(i);
            sum32 += w;
            bits += Integer.bitCount(w);
            if (w != 0) {
                nonZero++;
            }
        }
        return new long[]{Integer.toUnsignedLong(sum32), bits, nonZero};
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
     * <p>Es lo que hace VALIDO el cache de la iluminacion: el near tier es una funcion pura de
     * (geometria, emisores), asi que si este hash no cambio, el valor horneado sigue siendo exacto.
     * Se calcula sobre el STAGING (lo que se subio a la GPU), no sobre la grilla de CPU: lo que hay que
     * comparar es lo que la GPU tiene.
     *
     * <p><b>[DELTA] LUMINA 2.0 P2b-1 (2026-11-19): SE PREGUNTA AL SELLO ANTES DE LEER.</b> El slot del
     * anillo es una MASCARA de la seccion: si el sello no dice que ese slot es de ESTA seccion, lo que
     * hay dentro es el dato de OTRA (la caja se movio y aun no se refresco). Devolver ese hash era el
     * bug de G12: la clave del cache describia otra seccion y el mundo de otra sesion. Sin sello se
     * devuelve {@link OrganelliumFieldCache#HASH_INDECIDIBLE} y quien llama decide (hornear). (x_x)</p>
     */
    public static long sectionHash(int sx, int sy, int sz) {
        if (originSx == Integer.MIN_VALUE) {
            return OrganelliumFieldCache.HASH_INDECIDIBLE;
        }
        // [DELTA] S5-A3: EL DATO ES EL DEL REGISTRO POR SECCION. El anillo puede haber movido el
        // slot (y entones `slotStamp` diria "es de otra"), pero lo que la seccion TIENE no cambia
        // por eso. Con la version anterior (hash del slot) un horneado que llegaba mientras la caja
        // se recolocaba se pagaba y no se servia (`indecSello` dominaba el diagnostico). (⌒‿⌒)
        return hashApuntado(sx, sy, sz);
    }

    /**
     * [DELTA] LUMINA 2.0 P2b-1 (2026-11-19): esta seccion cae dentro de la CAJA.
     *
     * <p>Fuera de la caja el horneado no lee nada (sin dato = no ocluye), asi que la clave del cache
     * tiene que tratar el vecino como ausente y no como "no lo se". (o_-)</p>
     */
    public static boolean enCaja(int sx, int sy, int sz) {
        if (originSx == Integer.MIN_VALUE) {
            return false;
        }
        return sx >= originSx && sx < originSx + BOX_X
                && sy >= originSy && sy < originSy + BOX_Y
                && sz >= originSz && sz < originSz + BOX_Z;
    }

    /**
     * [DELTA] C1b (2026-10-19): solidez de un bloque, leyendo el STAGING.
     *
     * <p>Es el ESPEJO de {@code orgSolid} del {@code terrain.fsh} y del {@code solidRel} del
     * {@code field_bake.csh}: mismo orden de bits ({@code idx = (y << 8) | (z << 4) | x}), misma formula
     * de slot (el ANILLO) y misma politica para lo que cae FUERA de la caja (sin dato = no ocluye, que
     * es mejor que ocluir de mas).
     *
     * <p>[DELTA] F0 (2026-10-19): las coordenadas son DE MUNDO (no relativas a la caja). Motivo: el
     * slot del atlas es el anillo de la SECCION DE MUNDO, y para calcularlo hay que saber que seccion
     * del mundo es. Los tres lados (este, el shader del terreno y el compute) tienen que usar MUNDO.
     *
     * <p>Existe para la REFERENCIA de CPU del horneado: si el march de la oclusion difiere un solo
     * bloque entre los dos lados, la sonda reporta un DESAJUSTE que no es un bug de transporte.
     */
    public static boolean solidRel(int bx, int by, int bz) {
        return opacidadRel(bx, by, bz) >= VoxelOccupancy.OPACO;
    }

    /**
     * [DELTA] (2026-11-14) LA OPACIDAD DE UN BLOQUE DE MUNDO, LEIDA DEL STAGING (0..3).
     *
     * <p>Es el ESPEJO de {@code opacidadRel} del include {@code organellium_occlusion.glsl}: mismo
     * orden de bits ({@code idx = (y << 8) | (z << 4) | x}), mismo empaquetado de 2 bits
     * ({@code word = idx >> 4}, {@code shift = (idx & 15) * 2}), misma formula de slot (el ANILLO) y
     * misma politica para lo que cae FUERA de la caja (sin dato = no ocluye). Si divergen, la sonda
     * `[FieldProbe]` da DESAJUSTES y el transporte parece roto cuando lo que esta mal es el espejo.
     * (o_O)</p>
     */
    public static int opacidadRel(int bx, int by, int bz) {
        if (originSx == Integer.MIN_VALUE) {
            return VoxelOccupancy.NADA;     // la caja todavia no existe: sin dato = no ocluye
        }
        int wx = bx >> 4;                   // >> sobre int es aritmetico (floor) en Java
        int wy = by >> 4;
        int wz = bz >> 4;
        int rx = wx - originSx;
        int ry = wy - originSy;
        int rz = wz - originSz;
        if (rx < 0 || rx >= BOX_X || ry < 0 || ry >= BOX_Y || rz < 0 || rz >= BOX_Z) {
            return VoxelOccupancy.NADA;     // fuera de la caja: sin dato = no ocluye
        }
        int slot = ringSlot(wx, wy, wz);
        int idx = (((by & 15) << 8) | ((bz & 15) << 4) | (bx & 15));
        int w = STAGING.get(slot * INTS_PER_SLOT + (idx >> 4));
        return (w >>> ((idx & 15) * 2)) & 3;
    }

    /** El ByteBuffer listo para {@code recordCopyCmd} (posicion 0, limite = BYTES). */
    public static ByteBuffer staging() {
        STAGING_BYTES.position(0).limit(BYTES);
        return STAGING_BYTES;
    }

    public static void clear() {
        dirty = true;
        originSx = Integer.MIN_VALUE;
    }

    /**
     * [DELTA] LUMINA 2.0 P10b-2 (2026-11-18): EL RESETEO DEL CAMBIO DE MUNDO (G16/G19).
     *
     * <p><b>QUE ESTABA MAL</b>: igual que en {@link SectionEmitters}, el sello de un slot del anillo son
     * SOLO las coordenadas de la seccion. Al cambiar de mundo, la seccion (0,0,0) del Nether hereda el
     * sello -y la grilla- de la (0,0,0) del Overworld => las SOMBRAS del mundo anterior tapaban (o
     * dejaban pasar) la luz del nuevo, y el barrido no refrescaba nada porque "no habia viejas".</p>
     *
     * <p><b>LA CURA</b>: staging a CERO (la GPU lee "sin dato", que es la verdad hasta que se relea),
     * sellos invalidados y {@link #rebuildCompleto} para que el proximo tick relea las 256 secciones de
     * golpe. Se relee el mundo entero UNA vez (~7 ms medidos en el javadoc de {@link #tick}) en vez de
     * arrastrar geometria fantasma durante medio segundo. (x_x)</p>
     */
    public static void reiniciarMundo() {
        // IntBuffer con put ABSOLUTO: no mueve la posicion (la usa `refreshSection`).
        int enteros = SLOTS * INTS_PER_SLOT;
        for (int i = 0; i < enteros; i++) {
            STAGING.put(i, 0);
        }
        java.util.Arrays.fill(slotStamp, SectionEmitters.SELLO_INVALIDO);
        java.util.Arrays.fill(slotDato, false);       // [DELTA] S4-terdecies: sin dato hasta que se lea (o_-)
        ValidezSlots.reiniciar();                     // [DELTA] S5-V: ningun slot vale hasta releerse (x_x)
        HASH_SECCION.clear();                         // [DELTA] S5-A3: otro mundo, otra memoria (o_-)
        sinDatoCache = SLOTS;
        mapaOx = Integer.MIN_VALUE;
        originSx = Integer.MIN_VALUE;
        originSy = 0;
        originSz = 0;
        dirty = true;
        rebuildCursor = 0;
        staleCursor = 0;
        subidaPendiente = true;
        versionGrilla++;                              // [DELTA] LUMINA PERF: otro mundo, otra textura (o_-)
        rebuildCompleto = true;
        rebuildCursorGran = 0;
        // [DELTA] LUMINA PERF (2026-12-03): otro mundo. La semilla del disco y el "ya escrito" son
        // estado de ESTE mundo: si se quedan, el primer barrido del mundo nuevo no sembraria ni
        // guardaria nada (y la rejilla nueva no llegaria al disco nunca). (o_-)
        java.util.Arrays.fill(SEMBRADO, false);
        java.util.Arrays.fill(ESCRITA, false);
        java.util.Arrays.fill(SABIDA, false);
        GridCache.reiniciarMundo();
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-01): el reparto de la ventana de la rejilla (pico y secciones por
     * frame). Lo publica la telemetria del campo y DESPUES llama a {@link #reiniciarVentana()}. (o_-)
     */
    public static String ventanaGrilla() {
        if (ventanaFrames <= 0) {
            return "secciones=0 pico=0.00ms@0";
        }
        return "secciones=" + String.format(java.util.Locale.ROOT, "%.1f", (double) ventanaSecciones / ventanaFrames)
                + "/frame pico=" + String.format(java.util.Locale.ROOT, "%.2f", picoNs / 1.0e6) + "ms@" + picoSecciones;
    }

    /** Cierra la ventana de la rejilla (una vez por publicacion de la telemetria). (o_-) */
    public static void reiniciarVentana() {
        ventanaNs = 0;
        ventanaSecciones = 0;
        ventanaFrames = 0;
        picoNs = 0;
        picoSecciones = 0;
    }

    /**
     * [DELTA] P10b-2: hay que releer la caja ENTERA en el proximo tick. Lo enciende
     * {@link #reiniciarMundo} y lo consume {@link #tick} una sola vez.
     */
    private static boolean rebuildCompleto;
    /**
     * [DELTA] S1-diag (2026-12-16): cuantas peticiones de chunk se han publicado. Con caja 16 vuelven
     * TODAS ausentes (medido: 195/195) y sin ver el origen y la coordenada pedida no se sabe si el
     * defecto es el origen de la caja, la coordenada o el mundo. Se publican las primeras. (o_-)
     */
    public static int diagPedidos;

    public static String stats() {
        return "ssbo grilla: origen=(" + originSx + "," + originSy + "," + originSz + ")"
                + " slots=" + SLOTS
                + " bytes=" + BYTES
                + " subidas=" + uploads
                + " secciones_faltantes=" + missingSections
                + " dirty=" + dirty;
    }
}
