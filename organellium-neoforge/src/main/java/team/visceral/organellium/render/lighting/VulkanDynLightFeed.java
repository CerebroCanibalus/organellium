// [DELTA] L2-Vulkan: feed por frame de la luz dinamica al UBO del backend VULKAN.
package team.visceral.organellium.render.lighting;

import team.visceral.organellium.common.util.Backend;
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
import team.visceral.organellium.render.sonda.FasesFrame;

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

    /** Backend efectivo (flag de sesion, ya reenviado en build.gradle.kts). Default vulkan. */
    private static final boolean VULKAN =
            Backend.esVulkan();

    /** Traza one-shot: sin esto, "llego el uniform" y "nunca llego" se ven igual en el log. */
    private static boolean tracedActive;

    private VulkanDynLightFeed() {
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        // [DELTA] LUMINA PERF (2026-12-21): marca de la sonda `[fases]` en cada etapa (este handler
        // recibe todas; abajo se filtra AFTER_SKY para el trabajo). (o_-)
        if (FasesFrame.ON && VULKAN) {
            FasesFrame.etapa(event.getStage());
        }
        if (!VULKAN || event.getStage() != RenderLevelStageEvent.Stage.AFTER_SKY) {
            return;
        }
        // [DELTA] DISECCION (2026-12-20): marca de TARJETA al entrar y salir de este hook. La entrada
        // separa "antes del campo" (cielo + comienzo del pase) del hook entero; la salida cierra la
        // fase `campo` de la GPU (ver `FrameTimer.M_PRE_CAMPO` / `M_SKY_FIN`). (o_-)
        net.vulkanmod.vulkan.FrameTimer ft = net.vulkanmod.vulkan.FrameTimer.instance();
        if (ft != null) {
            org.lwjgl.vulkan.VkCommandBuffer cb0 = net.vulkanmod.vulkan.Renderer.getCommandBuffer();
            if (cb0 != null) {
                ft.cmdMarca(cb0, net.vulkanmod.vulkan.Renderer.getCurrentFrame(),
                        net.vulkanmod.vulkan.FrameTimer.M_PRE_CAMPO);
            }
        }
        // [DELTA] (2026-11-14) EL MEDIDOR DE FRAME, AQUI PORQUE ESTE PUNTO CORRE UNA VEZ POR FRAME (el
        // propio javadoc de la clase lo dice) y `OrganelliumField.tick` ya cuelga de aqui: el
        // intervalo entre dos pasadas es el intervalo real del frame, con la espera de GPU y el GC
        // dentro. Se engancha aqui y NO en `DefaultMainPass` porque ese fichero es del track
        // RENDER-VULKAN (landmine 47: no se commitea trabajo ajeno).
        if (team.visceral.organellium.render.sonda.Perfil.ON) {
            team.visceral.organellium.render.sonda.Perfil.frame();
        }
        // [DELTA] DISECCION (2026-12-20): el hook entero como pieza de TOPE del CPU (ver `Perfil.HOOK`).
        // El reloj se toma DESPUES de `Perfil.frame()` para no caer en el reinicio de `ACUM`. (o_-)
        long tHook = team.visceral.organellium.render.sonda.Perfil.t();

        // [DELTA] DISECCION (2026-12-20): DynLightSource.update + DynLightUniforms.update. (o_-)
        long tDyn = MedidorCampo.t();
        float[] dyn = DynLightSource.update(event.getModelViewMatrix());
        DynLightUniforms.update();
        MedidorCampo.suma(MedidorCampo.DYN, tDyn);

        // [DELTA] P2 (2026-10-20): LA CAMARA, UNA SOLA VEZ Y AL PRINCIPIO.
        //
        // La necesitan DOS cosas: el splat de la luz dinamica (las fuentes llegan RELATIVAS a la camara
        // y el campo trabaja en mundo) y el origen de la caja del campo (que se pasa relativo a la
        // camara). Antes se leia al final del metodo; con el splat hace falta antes.
        Minecraft mc = Minecraft.getInstance();
        double camX = 0.0;
        double camY = 0.0;
        double camZ = 0.0;
        if (mc != null && mc.gameRenderer != null) {
            net.minecraft.world.phys.Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
            camX = cam.x;
            camY = cam.y;
            camZ = cam.z;
        }

        // [DELTA] LUMINA PERF (2026-12-03): **EL VOLUMEN DE VISION DEL FRAME, PUBLICADO AQUI.**
        //
        // POR QUE AQUI: `AFTER_SKY` corre UNA vez por frame y trae la model-view del terreno; la
        // proyeccion se toma del motor (`VRenderSystem.projectionMatrix`), que es la que GENERO el
        // buffer de profundidad. Con la del evento el FOV sale de 5 grados (medido por el bloom,
        // landmine 206). Sin esto `FrustumCampo.activo` era false SIEMPRE y la puerta "no hornear
        // lo que no se ve" no existia. (x_x)
        long tFrustum = MedidorCampo.t();
        try {
            java.nio.FloatBuffer pf = net.vulkanmod.vulkan.VRenderSystem.projectionMatrix.buffer
                    .asFloatBuffer();
            pf.position(0);
            org.joml.Matrix4f proj = new org.joml.Matrix4f();
            proj.set(pf);
            org.joml.Matrix4f mvp = new org.joml.Matrix4f(proj).mul(event.getModelViewMatrix());
            FrustumCampo.actualizar(mvp, camX, camY, camZ);
        } catch (Throwable t) {
            // Una matriz que no se puede leer no puede tumbar el frame: sin frustum se hornea todo,
            // que es el defecto seguro (parches nunca, trabajo de mas si).
            FrustumCampo.limpiar();
        }
        MedidorCampo.suma(MedidorCampo.FRUSTUM, tFrustum);

        // [DELTA] L1 (2026-10-19): la grilla de ocupacion -> GPU (refresco incremental + subida), y
        // con el flag de sonda, el compute que la LEE y compara el checksum. Va en el MISMO hook que
        // el feed de luz dinamica porque ya esta resuelto: una vez por frame, antes del terreno.
        long tOcupacion = team.visceral.organellium.render.sonda.Perfil.t();
        VoxelOccupancyProbe.tick(net.vulkanmod.vulkan.Renderer.getCommandBuffer());
        team.visceral.organellium.render.sonda.Perfil.suma(
                team.visceral.organellium.render.sonda.Perfil.OCUPACION, tOcupacion);

        // [DELTA] C1 (2026-10-19): EL CAMPO DE IRRADIANCIA (el reemplazo del lightmap). Va aca por lo
        // mismo: una vez por frame, antes de dibujar el terreno. Hoy hornea con un emisor sintetico
        // (la escena de la verificacion); el emisor real y el muestreo entran en C2/C3.
        // [DELTA] P2 (2026-10-20): el tick ahora tambien hace el SPLAT de la luz dinamica (la antorcha
        // en la mano y los mobs van al mismo volumen que la luz del mundo), asi que necesita el numero
        // de fuentes y la posicion de la camara.
        // [DELTA] LUMINA 2.0 P10 (2026-11-18): EL SPLAT RECIBE LA LISTA LARGA (hasta 64), no las 8
        // del UBO del fragment. `DynLightState.sourceCount()` sigue siendo 8 y es lo que ven las
        // entidades; el TERRENO (que es todos los pixeles) ve las 64.
        OrganelliumField.tick(net.vulkanmod.vulkan.Renderer.getCommandBuffer(),
                DynLightSource.splatCount(), camX, camY, camZ,
                // [DELTA] S5-D2 (2026-11-23): la mirada del frame, para diferir lo que queda detras.
                // Sin camara (menu) va a cero y `tick` desactiva el diferido. (o_-)
                mc != null && mc.gameRenderer != null
                        ? (float) mc.gameRenderer.getMainCamera().getLookVector().x : 0.0f,
                mc != null && mc.gameRenderer != null
                        ? (float) mc.gameRenderer.getMainCamera().getLookVector().y : 0.0f,
                mc != null && mc.gameRenderer != null
                        ? (float) mc.gameRenderer.getMainCamera().getLookVector().z : 0.0f);
        OrganelliumFieldProbe.tick(net.vulkanmod.vulkan.Renderer.getCommandBuffer());
        // [DELTA] C2-fix (2026-10-19): y AHORA si se deja la imagen lista para el FRAGMENT. El horneado
        // la deja en GENERAL (lo necesita tambien la sonda, que es otro compute) y el fragment la lee
        // como sampler => tiene que estar en SHADER_READ_ONLY_OPTIMAL, que es lo que el vendor espera
        // cuando la bindea (`Pipeline.DescriptorSets.needsUpdate` -> `image.readOnlyLayout()`).
        long tPublicar = MedidorCampo.t();
        OrganelliumField.publishToShaders(net.vulkanmod.vulkan.Renderer.getCommandBuffer());
        MedidorCampo.suma(MedidorCampo.PUBLICAR, tPublicar);

        // [DELTA] LUMINA (2026-12-01): CERRAR EL MEDIDOR DEL CAMPO. Va AQUI porque este hook corre
        // una vez por frame y ya han pasado los dos ticks (`VoxelOccupancyProbe` y
        // `OrganelliumField`): la rebanada que se cierra es LUMINA entero. Su coste son dos
        // `nanoTime` mas un punado de sumas (ver `MedidorCampo`). (o_-)
        MedidorCampo.frame();

        // [DELTA] MEMORIA (2026-12-10): el medidor de RAM, con la misma cadencia por frame que el
        // del campo. Devuelve null casi siempre (solo publica cada ventana) y su coste es leer unos
        // MXBeans una vez cada 10 s. La linea sale por el mismo log que [campo]. (o_-)
        String ram = team.visceral.organellium.memoria.MedidorMemoria.tick();
        if (ram != null) {
            LOGGER.info(ram);
        }

        // [DELTA] F-SUN (2026-10-19): las 3 CASCADAS del CSM del sol/luna -> slots 7/8/9. Va ACÁ
        // (una vez por frame, antes de dibujar el terreno) y NO en el pase de sombras: el pase corre
        // en FRAME_START (antes del render pass principal) y anidar render passes es ilegal en Vulkan.
        // Las imagenes son POR FRAME (`Renderer.getCurrentFrame()`) => hay que re-bindearlas aqui.
        long tSun = MedidorCampo.t();
        SunShadow.bindCascades();

        // [DELTA] F-SUN (2026-10-19): la CASCADA del sol necesita la POSICION DE LA CAMARA y la
        // DIRECCION DEL SOL (`FogCameraPos` y `FogSunDir`). Los dos los captura el vendor en
        // `captureWorldViewMatrix`, que SOLO se llama con su post-proceso o el TAA encendidos
        // (`LevelRendererMixin`) => con nuestra config NUNCA se llenan (se quedan en (0,0,0)).
        // Con `FogCameraPos = 0`, el fragmento se busca en `rel - camara` (la posicion ABSOLUTA de la
        // camara de distancia) => la sombra sale desplazada y el corte de la cascada aparece en
        // cualquier parte del mundo. Con `FogSunDir = 0`, el sesgo del PCF sale al maximo.
        // => Se capturan aqui, TODOS los frames, antes de dibujar el terreno.
        // [DELTA] P2 (2026-10-20): se reusa la camara que se leyo AL PRINCIPIO (misma lectura, un
        // solo camino) => la sombra del sol y el campo usan EXACTAMENTE la misma posicion.
        if (mc != null && mc.gameRenderer != null) {
            net.vulkanmod.vulkan.VRenderSystem.captureCameraPos(camX, camY, camZ);
            net.vulkanmod.vulkan.VRenderSystem.captureSunDir();
        }
        MedidorCampo.suma(MedidorCampo.SUN, tSun);

        // [DELTA] C2 (2026-10-19): el ORIGEN de la caja del campo, RELATIVO A LA CAMARA. Mismo patron y
        // mismo motivo que la grilla: `worldPos` del fragment ya es relativo a la camara, asi que la resta
        // contra el origen de mundo se hace en la CPU (una resta por frame) y no en el shader.
        // [DELTA] P2: la camara es la misma que se leyo al principio.
        if (mc != null && mc.gameRenderer != null) {
            long tOrigen = MedidorCampo.t();
            OrganelliumField.setOrigin(
                    VoxelOccupancyBuffer.originSx() * 16.0,
                    VoxelOccupancyBuffer.originSy() * 16.0,
                    VoxelOccupancyBuffer.originSz() * 16.0,
                    camX, camY, camZ, OrganelliumField.muestreoActivo());
            MedidorCampo.suma(MedidorCampo.ORIGEN, tOrigen);
        }

        if (!tracedActive && dyn[3] > 0.0f) {
            tracedActive = true;
            // [DELTA] P2 (2026-10-20): se reusa la camara/`Minecraft` del principio (antes se
            // redeclaba `mc` aqui y tapaba al de arriba).
            // [DELTA] L2-Vulkan multi-fuente: se traza TAMBIEN `fuentes` (cuantas ranuras del array
            // tienen w > 0). Sin ese numero, "el array llego" y "llego solo la primaria" se ven igual
            // en el log => con 2+ luces cerca el contador tiene que ser >= 2.
            // [DELTA] L3 (2026-10-19): y `candidatos`, que es lo que verifica la POLITICA: con solo
            // emisores colocados + la mano el numero seria chico; si sube, las ENTIDADES aportaron.
            // [DELTA] P10: y splat vs ubo, que es la separacion de presupuestos (64 / 8).
            LOGGER.info("[DynLight/Vulkan] feed activo: posVista=({}, {}, {}) intensidad={} "
                                + "color=({}, {}, {}) (radio={}, splat={}/{}, ubo={}/{}, candidatos={}, dim={})",
                    dyn[0], dyn[1], dyn[2], dyn[3], dyn[4], dyn[5], dyn[6], DynLightState.radius(),
                    DynLightSource.splatCount(), DynLightSplatSources.MAX,
                    DynLightState.sourceCount(), DynLightState.MAX_SOURCES,
                    DynLightCandidates.count(),
                    mc.level == null ? "?" : mc.level.dimension().location());
        }
        // [DELTA] DISECCION (2026-12-20): cierra la pieza CPU del hook entero y la fase GPU de AFTER_SKY.
        team.visceral.organellium.render.sonda.Perfil.suma(
                team.visceral.organellium.render.sonda.Perfil.HOOK, tHook);
        if (ft != null) {
            org.lwjgl.vulkan.VkCommandBuffer cb1 = net.vulkanmod.vulkan.Renderer.getCommandBuffer();
            if (cb1 != null) {
                ft.cmdMarca(cb1, net.vulkanmod.vulkan.Renderer.getCurrentFrame(),
                        net.vulkanmod.vulkan.FrameTimer.M_SKY_FIN);
            }
        }
        // [DELTA] LUMINA PERF (2026-12-21): cierre del tramo `hook_lumina` de la sonda `[fases]`. (o_-)
        FasesFrame.marca(FasesFrame.HOOK_FIN);
    }
}
