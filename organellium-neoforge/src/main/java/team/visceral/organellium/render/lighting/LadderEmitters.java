// [DELTA] (2026-11-14) - Module: neoforge
//
// LOS EMISORES DE LA ESCALERA: la lista compacta que la GPU necesita para iluminar MAS ALLA de la
// caja del near tier.
//
// POR QUE EXISTE (y por que no basta `SectionEmitters`): `SectionEmitters` guarda los emisores de las
// 256 secciones de la CAJA del near tier (8x4x8 = +-64 bloques) porque es lo que el horneado
// necesita. La escalera por profundidad tiene que iluminar hasta +-512, y ahi NO HAY DATOS: ninguna
// escalera (ni un mip, que solo puede repartir la luz que ya existe) puede iluminar una lava que
// esta a 300 bloques si su emisor no esta en ningun buffer. Esta clase es la que los lleva.
//
// COMO DESCUBRE LOS EMISORES: recorre los chunks en un cuadrado que crece alrededor del jugador
// (`cursor`, unos chunks por frame) y, por seccion, primero pregunta `maybeHas(emision > 0)` — que
// recorre la PALETA (unos pocos estados) y NO los 4096 bloques — y solo si la seccion tiene algo
// emisivo se leen sus bloques. En un mundo normal eso descarta el 95 % de las secciones por el precio
// de una comparacion de paleta. (o_O)
//
// LA LISTA es dura (MAX) y se reescribe entera: `MAX` emisores x 5 uints. Si el mundo tiene mas, se
// quedan los que entraron primero (el cursor recorre de cerca a lejos) — el sesgo es el correcto: lo
// que esta cerca del jugador es lo que mas se ve.
//
// [DELTA] (2026-11-16) MAX SUBE DE 512 A 2048: con la escalera SUMANDO energia y un corte de distancia
// de 192 bloques, una lista de 512 se LLENABA en una zona densa (lava/antorchas) antes de cubrir el
// area, y las celdas lejanas no encontraban sus emisores locales => seguian oscuras. 2048 = 40 KB
// (antes 10 KB) y el bucle del shader corta por distancia, asi que el coste extra es bajo.
//
// ASCII puro. (⌒‿⌒)
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.file.Path;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.vulkan.VkCommandBuffer;

import team.visceral.organellium.render.chunk.EmitterColor;

public final class LadderEmitters {

    /** El tope de la lista (5 uints por emisor). [DELTA] (2026-11-16): 512 -> 2048 (ver cabecera). */
    public static final int MAX = 2048;
    /** x, y, z, nivel, color RGB. */
    public static final int INTS = 5;
    public static final int BYTES = MAX * INTS * Integer.BYTES;

    private static StorageBuffer buffer;

