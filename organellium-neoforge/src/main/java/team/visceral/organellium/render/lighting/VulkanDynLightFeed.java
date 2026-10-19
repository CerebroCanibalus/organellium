// [DELTA] L2-Vulkan: feed por frame de la luz dinamica al UBO del backend VULKAN.
package team.visceral.organellium.render.lighting;

import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.vulkanmod.render.lighting.DynLightUniforms;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.render.chunk.DynLightSource;
import team.visceral.organellium.render.chunk.DynLightState;

/**
 * [DELTA] L2-Vulkan (2026-10-19): alimenta la luz dinamica/coloreada en el backend <b>Vulkan</b>.
 *
 * <p><b>Por que hace falta</b>: {@code DynLightState} se llenaba SOLO en
 * {@code DefaultChunkRenderer.setupSunUniforms}, que es el renderer de chunks del camino
 * <b>OpenGL</b>. Con {@code organellium.render.backend=vulkan} ese renderer no corre (el terreno lo
 * dibuja {@code net.vulkanmod.render.chunk.WorldRenderer}) y ademas {@code MixinPlugin} apaga los
 * mixins del camino GL ⇒ sin este feed el UBO de Vulkan habria leido <b>ceros para siempre</b> (la
 * misma familia de fallo que la luz implementada en el camino que NO se dibuja).</p>
 *
 * <p><b>Por que un evento y no un mixin</b> (jerarquia AT &gt; Evento &gt; Mixin &gt; Reflection):
 * {@code LevelRenderer.renderLevel} despacha {@code RenderLevelStageEvent} en su propio cuerpo
 * (vanilla + parche NeoForge), asi que el evento dispara IGUAL con Volcanic activo, trae la matriz
 * model-view del frame (la MISMA que recibe el terreno: {@code renderSectionLayer} la pasa a
 * {@code ShaderInstance.setDefaultUniforms}) y {@code AFTER_SKY} ocurre <b>una vez por frame</b> y
 * <b>antes</b> del primer {@code renderSectionLayer} del terreno ⇒ cero mixins, cero parches al
 * pipeline de Vulkan.</p>
 *
 * <p><b>Gate</b>: solo con backend vulkan (con GL el camino GL ya lo llena: alimentar tambien aca
 * seria trabajo duplicado). El dato en si lo decide el flag de siempre
 * ({@code organellium.render.dynamicLight}); apagado, se escriben ceros y el termino del shader es
 * INERTE ⇒ vanilla exacto. (o^_^o)</p>
 */
@EventBusSubscriber(modid = Organellium.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.GAME)
public final class VulkanDynLightFeed {

    private static final Logger LOGGER = LogManager.getLogger("Organellium");

    /** Backend efectivo (flag de sesion, ya reenviado en build.gradle.kts). */
    private static final boolean VULKAN =
            "vulkan".equalsIgnoreCase(System.getProperty("organellium.render.backend", "gl"));

    /** Traza one-shot: sin esto, "llego el uniform" y "nunca llego" se ven igual en el log. */
    private static boolean tracedActive;

