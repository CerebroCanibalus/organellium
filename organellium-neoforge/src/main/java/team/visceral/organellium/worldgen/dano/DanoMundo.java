// [DELTA] (2026-10-31) - Module: neoforge
//
// EL BANCO DE DANO DEL MUNDO: el instrumento que dice si NUESTRO motor es "bueno".
//
// POR QUE EXISTE. Los bancos que hay son de PARIDAD INTERNA: `ParidadTest` y `ResidenteParidadTest`
// comparan la GPU contra NUESTRO espejo de CPU, y `ArbolGeneradorTest` contra su propio oraculo
// ("el arbol es nuestro por decision de diseno", L11-L12). No hay NINGUN banco que compare contra
// vanilla, y el gate de `worldgen` del master-test es "que no haya ERROR en el log". O sea: "el
// motor es suficientemente bueno" es hoy una OPINION, y el LOD no se puede juzgar porque su aspecto
// mezcla la calidad del motor con la del LOD (y la niebla tapa justo lo que falta).
//
// QUE MIDE. NO paridad: DANO. Un bloque flotando es dano en vanilla tambien, asi que las
// invariantes son ABSOLUTAS y no necesitan una referencia. El numero es el que hay; la diferencia
// con vanilla se publica como DATO aparte (L21: "bien o mejor", la paridad no es una puerta).
//
//   sinSuperficie  la columna no tiene suelo (heightmap vacio) => un agujero en el mundo
//   hueco          el bloque de bajo de la superficie es aire => la superficie FLOTA
//   flotantes      bloques solidos con aire debajo (las hojas NO cuentan: en vanilla flotan de
//                  legitimo, y los fluidos tampoco: el agua tiene suelo)
//   biomaMal       el material de la superficie no es del bioma. Es un detector de OLOR con DOS
//                  reglas SOLAMENTE (las que en vanilla son imposibles), porque un detector de
//                  olores con muchos falsos positivos es peor que no tener ninguno
//   luzBaja        la superficie no ve el cielo (luz de cielo < 15) con nada encima
//
// LAS DOS REGLAS DE BIOMA (las que habria pillado la landmine 2, la mascara de biomas leida como
// `int` en vez de `long`, que metia `red_sand` en las playas): (a) NIEVE en un bioma CALIENTE, y
// (b) `red_sand` (que es de badlands) en un bioma que no es de badlands.
//
// DONDE. En el SERVIDOR, no en el cliente: el servidor tiene el mundo autoritativo y es donde se
// genera. En el cliente se mediria lo que el servidor le mando, que ya ha pasado por la red.
//
// LO QUE SE PUBLICA. Una linea por pasada con TODO (N y los cinco contadores), porque una linea
// sin denominador no dice nada (el mismo criterio que las sondas del LOD).
package team.visceral.organellium.worldgen.dano;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * El banco de dano del mundo. Ver la cabecera del fichero.
 *
 * <p>[DELTA] (2026-10-31) SE REGISTRA A MANO en `NeoForge.EVENT_BUS` (ver `Organellium`), NO con
 * `@EventBusSubscriber`: MEDIDO 31-10, con la anotacion (que en 1.21.1 esta deprecada) el probe no
 * recibia NI UN tick y no publicaba nada. El bus de juego se registra a mano en todo el proyecto
 * (`LiveBenchmark`, `LiveCorridor`, `OrganelliumServerHarness`) y por eso funciona. (x_x)</p>
 */
public final class DanoMundo {

    /** [DELTA] La bandera. APAGADA por defecto: con OFF no se recorre ni una columna. (o_-)
     *  Con OFF el coste es cero (una rama de un `static final` leido una vez). */
    public static final boolean ON = Boolean.parseBoolean(
            System.getProperty("organellium.dano", "false"));

    /** Cada cuantos ticks se hace la pasada. 100 = 5 s a 20 TPS. (o_-) */
    private static final int CADA = Math.max(20, Integer.getInteger("organellium.dano.cada", 100));

    /** [DELTA] Lado de la rejilla de columnas muestreadas. 32 => 1.024 columnas por pasada. (o_-)
     *  El paso entre columnas es de 16 bloques (un chunk), asi que 32x32 covers 512x512 bloques. */
    private static final int LADO = Math.max(4, Integer.getInteger("organellium.dano.lado", 32));

    /** [DELTA] Distancia entre columnas muestreadas, en bloques. 16 = un chunk. (o_-) */
    private static final int PASO = Math.max(1, Integer.getInteger("organellium.dano.paso", 16));

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-Dano");

    private static int tick;
    private static long pasadas;

    /** [DELTA] El anuncio ya salio (una vez por JVM). (o_-) */
    private static boolean anunciado;

