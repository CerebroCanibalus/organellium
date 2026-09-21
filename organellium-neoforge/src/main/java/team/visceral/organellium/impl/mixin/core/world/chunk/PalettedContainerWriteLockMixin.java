// [DELTA] Organellium (2026-09-21) - Module: neoforge
package team.visceral.organellium.impl.mixin.core.world.chunk;

import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import team.visceral.organellium.impl.server.OrganelliumSectionWriteLock;

/**
 * [DELTA] Reemplaza el detector de vanilla por un mutex REAL en el acceso a
 * {@code PalettedContainer} - M1' de `docs/perf/plan-own-flow.md`.
 *
 * <p>Vanilla:</p>
 * <pre>
 * public void acquire() { this.threadingDetector.checkAndLock(); }
 * public void release() { this.threadingDetector.checkAndUnlock(); }
 * </pre>
 *
 * <p>{@code ThreadingDetector} hace aborto mutuo y filtra el permiso del semaforo al tirar, con
 * lo que el contenedor queda envenenado para siempre (ver
 * {@link OrganelliumSectionWriteLock}). Aca se cambia DETECTAR por COORDINAR: la seccion
 * critica pasa a ser mutuamente excluyente de verdad y no hay excepcion ni permiso filtrado.</p>
 *
 * <p><b>Cubre los dos unicos caminos de escritura en bulk</b> del worldgen:
 * {@code BulkSectionAccess.getSection} (features) y {@code NoiseBasedChunkGenerator} (el fill),
 * que son los que llaman a {@code LevelChunkSection.acquire()} -> {@code PalettedContainer.acquire()}.
 * Las lecturas comunes no pasan por aca, igual que en vanilla.</p>
 *
 * <p>Gateado por {@code organellium.section.lock}; si el flag esta OFF este mixin NO se aplica y
 * el detector de vanilla queda tal cual (kill switch real, no un no-op).</p>
 */
@Mixin(PalettedContainer.class)
public abstract class PalettedContainerWriteLockMixin<T> {

    @Overwrite
    public void acquire() {
        OrganelliumSectionWriteLock.acquire();
    }

    @Overwrite
    public void release() {
        OrganelliumSectionWriteLock.release();
    }
}
