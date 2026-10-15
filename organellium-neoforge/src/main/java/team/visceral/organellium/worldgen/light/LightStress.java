// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.worldgen.light;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/**
 * [DELTA] W4.1 medicion 1 - loop sintetico de ediciones para medir la luz en GAMEPLAY.
 *
 * <p><b>Por que existe</b>: el pregen mide la luz en regimen de worldgen (W4.0: 17.65%
 * del wall en el hilo de luz) pero NADIE habia medido la luz al EDITAR bloques -
 * el regimen del jugador (checkBlock -> decreases/increases reales). La sesion pasiva
 * (cliente sin jugador) no produjo ediciones -> se automatiza.</p>
 *
 * <p><b>Que hace</b>: mientras esta armed, cada tick de servidor aplica
 * {@code editsPerTick} ediciones en un recorrido determinista (grid 64x64 alrededor del
 * spawn, en filas) ciclando 3 estados por celda: {@code GLOWSTONE -> STONE -> AIR}
 * (antorcha de luz bloque + opaco que corta skylight + aire = increases y decreases de
 * AMBOS canales). La celda i usa las ediciones [3i, 3i+1, 3i+2] (secuencia global, asi
 * que el ciclo queda alineado sin importar editsPerTick).</p>
 *
 * <p><b>Salida</b>: {@code [LightStress]} con conteo de ediciones y duracion de tick
 * (Pre->Post = MSPT real); si {@code organellium.light.stats=true}, tambien el reporte
 * {@code [LightStats]} de la ventana de stress (prop/batch por hilo). Lectura: comparar
 * el MSPT y los windows del stress vs una corrida con {@code sec=0}... o contra la fase
 * base del mismo run (arranque).</p>
 *
 * <p><b>Armadura</b>: el modo {@code mode=lightstress} del benchmark-request.txt
 * (BenchmarkAutoPilot) hace bootstrap del mundo y llama {@link #start} via
 * {@code server.execute} (hilo server). Sin request = jamas se arma (cero overhead:
 * dos lecturas volatile por tick). Kill-switch natural: no hay request, no hay loop.</p>
 */
public final class LightStress {

    public static final LightStress INSTANCE = new LightStress();

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/LightStress");

    /** Estados por celda: 0 = GLOWSTONE (emisor), 1 = STONE (opaco), 2 = AIR. */
    private static final int CYCLE = 3;
    /** Grid de ediciones: 64x64 = 4096 celdas = 12288 ediciones por vuelta. */
    private static final int GRID = 64;
    /** Tick "lento" = por encima de 50ms (20 TPS). */
    private static final long SLOW_TICK_NANOS = 50_000_000L;

    // ---- estado (escrito en el hilo server; `done` leido por el cliente) ----
    private volatile boolean armed;
    private volatile boolean done;
    private ServerLevel level;
    private long deadlineNanos;
    private long startNanos;
    private int editsPerTick;
    private long totalEdits;
    private BlockPos lastPos;

    // ---- duracion de tick (Pre -> Post = MSPT real, patron OrganelliumServerHarness) ----
    private long tickStartNanos;
    private long tickCount;
    private long tickSumNanos;
    private long tickMaxNanos;
    private long slowTicks;

    private LightStress() {
    }

    public boolean isDone() {
        return done;
    }

    public boolean isArmed() {
        return armed;
    }

    /** Arma el loop. Se llama SOLO en el hilo server (via server.execute). */
    public void start(ServerLevel level, int sec, int editsPerTick) {
        this.level = level;
        this.editsPerTick = Math.max(1, editsPerTick);
        long now = System.nanoTime();
        this.startNanos = now;
        this.deadlineNanos = now + sec * 1_000_000_000L;
        this.totalEdits = 0L;
        this.lastPos = null;
        this.tickStartNanos = 0L;
        this.tickCount = 0L;
        this.tickSumNanos = 0L;
        this.tickMaxNanos = 0L;
        this.slowTicks = 0L;
        this.done = false;
        // La sonda de luz solo mira la ventana del stress (si el flag esta ON).
        if (LightUpdateStats.isEnabled()) {
            LightUpdateStats.reset();
        }
        this.armed = true;
        LOGGER.info("[LightStress] ARMED sec={} edits/tick={} grid={}x{} level={} (sonda light.stats={})",
                sec, this.editsPerTick, GRID, GRID, level.dimension().location(), LightUpdateStats.isEnabled());
    }

    @SubscribeEvent
    public void onServerTickPre(ServerTickEvent.Pre event) {
        if (armed) {
            tickStartNanos = System.nanoTime();
        }
    }

    @SubscribeEvent
    public void onServerTickPost(ServerTickEvent.Post event) {
        if (!armed) {
            return;
        }
        long now = System.nanoTime();

        // Duracion de este tick (Pre->Post). Guard: armed pudo ponerse a mitad de tick.
        if (tickStartNanos != 0L) {
            long dur = now - tickStartNanos;
            if (dur > 0L) {
                tickCount++;
                tickSumNanos += dur;
                if (dur > tickMaxNanos) {
                    tickMaxNanos = dur;
                }
                if (dur > SLOW_TICK_NANOS) {
                    slowTicks++;
                }
            }
        }

        for (int i = 0; i < editsPerTick; i++) {
            doEdit();
        }

        if (now >= deadlineNanos) {
            finish(now);
        }
    }

    /** Una edicion: la celda `totalEdits/3` en su estado `totalEdits%3`. */
    private void doEdit() {
        long cell = (totalEdits / CYCLE) % (GRID * (long) GRID);
        int state = (int) (totalEdits % CYCLE);
        BlockPos pos;
        if (state == 0) {
            // Nueva celda: y = superficie + 1 (con el aire de la vuelta anterior el
            // heightmap ya volvio al terreno original).
            int x = (int) (cell % GRID) - GRID / 2;
            int z = (int) ((cell / GRID) % GRID) - GRID / 2;
            int y = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) + 1;
            lastPos = new BlockPos(x, y, z);
            pos = lastPos;
        } else {
            // Mismas celdas de la terna: reemplazan lo que puso el estado anterior.
            pos = lastPos;
        }
        BlockState target = switch (state) {
            case 0 -> Blocks.GLOWSTONE.defaultBlockState();
            case 1 -> Blocks.STONE.defaultBlockState();
            default -> Blocks.AIR.defaultBlockState();
        };
        // 3 = UPDATE_ALL: notifica vecinos y clientes -> hasDifferentLightProperties
        // dispara checkBlock en ambos engines (el flujo real del jugador).
        level.setBlock(pos, target, 3);
        totalEdits++;
    }

    private void finish(long now) {
        armed = false;
        done = true;
        double durSec = (now - startNanos) / 1e9;
        long cells = (totalEdits + CYCLE - 1) / CYCLE;
        LOGGER.info("[LightStress] DONE edits={} celdas={} durSec={} edits/tick={}",
                totalEdits, cells, String.format(Locale.ROOT, "%.1f", durSec), editsPerTick);
        if (tickCount > 0) {
            LOGGER.info(String.format(Locale.ROOT,
                    "[LightStress] tick Pre->Post (MSPT) n=%d avg=%.2fms max=%.2fms slow(>50ms)=%d",
                    tickCount, tickSumNanos / 1e6 / tickCount, tickMaxNanos / 1e6, slowTicks));
        }
        if (LightUpdateStats.isEnabled()) {
            for (String line : LightUpdateStats.report(now - startNanos).split("\n")) {
                LOGGER.info(line);
            }
        }
        level = null;
        lastPos = null;
    }
}
