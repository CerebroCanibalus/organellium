// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.mixin;

import net.vulkanmod.compat.RuntimeOptions;
import team.visceral.organellium.common.util.Backend;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

public class MixinPlugin implements IMixinConfigPlugin {

    private static final String CREATE_MIXIN_PACKAGE = "net.vulkanmod.mixin.compatibility.create.";
    private static final String CREATE_MAIN_MENU_SCREEN_MIXIN = CREATE_MIXIN_PACKAGE + "CreateMainMenuScreenMixin";
    private static final String CREATE_MAIN_MENU_SCREEN = "com.simibubi.create.infrastructure.gui.CreateMainMenuScreen";
    private static final String TENSURA_MIXIN_PACKAGE = "net.vulkanmod.mixin.compatibility.tensura.";
    private static final String TENSURA_SIMPLE_BUTTON_MIXIN = TENSURA_MIXIN_PACKAGE + "TensuraSimpleButtonMixin";
    private static final String TENSURA_OVERLAY_HANDLER_MIXIN = TENSURA_MIXIN_PACKAGE + "TensuraOverlayHandlerMixin";
    private static final String TENSURA_SIMPLE_BUTTON = "io.github.manasmods.tensura.client.screen.widgets.SimpleButton";
    private static final String TENSURA_OVERLAY_HANDLER = "io.github.manasmods.tensura.handler.client.OverlayHandler";

    @Override
    public void onLoad(String mixinPackage) {
        // [DELTA] (2026-12-16): asegurar el backend ANTES de leer la propiedad (probe Vulkan).
        // Si el equipo no soporta el backend Vulkan, se cae a GL o se apaga el rendering dinamico
        // aqui, cuando aun se puede decidir que mixins aplican. (^o^)
        Backend.asegurar();
        // [DELTA] M2 (2026-10-12): trazabilidad one-shot del backend efectivo. Si el flag
        // nunca llega, se ve "vulkan" aca Y en el MixinPlugin de organellium.
        //
        // [DELTA] (2026-11-15) EL DEFAULT ES VULKAN. Lo era ya en el `.kts` (`runClient` y los
        // gametests pasan `-D...=vulkan`), pero el codigo decia "gl": el jar lanzado a mano media
        // el camino LEGACY y ademas abria otro menu. Ahora codigo y build dicen lo mismo. El
        // camino GL sigue disponible con `-Dorganellium.render.backend=gl` (legacy, sin menu
        // propio: ver docs/plans/menu-auditoria-playtest.md). (o_O)
        org.apache.logging.log4j.LogManager.getLogger("Volcanic").info(
                "[VulkanBackend] vulkanmod.mixins.json cargado con organellium.render.backend={} (con gl estos mixins NO aplican)",
                System.getProperty("organellium.render.backend", "vulkan"));
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        // [DELTA] M2 (2026-10-12): kill-switch de backend. Default "vulkan" (2026-11-15): el
        // renderer reemplazante es el camino canonico y toma el control de las rutas vanilla de
        // render. Con `-Dorganellium.render.backend=gl` NINGUN mixin de Volcanic aplica (legacy).
        if (!"vulkan".equalsIgnoreCase(System.getProperty("organellium.render.backend", "vulkan"))) {
            return false;
        }

        if (mixinClassName.startsWith(CREATE_MIXIN_PACKAGE)) {
            return CREATE_MAIN_MENU_SCREEN_MIXIN.equals(mixinClassName)
                    && CREATE_MAIN_MENU_SCREEN.equals(targetClassName);
        }

        if (mixinClassName.startsWith(TENSURA_MIXIN_PACKAGE)) {
            if (TENSURA_SIMPLE_BUTTON_MIXIN.equals(mixinClassName)) {
                return TENSURA_SIMPLE_BUTTON.equals(targetClassName);
            }

            if (TENSURA_OVERLAY_HANDLER_MIXIN.equals(mixinClassName)) {
                return TENSURA_OVERLAY_HANDLER.equals(targetClassName);
            }

            return false;
        }

        if (mixinClassName.startsWith("net.vulkanmod.mixin.profiling.")) {
            return RuntimeOptions.profilingMixinsEnabled();
        }

        if (isOldF3Mixin(mixinClassName)) {
            return true;
        }

        if (mixinClassName.startsWith("net.vulkanmod.mixin.debug.")) {
            return RuntimeOptions.debugMixinsEnabled();
        }

        return true;
    }

    private static boolean isOldF3Mixin(String mixinClassName) {
        return mixinClassName.equals("net.vulkanmod.mixin.debug.DebugScreenOverlayM")
                || mixinClassName.equals("net.vulkanmod.mixin.debug.GlDebugInfoM");
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {

    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {

    }
}
