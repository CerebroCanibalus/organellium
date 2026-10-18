// [DELTA] Organellium (2026-10-18) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.light;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.OrganelliumPregenDriver;

import java.util.concurrent.CompletableFuture;

/**
 * [DELTA] L7 (noche 2026-10-18): <b>luz diferida en pregen</b>. Autorizado por el General,
 * con kill-switch duro.
 *
 * <p><b>Por que</b>: el ORACULO midio que la residencia se va en el tramo LUZ/FULL y que
 * {@code INITIALIZE_LIGHT -> LIGHT} tiene <b>D = 94%</b>: la luz de un chunk <b>espera</b> a
 * que sus 8 vecinos lleguen al stage anterior. O sea que la luz ⊘es un costo de TRABAJO en
 * la cadena: es un <b>nodo de ESPERA</b>. Y el screening de esta misma noche lo confirmo
 * desde el otro lado: bajar el trabajo del fill (lerp3hoist, −2,6% de PhaseWork) dejo la
 * tasa en <b>+0,2%</b> => el regimen esta limitado por la parte SERIAL. Sacar un nodo de
 * espera es la palanca; optimizar trabajo no lo es.</p>
 *
 * <p><b>El mecanismo es de vanilla</b> (verificado en el extract, ⊘inventado):</p>
 * <pre>
 *   ChunkSerializer:322            boolean flag = chunk.isLightCorrect();          // SE PERSISTE
 *   ChunkStatusTasks:26            isLighted() = persistedStatus >= LIGHT AND isLightCorrect()
 *   ThreadedLevelLightEngine:173   lightChunk() arranca con setLightCorrect(false)
 * </pre>
 *
 * <p>=> un chunk guardado con {@code isLightCorrect = false} hace que, al CARGARLO, vanilla
 * corra {@code initializeLight(flag=false)} + {@code lightChunk(flag=false)} y lo relite
 * entero. <b>El trabajo ⊘se pierde: se muda al momento en que alguien lo necesita.</b></p>
 *
 * <p><b>Por que tambien se saltea SPAWN</b>: {@code generateSpawn} corre DESPUES de la luz y
 * {@code spawnOriginalMobs} <b>lee niveles de luz</b>. Con luz diferida (todo 0) spawnearia
 * monstruos por todos lados: seria un cambio de comportamiento <b>y</b> trabajo extra. Se
 * saltea con el mismo flag, y queda escrito.</p>
 *
 * <p><b>Alcance</b>: SOLO con un pregen activo ({@code OrganelliumPregenDriver.isActive()}),
 * o sea que un jugador normal ⊘puede caer aca ni por accidente. Kill-switch duro con el
 * prefijo {@code ?} del gate: {@code -Dorganellium.light.deferPregen=false} ⇒ el mixin NI SE
 * APLICA (vanilla exacto, cero overhead, y la linea {@code [MixinGate]} lo prueba). (o^_^o)</p>
 */
@Mixin(ChunkStatusTasks.class)
public abstract class PregenDeferLightMixin {

    @Unique
    private static final boolean ORGANELLIUM$DEFER =
            Boolean.parseBoolean(System.getProperty("organellium.light.deferPregen", "true"));

    @Unique
    private static boolean organellium$deferNow() {
        return ORGANELLIUM$DEFER && OrganelliumPregenDriver.getInstance().isActive();
    }

    /**
     * Stage LIGHT: se devuelve el chunk SIN iluminar y marcado como "luz incorrecta"
     * (=> vanilla lo relita al cargarlo). El chunk sigue la cadena hasta FULL.
     */
    @Inject(method = "light", at = @At("HEAD"), cancellable = true)
    private static void organellium$deferLight(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        if (!organellium$deferNow()) {
            return;
        }
        chunk.setLightCorrect(false);
        cir.setReturnValue(CompletableFuture.completedFuture(chunk));
    }

    /**
     * Stage SPAWN: se saltea porque lee niveles de luz (ver la cabecera). El chunk se
     * devuelve tal cual, asi que la cadena sigue intacta.
     */
    @Inject(method = "generateSpawn", at = @At("HEAD"), cancellable = true)
    private static void organellium$skipSpawn(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        if (!organellium$deferNow()) {
            return;
        }
        cir.setReturnValue(CompletableFuture.completedFuture(chunk));
    }
}
