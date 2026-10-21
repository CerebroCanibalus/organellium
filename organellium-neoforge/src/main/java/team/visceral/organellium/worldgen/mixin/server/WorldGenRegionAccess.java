// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Accessor de la region de worldgen (LA VALVULA, F1 del Corazon).
 *
 * <p>La valvula necesita dos cosas de la {@link WorldGenRegion}:
 * <ul>
 *   <li>el <b>cache de holders</b> (para leer el chunk del vecino y calcular en sombra sus
 *       structure starts) y</li>
 *   <li>el <b>ServerLevel</b> (el estado del generador, la fuente de biomas y el
 *       {@code StructureManager}).</li>
 * </ul>
 *
 * <p><b>INTERFAZ (no clase) A PROPOSITO</b>: en ModLauncher solo los interfaces son supertipos
 * reales del target transformado; un cast a clase-mixin da {@code invalid} en runtime. Es el
 * mismo criterio que {@code ChunkGenerationTaskAccess}.</p>
 *
 * <p><b>CONTRATO PURO</b>: solo getters, cero cambio de comportamiento => se aplica siempre
 * (gate vacio = siempre encendido, la regla del {@code MixinPlugin}).</p>
 */
@Mixin(WorldGenRegion.class)
public interface WorldGenRegionAccess {

    /** El cache de holders de la region (el cuadrado de radio r(S) de la tarea). */
    @Accessor("cache")
    StaticCache2D<GenerationChunkHolder> getHolderCache();

    /** El nivel de la region. */
    @Accessor("level")
    ServerLevel getServerLevel();
}
