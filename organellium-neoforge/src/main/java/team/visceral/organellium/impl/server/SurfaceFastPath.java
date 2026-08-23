package team.visceral.organellium.impl.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Flags de los fast-paths de SURFACE (plan de operaciones P1, 2026-08-22).
 *
 * <p>REGISTRO I1 (2026-08-22, REVERTIDO — lección regla 14): la cache de bioma
 * por celda 4³ se revertió por DOS razones verificadas:
 * <ol>
 *   <li><b>Paridad rota</b>: {@code BiomeManager.getBiome} NO es función pura
 *       de la celda quart — aplica el "fiddle" (getFiddledDistance sobre las 8
 *       celdas vecinas con la posición fraccional dentro de la celda). Cerca de
 *       fronteras de biomas, dos bloques de la misma celda 4³ resuelven biomas
 *       DISTINTOS. Cachear por celda cambia resultados ahí.</li>
 *   <li><b>Ganancia cero</b>: SURFACE 10.74ms vs 10.74ms (idéntico) — el
 *       muestreo de bioma no domina tryApply como asumíamos. El costo real
 *       dentro del 64.8% está en otra parte (a perfilar antes de I2-I4).</li>
 * </ol></p>
 *
 * <p>I2 (piso de corte), I3 (RandomSource sin alloc) e I4 (FastBlockSetter)
 * pendientes de datos del micro-perfil interno de tryApply.</p>
 */
// [DELTA] — P1 SUPERFICIE: fast-paths de SurfaceSystem (I2-I4; I1 revertido).
public final class SurfaceFastPath {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/SurfaceFastPath");

    static {
        LOGGER.info("[SurfaceFastPath] sin fast-paths activos (I1 revertido 2026-08-22)");
    }

    private SurfaceFastPath() {
    }
}
