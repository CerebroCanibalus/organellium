// [DELTA] Organellium (2026-10-20) - Module: neoforge - TICKER de la telemetria del cliente.
//
// QUE HACE:
//   Llama a `ChunkLifecycleMetrics.tick()` UNA VEZ POR FRAME, desde un evento de NeoForge
//   (no desde un mixin del camino GL).
//
// POR QUE (el bug que esto arregla):
//   El `tick()` que dispara el log de la linea [Cauce] vivia en
//   `OrganelliumWorldRenderer.setupTerrain` => camino **GL**. Con el backend canonico
//   **VULKAN**, el `MixinPlugin` apaga TODOS los mixins del camino GL (`GL_PATH_PREFIXES`
//   empieza por "render/") => ese renderer NUNCA corre => **la linea [Cauce] no aparecia en
//   NINGUN log del build canonico** => el instrumento del pipeline del cliente estaba MUERTO
//   y las cifras que el proyecto citaba (received->ready p50 242ms / p95 3,6s) venian de
//   corridas con el backend GL. Es la MISMA familia de fallo que el "camino que no se dibuja"
//   (ver `VulkanDynLightFeed`: el UBO leia ceros).
//
// POR QUE UN EVENTO Y NO UN MIXIN (jerarquia AT > Evento > Mixin > Reflection):
//   `LevelRenderer.renderLevel` despacha `RenderLevelStageEvent` en su propio cuerpo (vanilla +
//   parche NeoForge) => el evento dispara IGUAL con Volcanic activo, y `AFTER_SKY` ocurre una
//   vez por frame. Cero mixins, cero parches al pipeline de Vulkan.
//
// COSTO: `tick()` tiene su propia puerta de 5 s => el costo real es 1 comparacion por frame.
package team.visceral.organellium.render.bridge.cauce.metrics;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import team.visceral.organellium.Organellium;

@EventBusSubscriber(modid = Organellium.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.GAME)
public final class CauceMetricsTicker {

    private CauceMetricsTicker() {
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_SKY) {
            return;
        }
        ChunkLifecycleMetrics.getInstance().tick();
    }
}