    private VulkanDynLightFeed() {
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (!VULKAN || event.getStage() != RenderLevelStageEvent.Stage.AFTER_SKY) {
            return;
        }

        float[] dyn = DynLightSource.update(event.getModelViewMatrix());
        DynLightUniforms.update();

        // [DELTA] L1 (2026-10-19): la grilla de ocupacion -> GPU (refresco incremental + subida), y
        // con el flag de sonda, el compute que la LEE y compara el checksum. Va en el MISMO hook que
        // el feed de luz dinamica porque ya esta resuelto: una vez por frame, antes del terreno.
        VoxelOccupancyProbe.tick(net.vulkanmod.vulkan.Renderer.getCommandBuffer());

        // [DELTA] C1 (2026-10-19): EL CAMPO DE IRRADIANCIA (el reemplazo del lightmap). Va aca por lo
        // mismo: una vez por frame, antes de dibujar el terreno. Hoy hornea con un emisor sintetico
        // (la escena de la verificacion); el emisor real y el muestreo entran en C2/C3.
        OrganelliumField.tick(net.vulkanmod.vulkan.Renderer.getCommandBuffer());
        OrganelliumFieldProbe.tick(net.vulkanmod.vulkan.Renderer.getCommandBuffer());
        // [DELTA] C2-fix (2026-10-19): y AHORA si se deja la imagen lista para el FRAGMENT. El horneado
        // la deja en GENERAL (lo necesita tambien la sonda, que es otro compute) y el fragment la lee
        // como sampler => tiene que estar en SHADER_READ_ONLY_OPTIMAL, que es lo que el vendor espera
        // cuando la bindea (`Pipeline.DescriptorSets.needsUpdate` -> `image.readOnlyLayout()`).
        OrganelliumField.publishToShaders(net.vulkanmod.vulkan.Renderer.getCommandBuffer());

        // [DELTA] F-SUN (2026-10-19): las 3 CASCADAS del CSM del sol/luna -> slots 7/8/9. Va ACÁ
        // (una vez por frame, antes de dibujar el terreno) y NO en el pase de sombras: el pase corre
        // en FRAME_START (antes del render pass principal) y anidar render passes es ilegal en Vulkan.
        // Las imagenes son POR FRAME (`Renderer.getCurrentFrame()`) => hay que re-bindearlas aqui.
        SunShadow.bindCascades();

        // [DELTA] F-SUN (2026-10-19): la CASCADA del sol necesita la POSICION DE LA CAMARA y la
        // DIRECCION DEL SOL (`FogCameraPos` y `FogSunDir`). Los dos los captura el vendor en
        // `captureWorldViewMatrix`, que SOLO se llama con su post-proceso o el TAA encendidos
        // (`LevelRendererMixin`) => con nuestra config NUNCA se llenan (se quedan en (0,0,0)).
        // Con `FogCameraPos = 0`, el fragmento se busca en `rel - camara` (la posicion ABSOLUTA de la
        // camara de distancia) => la sombra sale desplazada y el corte de la cascada aparece en
        // cualquier parte del mundo. Con `FogSunDir = 0`, el sesgo del PCF sale al maximo.
        // => Se capturan aqui, TODOS los frames, antes de dibujar el terreno.
        Minecraft mcSun = Minecraft.getInstance();
        if (mcSun != null && mcSun.gameRenderer != null) {
            net.minecraft.world.phys.Vec3 camSun = mcSun.gameRenderer.getMainCamera().getPosition();
            net.vulkanmod.vulkan.VRenderSystem.captureCameraPos(camSun.x, camSun.y, camSun.z);
            net.vulkanmod.vulkan.VRenderSystem.captureSunDir();
        }

        // [DELTA] C2 (2026-10-19): el ORIGEN de la caja del campo, RELATIVO A LA CAMARA. Mismo patron y
        // mismo motivo que la grilla: `worldPos` del fragment ya es relativo a la camara, asi que la resta
        // contra el origen de mundo se hace en la CPU (una resta por frame) y no en el shader.
        Minecraft mcField = Minecraft.getInstance();
        if (mcField != null && mcField.gameRenderer != null) {
            net.minecraft.world.phys.Vec3 cam = mcField.gameRenderer.getMainCamera().getPosition();
            OrganelliumField.setOrigin(
                    VoxelOccupancyBuffer.originSx() * 16.0,
                    VoxelOccupancyBuffer.originSy() * 16.0,
                    VoxelOccupancyBuffer.originSz() * 16.0,
                    cam.x, cam.y, cam.z, OrganelliumField.SAMPLE);
        }

        if (!tracedActive && dyn[3] > 0.0f) {
            tracedActive = true;
            Minecraft mc = Minecraft.getInstance();
            // [DELTA] L2-Vulkan multi-fuente: se traza TAMBIEN `fuentes` (cuantas ranuras del array
            // tienen w > 0). Sin ese numero, "el array llego" y "llego solo la primaria" se ven igual
            // en el log => con 2+ luces cerca el contador tiene que ser >= 2.
            // [DELTA] L3 (2026-10-19): y `candidatos`, que es lo que verifica la POLITICA: con solo
            // emisores colocados + la mano el numero seria chico; si sube, las ENTIDADES aportaron.
            LOGGER.info("[DynLight/Vulkan] feed activo: posVista=({}, {}, {}) intensidad={} color=({}, {}, {}) "
                            + "(radio={}, fuentes={}/{}, candidatos={}, dim={})",
                    dyn[0], dyn[1], dyn[2], dyn[3], dyn[4], dyn[5], dyn[6], DynLightState.radius(),
                    DynLightState.sourceCount(), DynLightState.MAX_SOURCES, DynLightCandidates.count(),
                    mc.level == null ? "?" : mc.level.dimension().location());
        }
    }
}