    /** [DELTA] La instancia unica. (o_-) */
    public static final DanoMundo INSTANCE = new DanoMundo();

    private DanoMundo() {
    }

    /** La pasada. (o_-) */
    @SubscribeEvent
    public void onServerTickPost(ServerTickEvent.Post event) {
        // [DELTA] EL ANUNCIO ES INCONDICIONAL (una vez por JVM): sin el, no se distingue "la
        // bandera no llego" (L9) de "el evento no dispara", y las dos se ven IGUAL (silencio).
        // Con el, la linea dice QUE corrio aunque el banco este apagado. (o_o)
        if (!anunciado) {
            anunciado = true;
            LOGGER.info("[dano] banco creado: flag={} cada={} lado={} paso={} columnasPorPasada={}",
                    ON ? "on" : "off", CADA, LADO, PASO, LADO * LADO);
        }

        if (!ON) {
            return;   // rama muerta por tick cuando esta apagado (o_-)
        }

        if (++tick % CADA != 0) {
            return;
        }

        // [DELTA] (2026-10-31) SOLO EL NIVEL DEL JUGADOR. Antes se recorrian todos los niveles del
        // servidor y en los que no hay chunks (nether, end) el heightmap va al minimo: salia
        // `columnas=0 sinSuperficie=1024` y esas tres lineas no dicen NADA y se leen como
        // "el mundo esta vacio". (o_O)
        // (`jugador.level()` devuelve `Level` en esta version: hay que castearlo. (x_x))
        for (ServerPlayer jugador : event.getServer().getPlayerList().getPlayers()) {
            medir((ServerLevel) jugador.level(), jugador);
        }
    }

    /** Una pasada en un nivel. (o_-) */
    private static void medir(ServerLevel nivel, ServerPlayer jugador) {
        int cx = jugador.getBlockX();
        int cz = jugador.getBlockZ();
        int base = nivel.getMinBuildHeight();

        int sinSuperficie = 0;
        int hueco = 0;
        int flotantes = 0;
        int biomaMal = 0;
        int luzBaja = 0;
        int luzSinComputar = 0;
        int sinChunk = 0;
        int columnas = 0;

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int mitad = LADO * PASO / 2;

        for (int ix = 0; ix < LADO; ix++) {
            for (int iz = 0; iz < LADO; iz++) {
                int x = cx - mitad + ix * PASO;
                int z = cz - mitad + iz * PASO;

                // [DELTA] EL DENOMINADOR CUENTA TODAS LAS COLUMNAS MUESTRADAS, y los contadores son
                // subconjuntos de el. Antes `columnas` solo contaba las que pasaban el primer
                // filtro, asi que `sinSuperficie` podia ser mayor que `columnas` y el ratio no
                // significaba nada. (x_x)
                columnas++;

                // [DELTA] SOLO COLUMNAS DE CHUNKS CARGADOS (y con la luz computada). MEDIDO 31-10:
                // la luz de cielo salia a 0 en el 33 % de las columnas porque el motor de luz (el
                // de vanilla, en hilo) aun no habia pasado por ahi: eso NO es dano del mundo, es
                // "todavia no esta". `ChunkAccess.isLightCorrect()` lo dice. (o_O)
                ChunkAccess chunk = nivel.getChunkSource().getChunk(x >> 4, z >> 4,
                        ChunkStatus.FULL, false);

                if (chunk == null) {
                    sinChunk++;
                    continue;
                }

                boolean luzLista = chunk.isLightCorrect();

                if (!luzLista) {
                    luzSinComputar++;
                }

                int h = nivel.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);

                if (h <= base) {
                    sinSuperficie++;
                    continue;
                }

                // [DELTA] LA SUPERFICIE SOLIDA, no la del heightmap. `WORLD_SURFACE` es el primer
                // bloque NO AIRE de arriba abajo, y ese puede ser una HOJA: el bloque de debajo de
                // una copa es aire, y sin esta distincion CADA ARBOL contaba como un hueco (un
                // falso positivo sistematico, que es peor que no medir). (x_x)
                int hs = h;

                while (hs > base) {
                    BlockState s = nivel.getBlockState(pos.set(x, hs, z));

                    if (s.isSolidRender(nivel, pos) && !esHoja(s) && !esFluido(s)) {
                        break;
                    }

                    hs--;
                }

                if (hs <= base) {
                    sinSuperficie++;
                    continue;
                }

                // El bloque DEBAJO de la superficie solida tiene que ser solido: si es aire, la
                // superficie flota (o hay una cueva justo debajo, que es legitimo pero raro). (x_x)
                if (nivel.getBlockState(pos.set(x, hs - 1, z)).isAir()) {
                    hueco++;
                }

                // [DELTA] BLOQUES FLOTANTES DE VERDAD: un solido con aire debajo CUYO AIRE TIENE
                // SUELO (o sea un bloque "colgado"), NO una pared de cueva. MEDIDO 31-10: contando
                // todo solido con aire debajo salia 625 de 1.024 columnas, y el 61 % de esas son
                // CUEVAS (que en vanilla tambien hay). Un bloque flotando de verdad es un solido
                // seguido de aire seguido de otro solido: una isla en el aire. (o_O)
                int y = hs;

                while (y > base) {
                    BlockState s = nivel.getBlockState(pos.set(x, y, z));

                    if (!s.isSolidRender(nivel, pos) || esHoja(s) || esFluido(s)) {
                        break;
                    }

                    if (nivel.getBlockState(pos.set(x, y - 1, z)).isAir()
                            && y - 2 > base
                            && nivel.getBlockState(pos.set(x, y - 2, z)).isSolidRender(nivel, pos)) {
                        flotantes++;
                    }

                    y--;
                }

                // [DELTA] LA LUZ: solo cuenta si NO HAY NADA ENCIMA. Con el dosel del bosque encima
                // la luz de cielo baja por legitimo (un arbol tapa el cielo) y MEDIDO 31-10 eso
                // daba 438 de 1.024, o sea el 43 % del bosque. El dano es "columna ABIERTA y a
                // oscuras", que es un agujero de verdad. (o_O)
                boolean tapado = false;

                for (int dy = 1; dy <= 3; dy++) {
                    if (!nivel.getBlockState(pos.set(x, hs + dy, z)).isAir()) {
                        tapado = true;
                        break;
                    }
                }

                if (luzLista && !tapado
                        && nivel.getBrightness(LightLayer.SKY, pos.set(x, hs + 1, z)) < 15) {
                    luzBaja++;
                }

                // El bioma tiene que cuadrar con el material. (o_-)
                if (materialMalParaBioma(nivel, x, hs, z)) {
                    biomaMal++;
                }
            }
        }

