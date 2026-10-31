// [DELTA] (2026-10-30) - Module: neoforge
//
// LOS EVENTOS DE LA NIEBLA. Ver docs/plans/niebla-gpu.md.
//
// QUE HACE:
//   - AFTER_SKY: actualiza al DUENO (`Niebla`) UNA vez por frame y captura las matrices que
//     necesita el pase de pantalla completa.
//   - RenderFog: cuando el pase de GPU esta ENCENDIDO, APAGA la niebla por shader (el truco de
//     vanilla: `FogStart = Float.MAX_VALUE` => `linear_fog` no toca el color). Sin esto habria
//     DOS nieblas (la del shader y la del pase) => una banda lavada sin forma reconocible.
//
// POR QUE UN EVENTO Y NO UN MIXIN: `RenderLevelStageEvent.AFTER_SKY` y `ViewportEvent.RenderFog`
// son los puntos de extension OFICIALES de NeoForge, y `AFTER_SKY` cae en el sitio justo: DESPUES
// de que vanilla calcule el color de la niebla (`FogRenderer.setupColor`, que corre antes del
// cielo) y ANTES de que calcule la niebla del terreno (que es la que el evento de niebla
// sobreescribe). Regla de la casa: evento > mixin. (o_-)
//
// EL ORDEN DE VANILLA (LevelRenderer.renderLevel, 1.21.1) es el que hace que esto funcione:
//   948  FogRenderer.setupColor(...)      <- el color de la niebla
//   949  FogRenderer.levelFogColor()     <- RenderSystem.setShaderFogColor
//   953  FogRenderer.setupFog(FOG_SKY)   <- la niebla del CIELO
//   956  renderSky(...)
//   957  dispatchRenderStage(AFTER_SKY)  <- NOSOTROS (el dueno se actualiza aqui)
//   959  FogRenderer.setupFog(FOG_TERRAIN) <- la niebla del terreno (dispara RenderFog)
package team.visceral.organellium.render.fog;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.ViewportEvent;
import net.vulkanmod.vulkan.VRenderSystem;

import team.visceral.organellium.Organellium;
import team.visceral.organellium.render.lod.LodRenderer;

/**
 * [DELTA] (2026-10-30) Los eventos de la niebla: el dueno se actualiza y el pase se enciende.
 */
@EventBusSubscriber(modid = Organellium.MODID, value = Dist.CLIENT,
        bus = EventBusSubscriber.Bus.GAME)
public final class NieblaEvento {

    private NieblaEvento() {
    }

    /**
     * [DELTA] (2026-10-30) Una vez por frame: el dueno recibe sus numeros y el pase recibe sus
     * matrices.
     */
    @SubscribeEvent
    public static void onAfterSky(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_SKY) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.gameRenderer == null) {
            return;
        }

        Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();

        // V: la distancia de vista en bloques. `getEffectiveRenderDistance()` esta en CHUNKS y ya
        // descuenta el limite del servidor (GameRenderer hace lo mismo: `* 16`).
        float vista = (float) (mc.options.getEffectiveRenderDistance() * 16);

        // Donde acaba el mundo visible: la extension REAL del LOD, la que resuelve
        // `LodRenderer` para LOS DOS CAMINOS (almacen y motor viejo).
        //
        // [DELTA] (2026-10-31, F1) ANTES SE LE PREGUNTABA A `LodMotor`, el camino VIEJO
        // (`organellium.lod.enabled`). Con el camino del ALMACEN encendido ese motor esta apagado,
        // asi que aqui llegaba `borde=0, fin=0` => el dueno cerraba el muro en la VISTA DE CHUNKS
        // (192) mientras el LOD llegaba a 512 => el LOD entero dentro de la niebla. No era la
        // curva: era el numero. La extension la sabe `LodRenderer`. (x_x)
        float borde = LodRenderer.bordeReal();
        float fin = LodRenderer.finReal();

        // El color del aire: el de niebla de vanilla de ESTE frame (ya calculado antes del cielo).
        var color = VRenderSystem.getShaderFogColor();
        Niebla.actualizar(cam.y, vista, borde, fin,
                color.getFloat(0), color.getFloat(4), color.getFloat(8));

        // OJO: aqui NO se calcula la matriz de la niebla. El `MVP` de VRenderSystem en este punto
        // es todavia el del frame ANTERIOR (el mundo se dibuja despues) y el global `FogInvMVPMat`
        // del vendor no lo captura nadie con nuestra config (solo su post-proceso o el TAA) => la
        // inversa llegaba EN CERO y la niebla salia 0 (MEDIDO 30-10: el pase corria y no se via
        // nada). La inversa la calcula el PROPIO pase, con el MVP de su frame.
        Niebla.sondear();
    }

    /**
     * [DELTA] (2026-10-30) Con el pase de GPU encendido, la niebla por shader se APAGA.
     *
     * <p>El truco es el de vanilla (`FogRenderer.setupNoFog`): con `FogStart = Float.MAX_VALUE`, el
     * `linear_fog` de todos los shaders devuelve el color intacto. Asi el pase es la UNICA
     * aplicacion de la niebla y todo el mundo (terreno, entidades, agua, LOD, cielo) se disuelve
     * con la MISMA curva.</p>
     */
    @SubscribeEvent
    public static void onRenderFog(ViewportEvent.RenderFog event) {
        if (event.getMode() != FogRenderer.FogMode.FOG_TERRAIN) {
            return;
        }

        if (Niebla.pasActivo()) {
            event.setNearPlaneDistance(Float.MAX_VALUE);
            event.setFarPlaneDistance(Float.MAX_VALUE);
            return;
        }

        // El camino sin motor: la banda del LOD (la de antes, la que hace que el circulo de
        // chunks se disuelva en vez de recortarse). Sin LOD, no se toca nada: la niebla es la de
        // vanilla, exacta.
        if (!LodRenderer.ON || !LodRenderer.nieblaActiva()) {
            return;
        }
        // Dentro del agua o la lava la niebla es la del fluido y no es nuestra: ahi manda vanilla.
        if (event.getType() != FogType.NONE) {
            return;
        }
        event.setNearPlaneDistance(LodRenderer.nieblaDesde());
        event.setFarPlaneDistance(LodRenderer.nieblaHasta());
    }
}
