// [DELTA] Organellium (2026-10-18) - Module: worldgen/cellbounds
//
// TELEMETRIA del salteo de celdas: cuenta cuantas celdas SE SALTEARIAN, sin saltear ninguna.
//
// POR QUE EXISTE: el paso 3/4 del plan (`docs/plans/cellbounds-1.21.1.md`) es medir ANTES de actuar.
// Si el arbol compila a `null` (todo desconocido) o las cotas nunca deciden, el salteo daria 0 y un
// experimento despues diria "NEUTRO" — que se confundiria con "no gana" cuando en realidad es "no
// midio nada". Es la leccion del capitulo AA y del midtick.drain, las dos pagadas caro.
//
// QUE MIDE:
//   - arboles:  cuantos `cellCaches` hay y cuantos compilan a cotas utiles (no-null)
//   - celdas:   celdas evaluadas
//   - flujo:    celdas donde las cotas NO dieron veredicto (=> no se podrian saltear)
//   - aire:     celdas con `hi < -MARGIN` (todo AIRE **por densidad**)
//   - solido:   celdas con `lo > MARGIN` (todo SOLIDO por densidad)
//
// ⊘ OJO: `aire` es una COTA SUPERIOR del modo AIR real. El modo AIR exige ADEMAS que el acuifero
// confirme `allHighAir` (bajo el nivel freatico, una celda de densidad negativa puede ser AGUA, no
// aire). O sea que el salteo real sera <= `aire`. `solido` no necesita chequeo de acuifero porque
// densidad positiva => el acuifero devuelve null por bloque (sin override) — pero SI necesita el
// chequeo de vetas, que todavia no esta.
//
// COSTO CUANDO ESTA APAGADA: no se aplica (flag propio, dado de alta en MixinPlugin).
package team.visceral.organellium.worldgen.cellbounds;

import net.minecraft.world.level.levelgen.DensityFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.LongAdder;

public final class CellBoundsTelemetry {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/CellBounds");

    private static final LongAdder CHUNKS = new LongAdder();
    private static final LongAdder TREES_TOTAL = new LongAdder();
    private static final LongAdder TREES_COMPILED = new LongAdder();
    private static final LongAdder CELLS = new LongAdder();
    private static final LongAdder FLOW = new LongAdder();
    private static final LongAdder AIR = new LongAdder();
    private static final LongAdder SOLID = new LongAdder();
    /** `cellCaches` que NO se pudieron leer como `ICacheAllInCell` (el duck no matcheo). */
    private static final LongAdder CACHES_UNRECOGNIZED = new LongAdder();
    /** Celdas donde el SALTEO se intento (feature, no sonda). */
    private static final LongAdder SKIP_ATTEMPTED = new LongAdder();
    /** Celdas efectivamente SALTEADAS por la feature. */
    private static final LongAdder SKIP_DONE = new LongAdder();

    private static volatile long lastReport;

    /** Una celda donde la feature evaluo si podia saltear. */
    public static void skipAttempted() {
        SKIP_ATTEMPTED.increment();
    }

    /** Una celda efectivamente salteada. */
    public static void skipDone() {
        SKIP_DONE.increment();
    }

    private CellBoundsTelemetry() {
    }

    /** Un chunk: cuantos cellCaches y cuantos dieron cotas utiles. */
    public static void chunk(int treesTotal, int treesCompiled, int unrecognized) {
        CHUNKS.increment();
        TREES_TOTAL.add(treesTotal);
        TREES_COMPILED.add(treesCompiled);
        CACHES_UNRECOGNIZED.add(unrecognized);
    }

    /** Una celda evaluada: que dijo la union de todos los cellCaches. */
    public static void cell(boolean decisive, boolean air, boolean solid) {
        CELLS.increment();
        if (!decisive) {
            FLOW.increment();
        } else if (air) {
            AIR.increment();
        } else if (solid) {
            SOLID.increment();
        }
    }

    /** Reporte periodico (por tiempo: una corrida corta tiene que alcanzar a reportar). */
    public static void maybeReport() {
        final long now = System.nanoTime();
        if (now - lastReport < 3_000_000_000L) {
            return;
        }
        lastReport = now;
        LOGGER.info("{}", report());
    }

    public static String report() {
        final long chunks = CHUNKS.sum();
        final long cells = CELLS.sum();
        final long compiled = TREES_COMPILED.sum();
        final long total = TREES_TOTAL.sum();
        return String.format(java.util.Locale.ROOT,
                "[CellBounds] chunks=%d arboles=%d compilados=%d (%.1f%%) noLeidos=%d | celdas=%d flujo=%d (%.1f%%) "
                        + "aire=%d (%.1f%%) solido=%d (%.1f%%) | desconocidos(total=%d): %s",
                chunks, total, compiled, pct(compiled, total), CACHES_UNRECOGNIZED.sum(),
                cells, FLOW.sum(), pct(FLOW.sum(), cells),
                AIR.sum(), pct(AIR.sum(), cells),
                SOLID.sum(), pct(SOLID.sum(), cells),
                CellBounds.unknownTotal(), CellBounds.unknownReport(6))
                + String.format(java.util.Locale.ROOT,
                " || SALTEO: salteadas=%d de %d intentos (%.1f%%)",
                SKIP_DONE.sum(), SKIP_ATTEMPTED.sum(), pct(SKIP_DONE.sum(), SKIP_ATTEMPTED.sum()));
    }

    private static double pct(long part, long whole) {
        return whole == 0 ? 0.0D : 100.0D * part / whole;
    }
}