    /**
     * [DELTA] (2026-11-14) DOS BUFFERS DE CONSTRUCCION (y no uno).
     *
     * <p>La vuelta del barrido dura ~1 s (4.225 chunks a 4/frame): si se construyera sobre el MISMO
     * buffer que se sube, durante ese segundo la GPU leeria una lista MIXTA (las entradas nuevas
     * delante y las viejas detras) => la luz parpadearia mientras caminas. Con dos, la que se publica
     * al cerrar la vuelta es consistente y la que se construye no la ve nadie. (o_O)</p>
     */
    private static final ByteBuffer[] STAGING = {
        ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN),
        ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN),
    };
    private static final IntBuffer[] STAGING_I = {STAGING[0].asIntBuffer(), STAGING[1].asIntBuffer()};
    /**
     * [DELTA] (2026-11-16) DOBLE BUFFER CON SWAP ATOMICO (ya no son `final`).
     *
     * <p>ANTES eran fijos (construir en 0, publicar en 1) y `publicar()` copiaba el prefijo cada frame.
     * Eso, al REINICIAR la vuelta (`building = 0`), publicaba una lista cada vez mas pequena => la luz
     * lejana se apagaba y volvia a crecer cada ~17 s. Ahora la lista publicada NO se toca durante la
     * vuelta: al cerrarla, se intercambian los buffers (`cual` pasa a ser el que la GPU lee) y la lista
     * cambia UNA vez, completa. La progresiva queda solo para la primerisima vez (nada publicado).
     */
    private static int cual = 0;
    private static int publicado = 1;

    /** Emisores validos AHORA (lo que el kernel lee). */
    private static int count;
    /** Lo que se esta construyendo (la lista nueva reemplaza a `count` al terminar la vuelta). */
    private static int building;
    private static boolean completo;

    /** [DELTA] (2026-11-14) el cursor es el indice en ORDEN (ver construirOrden). */
    private static int cursorX;
    private static int cursorZ;
    private static int radio;
    private static int centroX;
    private static int centroZ;

    private static long chunksEscaneados;
    private static long seccionesConLuz;
    private static long vueltas;
    /** Cuantas veces se cargo / guardo el fichero de la luz lejana (`stats`). */
    private static long cargados;
    private static long guardados;

    // ---- [DELTA] (2026-11-15) LA PERSISTENCIA (ver `LadderCache`) ----
    //
    // POR QUE: la primera vuelta del barrido tarda ~17 s y vive en RAM, asi que CADA sesion empieza
    // con la escalera vacia (el horizonte sin luz propia hasta que la vuelta termina). Con el fichero,
    // la sesion arranca con lo que se descubrio la ultima vez y el barrido lo corrige al pasar.
    private static Object nivelVisto;
    private static String dimVista;
    /** La lista publicada vino del DISCO y manda hasta que la primera vuelta la reemplace. */
    private static boolean sembradoDelDisco;
    private static long ultimoGuardadoMs;
    /** El volcado de emisores (10 KB). Depende solo de constantes de ESTA clase => seguro arriba. */
    private static final int[] CACHE_EMISORES = new int[MAX * INTS];
    /**
     * [DELTA] (2026-11-15) LAS ALTURAS NO SE RESERVAN EN LA CABECERA. MEDIDO (regresion propia,
     * cazada por la telemetria en la primera corrida): `LadderEmitters` se inicializa ANTES que
     * `LadderHeights` (que lee `RADIO` de aqui), asi que un `new int[LadderHeights.TEXELES]` como
     * campo estatico disparaba la inicializacion de `LadderHeights` con `RADIO` TODAVIA a 0 =>
     * `LADO = 2*0+1 = 1` => el mapa de alturas quedaba de **un texel** y la oclusion de la luz lejana
     * se apagaba EN SILENCIO (log: `lado=1 texeles=1/1`). Reservarlo al primer uso rompe el ciclo.
     */
    private static int[] cacheAlturas;

    private static int[] alturasCache() {
        if (cacheAlturas == null) {
            // [DELTA] (2026-11-15) TEXELES + SEC_INTS: el volcado lleva las alturas Y la rejilla de
            // secciones (las cuevas), que viajan juntas para no tener dos ficheros ni dos versiones.
            cacheAlturas = new int[LadderHeights.TEXELES + LadderHeights.SEC_INTS];
        }
        return cacheAlturas;
    }

    private LadderEmitters() {
    }

    /** Chunks por frame: 4 son ~0,6 ms (la seccion se descarta por la paleta, no por bloque). (o_-) */
    private static final int POR_FRAME =
            Math.max(1, Integer.getInteger("organellium.light.ladder.chunks", 4));

    /** El radio del barrido, en chunks. 32 = +-512 bloques (el alcance de la escalera). (o_-) */
    public static final int RADIO = Math.max(4, Integer.getInteger("organellium.light.ladder.radio", 32));

    /**
     * [DELTA] (2026-11-14) EL ORDEN DEL BARRIDO: DE CERCA A LEJOS, calculado UNA vez.
     *
     * <p>El cursor viejo empezaba en la esquina (-radio, -radio) y avanzaba por filas =&gt; los
     * primeros emisores que entraban eran los del rincon MAS LEJANO. Con la lista publicada de forma
     * progresiva (ver {@link #tick}) eso es exactamente al reves de lo que interesa: lo que se ve es
     * lo de cerca. Aqui el orden es por distancia al jugador (dx^2 + dz^2), asi que en el primer
     * segundo ya estan los emisores del anillo cercano. (o_O)</p>
     */
    private static int[] ORDEN;
    private static int ordenLado;

    private static void construirOrden(int radio) {
        int lado = 2 * radio + 1;
        Integer[] idx = new Integer[lado * lado];
        for (int i = 0; i < idx.length; i++) {
            idx[i] = i;
        }
        final int r = radio;
        java.util.Arrays.sort(idx, (a, b) -> {
            int ax = (a % (2 * r + 1)) - r;
            int az = (a / (2 * r + 1)) - r;
            int bx = (b % (2 * r + 1)) - r;
            int bz = (b / (2 * r + 1)) - r;
            return Integer.compare(ax * ax + az * az, bx * bx + bz * bz);
        });
        int[] out = new int[idx.length];
        for (int i = 0; i < idx.length; i++) {
            out[i] = idx[i];
        }
        ORDEN = out;
        ordenLado = lado;
    }

    /** Un cursor por el orden (de cerca a lejos). (o_-) */
    private static int cursor;

    /**
     * Un paso del barrido: escanea hasta {@link #POR_FRAME} chunks en orden de cercania y **publica el
     * prefijo construido** (no espera a cerrar la vuelta).
     *
     * <p>Se llama desde el hilo de render (el mismo que el resto del campo): leer chunks y estados es
     * seguro ahi y no hay nada que sincronizar. (o_-)</p>
     */
    public static void tick() {
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.level == null) {
            return;
        }
        LevelReader level = mc.level;
        // [DELTA] (2026-11-15) LA PERSISTENCIA: al entrar a un mundo (o cambiar de dimension) se
        // intenta cargar el fichero de la luz lejana. Va ANTES del barrido para que el primer frame
        // que pide luz ya tenga lista y mapa de alturas.
        String dim = mc.level.dimension().location().toString();
        if (mc.level != nivelVisto || !dim.equals(dimVista)) {
            nivelVisto = mc.level;
            dimVista = dim;
            // La carpeta del cache memoriza la dimension: al cambiar de mundo hay que olvidarla (si
            // no, se leen los tiles de la dimension anterior; ver `olvidarDirectorio`).
            OrganelliumFieldCache.olvidarDirectorio();
            cargarDelDisco();
        }
        int cx = SectionPos.blockToSectionCoord(net.minecraft.util.Mth.floor(mc.player.getX()));
        int cz = SectionPos.blockToSectionCoord(net.minecraft.util.Mth.floor(mc.player.getZ()));
        // [DELTA] (2026-11-14) LAS ALTURAS DE LA ESCALERA (la oclusion de la luz lejana). Se llenan con
        // el MISMO barrido (mas abajo, en `escanear`), asi que aqui solo se vigila el salto grande.
        LadderHeights.tick(cx, cz);
        if (cx != centroX || cz != centroZ) {
            // [DELTA] (2026-11-14) EL JUGADOR SE MOVIO: NO SE REINICIA EL BARRIDO.
            //
            // OJO: reiniciar aqui era la landmine de siempre (el barrido que se reinicia cada vez que
            // la caja se mueve => con el jugador caminando NUNCA termina => la lista no se publica
            // NUNCA y la escalera se queda vacia para siempre). Se actualiza el CENTRO y la vuelta
            // sigue: lo que ya se barrio era de la zona anterior (inofensivo: son emisores del mundo
            // y la vuelta siguiente cubre la nueva). (x_x)
            centroX = cx;
            centroZ = cz;
        }
        if (ORDEN == null || ordenLado != 2 * RADIO + 1) {
            construirOrden(RADIO);
        }
        for (int n = 0; n < POR_FRAME; n++) {
            if (cursor >= ORDEN.length) {
                cursor = 0;
                // [DELTA] (2026-11-16) SWAP ATOMICO AL CERRAR LA VUELTA. `cual` tiene la lista NUEVA
                // completa; se intercambia con la publicada DE GOLPE (una vez por vuelta) para que la
                // luz lejana nunca vea una lista a medias ni encogida (el parpadeo de ~17 s). El
                // recuento se pone al de la lista nueva y `vueltas` marca la escalera como sucia para
                // que se rehaga UNA vez (los cuatro niveles juntos).
                {
                    int tmp = cual;
                    cual = publicado;
                    publicado = tmp;
                    count = Math.min(building, MAX);
                    vueltas++;
                }
                building = 0;          // vuelta nueva: se reconstruye desde cero
                completo = false;
                // [DELTA] (2026-11-15) LA VUELTA TERMINO: se guarda lo descubierto (la sesion
                // siguiente arranca con el horizonte iluminado) y la lista sembrada deja de mandar.
                // El freno de tiempo vive en `guardarAlDisco`.
                sembradoDelDisco = false;
                guardarAlDisco();
            }
            int i = ORDEN[cursor++];
            int dx = (i % (2 * RADIO + 1)) - RADIO;
            int dz = (i / (2 * RADIO + 1)) - RADIO;
            escanear(level, centroX + dx, centroZ + dz, mc.player.getBlockY());
        }
        // [DELTA] (2026-11-14) PUBLICACION PROGRESIVA: lo construido hasta ahora se copia al buffer que
        // la GPU lee. Sin esto la escalera se quedaba VACIA hasta cerrar la vuelta entera (~17 s), y
        // una escena de captura vive 5: medido el 2026-11-14, la foto salia sin una sola celda de
        // escalera con el kill-switch en ON y en OFF (A/B identico, y era eso, no el motor).
        publicar();
    }

    /** Copia el prefijo construido al buffer publicado (10 KB como mucho). (o_-) */
    private static void publicar() {
        // [DELTA] (2026-11-15) LA LISTA DEL DISCO MANDA HASTA QUE LA VUELTA LA REEMPLACE. Sin esta
        // guarda, el primer chunk escaneado publicaba su prefijo (2-3 emisores) y BORRABA los 512 que
        // se acababan de cargar: la persistencia duraba 4 frames y volvia el horizonte a oscuras.
        if (sembradoDelDisco) {
            return;
        }
        // [DELTA] (2026-11-16) YA HAY UNA LISTA PUBLICADA: NO SE TOCA HASTA EL SWAP ATOMICO.
        //
        // POR QUE: si publicaramos el prefijo cada frame, al reiniciar la vuelta la lista encogeria
        // (0, 1, 2, ...) y la luz lejana se apagaria y volveria a crecer cada ~17 s (el "parpadeo").
        // Con `count > 0` la lista vieja sigue publicada y estable; al cerrar la vuelta, `tick` cambia
        // de buffer de golpe con la nueva lista completa. La progresiva solo corre la PRIMERISIMA vez
        // (nada publicado todavia), para no arrancar con el horizonte vacio.
        if (count > 0) {
            return;
        }
        if (building == count) {
            return;                       // nada nuevo
        }
        int n = Math.min(building, MAX) * INTS;
        IntBuffer src = STAGING_I[cual];
        IntBuffer dst = STAGING_I[publicado];
        for (int i = 0; i < n; i++) {
            dst.put(i, src.get(i));
        }
        count = Math.min(building, MAX);
        vueltas++;
    }

    /**
     * [DELTA] (2026-11-15) LA PALETA DE LA SECCION EN UNA CONSULTA: el dato que le faltaba a las
     * cuevas. `hasOnlyAir` y `maybeHas(!canOcclude)` recorren los estados DISTINTOS de la seccion (no
     * los 4096 bloques), que es lo que hace que 96 consultas por frame basten.
     */
    private static int clasificarSeccion(LevelChunkSection sec) {
        if (sec == null || sec.hasOnlyAir()) {
            return LadderHeights.AIRE;
        }
        if (!sec.maybeHas(s -> !s.canOcclude())) {
            return LadderHeights.SOLIDA;
        }
        return LadderHeights.MIXTA;
    }

    /** Escanea un chunk: solo las secciones que TIENEN algo emisivo (la paleta decide). (o_-) */
    private static void escanear(LevelReader level, int cx, int cz, int py) {
        chunksEscaneados++;
        // [DELTA] (2026-11-14) cada chunk visitado deja su ALTURA en el mapa (1 texel por chunk): es el
        // dato que le da oclusion a la luz lejana, y se paga aqui porque el chunk ya esta cargado.
        LadderHeights.scanChunk(level, cx, cz);
        ChunkAccess access = level.getChunk(cx, cz, ChunkStatus.FULL, false);
        if (!(access instanceof LevelChunk chunk)) {
            return;
        }
        
        for (int i = 0; i < chunk.getSectionsCount(); i++) {
            LevelChunkSection sec = chunk.getSection(i);
            // [DELTA] (2026-11-15) LA CLASIFICACION DE LA SECCION (2 bits) va ANTES de los filtros: el
            // AIRE tambien es dato (una seccion vacia DEJA PASAR la luz) y el filtro de emision se
            // lleva casi todas. Ventana vertical: +-128 bloques del jugador (la del anillo).
            int sySec = chunk.getSectionYFromSectionIndex(i);
            if (Math.abs(sySec * 16 + 8 - py) <= 128) {
                LadderHeights.clasificar(cx, sySec, cz, clasificarSeccion(sec));
            }
            if (sec == null || sec.hasOnlyAir()) {
                continue;
            }
            // LA PALETA, NO LOS 4096 BLOQUES: `maybeHas` recorre los estados DISTINTOS de la seccion.
            if (!sec.maybeHas(s -> s.getLightEmission() > 0)) {
                continue;
            }
            seccionesConLuz++;
            int sy = chunk.getSectionYFromSectionIndex(i);
            int bx0 = cx * 16;
            int by0 = sy * 16;
            int bz0 = cz * 16;
            for (int y = 0; y < 16 && building < MAX; y++) {
                for (int z = 0; z < 16 && building < MAX; z++) {
                    for (int x = 0; x < 16 && building < MAX; x++) {
                        BlockState state = sec.getBlockState(x, y, z);
                        int emision = state.getLightEmission();
                        if (emision <= 0) {
                            continue;
                        }
                        int wx = bx0 + x;
                        int wy = by0 + y;
                        int wz = bz0 + z;
                        float[] c = EmitterColor.of(state, level, wx, wy, wz);
                        int r = clamp255(Math.round(c[0] * 255.0f));
                        int g = clamp255(Math.round(c[1] * 255.0f));
                        int b = clamp255(Math.round(c[2] * 255.0f));
                        int o = building * INTS;
                        STAGING_I[cual].put(o, wx);
                        STAGING_I[cual].put(o + 1, wy);
                        STAGING_I[cual].put(o + 2, wz);
                        STAGING_I[cual].put(o + 3, emision);
                        STAGING_I[cual].put(o + 4, r | (g << 8) | (b << 16));
                        building++;
                    }
                }
            }
        }
    }

    /**
     * Sube la lista a la GPU (10 KB). Se hace una vez por frame; es ruido.
     *
     * <p>[DELTA] (2026-11-14) sube la PUBLICADA (`STAGING[publicado]`), no la que se esta
     * construyendo: la otra mitad del doble buffer. (o_-)</p>
     */
    public static void upload(VkCommandBuffer cb) {
        if (cb == null) {
            return;
        }
        ByteBuffer src = STAGING[publicado];
        src.position(0).limit(BYTES);
        buffer().reset();
        buffer().recordCopyCmd(src);
    }

    public static StorageBuffer buffer() {
        if (buffer == null) {
            buffer = new StorageBuffer(BYTES, MemoryTypes.HOST_MEM);
        }
        return buffer;
    }

    /** Emisores que la lista tiene AHORA (el kernel usa este numero). (o_-) */
    public static int count() {
        return count;
    }

    public static boolean completo() {
        return completo;
    }

    /** Cuantas veces se publico una lista nueva (es lo que ensucia la escalera). (o_-) */
    public static long publicaciones() {
        return vueltas;
    }

    public static String stats() {
        return "escalera-emisores: n=" + count + " max=" + MAX + " radioChunks=" + RADIO
                + " chunks=" + chunksEscaneados + " conLuz=" + seccionesConLuz + " vueltas=" + vueltas
                + " disco[cargados=" + cargados + " guardados=" + guardados + "]";
    }

    // ---- [DELTA] (2026-11-15) LA PERSISTENCIA (ver `LadderCache`) ----

    /** Lee el fichero del mundo/dimension actual y siembra la lista y el mapa de alturas. */
    private static void cargarDelDisco() {
        sembradoDelDisco = false;
        Path dir = OrganelliumFieldCache.dir();
        int n = LadderCache.cargar(dir, CACHE_EMISORES, alturasCache());
        if (n < 0) {
            // Sin fichero (primera vez en este mundo) o de otra version: se barre como siempre.
            return;
        }
        LadderHeights.importar(alturasCache());
        IntBuffer dst = STAGING_I[publicado];
        for (int i = 0; i < n * INTS; i++) {
            dst.put(i, CACHE_EMISORES[i]);
        }
        count = n;
        building = 0;                 // la vuelta siguiente construye desde cero
        sembradoDelDisco = true;
        cargados++;
        net.vulkanmod.Initializer.LOGGER.info(
                "[escalera] persistencia: {} emisores y {} alturas cargados del disco (el barrido "
                        + "los corrige al pasar)", n, LadderHeights.TEXELES);
    }

    /**
     * Guarda lo publicado. <b>Freno de 20 s</b>: una vuelta son ~17 s y el fichero 27 KB => sin freno
     * serian 95 escrituras por minuto de juego (y la mitad iguales a la anterior).
     */
    private static void guardarAlDisco() {
        long ahora = System.currentTimeMillis();
        if (ahora - ultimoGuardadoMs < 20_000L) {
            return;
        }
        Path dir = OrganelliumFieldCache.dir();
        if (dir == null) {
            return;
        }
        LadderHeights.exportar(alturasCache());
        if (LadderCache.guardar(dir, count, STAGING_I[publicado], alturasCache())) {
            ultimoGuardadoMs = ahora;
            guardados++;
        }
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}