// [DELTA] (2026-10-30) - Module: neoforge
//
// EL PASEADOR DE CELDAS: el que llena el almacen POR DELANTE del jugador.
//
// POR QUE EXISTE: el almacen solo recibe las celdas que producen los CHUNKS al pedirlas, y el LOD
// dibuja MAS ALLA de la distancia de render, donde no hay chunk. Sin alguien que pida celdas por
// delante, el anillo lejano del LOD sale vacio y el sintoma ("el LOD no dibuja") se confunde con un
// fallo del renderer. MEDIDO 30-10 en una corrida de cero: 48 celdas escritas, TODAS dentro del area
// de spawn. (o_O)
//
// POR QUE NO CREA CHUNKS: pide la CELDA al kombinat (`pedirCeldaParaLod`), que la produce en la GPU
// y la publica; el chunk no existe en ningun momento. Es el reemplazo de `LodChunkLoader`, que pedia
// chunks a SURFACE al servidor y era el lag del juego (16/tick, radio 32). (o_-)
//
// EL ORDEN IMPORTA: `PaseadorCeldas.anillo` devuelve las celdas de cerca a lejos, y aqui se piden en
// ese orden, unas pocas por paso. Si el presupuesto se agota a mitad, lo que falta es lo de FUERA,
// nunca un agujero pegado al jugador. (⌒‿⌒)
//
// EL FLAG (`organellium.paseador`, APAGADO por defecto): mientras A3 no lea el almacen, producir
// celdas que nadie mira es gastar GPU para nada. Se enciende para medir y se dejara encendido cuando
// el LOD las consuma. (o_-)
package team.visceral.organellium.worldgen.lod;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import team.visceral.organellium.Organellium;
import team.visceral.organellium.worldgen.corazon.CorazonCeldas;
import team.visceral.organellium.worldgen.corazon.OrganelliumCoralEnganche;

/**
 * Pide celdas al kombinat alrededor del jugador para que el almacen tenga terreno mas alla de la
 * distancia de render. Ver la cabecera del fichero.
 */
@EventBusSubscriber(modid = Organellium.MODID, bus = EventBusSubscriber.Bus.GAME)
public final class Paseador {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-Paseador");

    /** [DELTA] APAGADO por defecto: ver la cabecera. (o_-) */
    private static final boolean ACTIVO =
            !"false".equalsIgnoreCase(System.getProperty("organellium.paseador", "false"));

    /**
     * [DELTA] (2026-10-31) Radio en CELDAS (una celda = 4x4 chunks = 64x64 bloques).
     *
     * <p>MEDIDO 31-10: con 8 celdas (512 bloques) el paseador no llegaba a la BANDA LEJANA del LOD
     * (nivel 2 = 640..1.024 bloques), asi que sus columnas no tenian datos y no se dibujaban
     * nunca (`huerfanas=330` sin bajar). 16 celdas = 1.024 bloques = exactamente lo que el LOD
     * dibuja con `radio=8` a nivel 2. (o_-)</p>
     */
    private static final int RADIO = Math.max(1, Integer.getInteger("organellium.paseador.radio", 16));

    /**
     * [DELTA] (2026-10-31) Celdas por paso.
     *
     * <p>MEDIDO 31-10: con `lote=1 cada=20` el paseador entrega **1 celda/s**, y el anillo del LOD
     * (radio 8 = ~135 celdas) tarda **135 s** en llenarse: eso es lo que se ve como "el LOD es
     * lentisimo". Con `lote=4 cada=10` son 8 peticiones/s, y el kombinat las traga a
     * **4,35 celdas/s** (su techo real), asi que el anillo se llena en ~31 s en vez de ~135. (o_-)</p>
     */
    private static final int LOTE = Math.max(1, Integer.getInteger("organellium.paseador.lote", 4));

    /**
     * [DELTA] (2026-10-31) Cada cuantos ticks se da un paso. 10 = 0,5 s; con `lote=4` son 8
     * celdas/s pedidas, y el kombinat las traga a 4,35 celdas/s. (o_-)
     */
    private static final int CADA = Math.max(1, Integer.getInteger("organellium.paseador.cada", 10));

    private static int tick;
    private static long pasos;
    private static long pedidas;
    private static long ultimoLog;

    private Paseador() {
    }

    @SubscribeEvent
    public static void onServerTickPost(ServerTickEvent.Post event) {
        if (!ACTIVO) {
            return;   // rama muerta por tick cuando esta apagado (o_-)
        }
        if (++tick % CADA != 0) {
            return;
        }
        for (ServerLevel level : event.getServer().getAllLevels()) {
            if (level.players().isEmpty()) {
                continue;
            }
            paso(level, level.players().get(0));
        }
    }

    /** Un paso: pedir hasta {@link #LOTE} celdas del anillo, de la mas cercana a la mas lejana. (o_-) */
    private static void paso(ServerLevel level, ServerPlayer jugador) {
        pasos++;
        int celdaX = jugador.chunkPosition().x >> CorazonCeldas.DESPLAZAMIENTO;
        int celdaZ = jugador.chunkPosition().z >> CorazonCeldas.DESPLAZAMIENTO;

        int[] anillo = PaseadorCeldas.anillo(celdaX, celdaZ, 0, RADIO);
        int dadas = 0;
        for (int i = 0; i < anillo.length && dadas < LOTE; i += 2) {
            int chunkX = anillo[i] * CorazonCeldas.LADO;
            int chunkZ = anillo[i + 1] * CorazonCeldas.LADO;
            if (OrganelliumCoralEnganche.pedirCeldaParaLod(level, chunkX, chunkZ)) {
                dadas++;
            }
        }
        pedidas += dadas;

        // [DELTA] La sonda publica QUE CORRIO (radio, lote, cada): sin eso un A/B no sabe que midio. (o_-)
        // El primer paso se loguea SIEMPRE: con un umbral alto, "no hay linea" se confunde con "no
        // corrio", que es el fallo que ya nos costo una tarde con la niebla (L45). (o_O)
        if (pasos == 1 || pedidas >= ultimoLog + 16) {
            ultimoLog = pedidas;
            LOGGER.info("[pas] pasos={} pedidas={} radio={} lote={} cada={} celda=({},{})",
                    pasos, pedidas, RADIO, LOTE, CADA, celdaX, celdaZ);
        }
    }

    /** [DELTA] Para el resumen del coral. (o_-) */
    public static String resumen() {
        return "paseador=" + (ACTIVO ? "on" : "off") + " pasos=" + pasos + " pedidas=" + pedidas
                + " radio=" + RADIO + " lote=" + LOTE + " cada=" + CADA;
    }
}