        pasadas++;
        LOGGER.info("[dano] pasada={} columnas={} sinSuperficie={} hueco={} flotantes={}"
                        + " biomaMal={} luzBaja={} luzSinComputar={} sinChunk={}",
                pasadas, columnas, sinSuperficie, hueco, flotantes, biomaMal, luzBaja,
                luzSinComputar, sinChunk);
    }

    /** Las hojas flotan de legitimo: no son dano. (o_-) */
    private static boolean esHoja(BlockState s) {
        return s.is(BlockTags.LEAVES);
    }

    /** Los fluidos tambien "flotan": el agua tiene suelo y no es dano. (o_-) */
    private static boolean esFluido(BlockState s) {
        return !s.getFluidState().isEmpty();
    }

    /**
     * [DELTA] EL BIOMA CONTRA EL MATERIAL, con DOS reglas y solo dos.
     *
     * <p>Un detector de muchos olores es PEOR que ninguno: cada falso positivo hay que
     * investigarlo, y con el tiempo deja de mirarse. Estas dos son imposibles en vanilla:
     * nieve en un bioma caliente, y `red_sand` (que es de badlands) fuera de los badlands. La
     * segunda es exactamente lo que produjo la landmine 2 (la mascara de biomas leida como `int`).
     */
    private static boolean materialMalParaBioma(ServerLevel nivel, int x, int h, int z) {
        Holder<Biome> holder = nivel.getBiome(new BlockPos.MutableBlockPos().set(x, h, z));
        ResourceKey<Biome> clave = holder.unwrapKey().orElse(null);

        if (clave == null) {
            return false;
        }

        String bioma = clave.location().getPath();
        BlockState s = nivel.getBlockState(new BlockPos.MutableBlockPos().set(x, h, z));

        if (esNieve(s) && esCaliente(bioma)) {
            return true;
        }

        return s.is(Blocks.RED_SAND) && !bioma.contains("badlands");
    }

    /** [DELTA] Bioma CALIENTE: sin nieve en vanilla, nunca. (o_-) */
    private static boolean esCaliente(String bioma) {
        return bioma.contains("desert") || bioma.contains("badlands") || bioma.contains("savanna")
                || bioma.contains("jungle") || bioma.contains("warm") || bioma.contains("bamboo");
    }

    /** [DELTA] El material de NIEVE (no el bioma): el que se ve en la superficie. (o_-) */
    private static boolean esNieve(BlockState s) {
        return s.is(Blocks.SNOW) || s.is(Blocks.SNOW_BLOCK) || s.is(Blocks.PACKED_ICE)
                || s.is(Blocks.ICE) || s.is(Blocks.BLUE_ICE);
    }
}
