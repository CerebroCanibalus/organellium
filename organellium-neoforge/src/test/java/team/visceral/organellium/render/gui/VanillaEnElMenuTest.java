// [DELTA] VANILLA EN EL MENU (2026-12-19) - LA PUERTA DE FOV, HUD Y CHAT.
//
// QUE VIGILA: que la pantalla unica ofrezca FOV (30..110) y tamano de HUD (guiScale) en su pagina
// correcta, que las demas opciones vanilla que faltaban (efectos de camara, blur, chat) esten
// cableadas, que el "Apply" persista options.txt y que las cabeceras nuevas tengan clave en los
// idiomas (esas las cubre MenuLangTest; aqui las dos que construyen sin cliente). (o_-)
package team.visceral.organellium.render.gui;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VanillaEnElMenuTest {

    private static final Path VANILLA = Path.of(
            "src/main/java/team/visceral/organellium/render/gui/VanillaVendorOptions.java");
    private static final Path MENU = Path.of(
            "src/main/java/team/visceral/organellium/render/gui/OrganelliumVendorMenu.java");
    private static final Path MODULOS = Path.of(
            "src/main/java/team/visceral/organellium/render/gui/ModulosVendorOptions.java");

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "");
    }

    /** FOV y efectos de camara de vanilla estan cableados a sus OptionInstance. (o_-) */
    @Test
    void laVisionUsaLasOpcionesVanillaDeVerdad() throws Exception {
        String src = leer(VANILLA);
        assertTrue(src.contains("o.fov()"), "falta el FOV de vanilla");
        assertTrue(src.contains("30, 110, 1"), "el FOV tiene que cubrir 30..110 como vanilla");
        assertTrue(src.contains("options.fov.min") && src.contains("options.fov.max"),
                "las etiquetas 70/110 tienen que ser las de vanilla");
        for (String opcion : new String[] { "fovEffectScale()", "screenEffectScale()",
                "darknessEffectScale()", "glintSpeed()", "glintStrength()", "damageTiltStrength()" }) {
            assertTrue(src.contains(opcion), "falta la opcion vanilla " + opcion);
        }
    }

    /** El tamano de HUD (guiScale) vive en Interfaz y el chat de vanilla esta cableado. (o_-) */
    @Test
    void elHudYElChatTienenSusPerillas() throws Exception {
        String vanilla = leer(VANILLA);
        assertTrue(vanilla.contains("hudBlocks(Option<?> guiScale)"),
                "el tamano de HUD es el guiScale de vanilla");
        assertTrue(vanilla.contains("o.menuBackgroundBlurriness()"), "falta el blur de menus");
        for (String opcion : new String[] { "chatVisibility()", "chatScale()", "chatWidth()",
                "chatHeightFocused()", "chatHeightUnfocused()", "chatOpacity()",
                "chatLineSpacing()", "textBackgroundOpacity()", "chatColors()", "chatLinks()",
                "chatLinksPrompt()", "backgroundForChatOnly()", "reducedDebugInfo()",
                "showSubtitles()", "autoSuggestions()" }) {
            assertTrue(vanilla.contains(opcion), "falta la opcion de chat " + opcion);
        }
        String menu = leer(MENU);
        assertTrue(menu.contains("VanillaVendorOptions.hudBlocks(hud[0])"),
                "guiScale tiene que pasar de Pantalla a Interfaz");
        assertTrue(menu.contains("VanillaVendorOptions.chatBlocks()")
                        && menu.contains("VanillaVendorOptions.chatExtraBlocks()"),
                "el chat tiene que estar en la pagina Interfaz");
        assertTrue(menu.contains("VanillaVendorOptions.visionBlocks()"),
                "la vision/FOV tiene que estar en Graficos");
        assertFalse(menu.contains("block(\"organellium.options.blocks.interface\""),
                "el bloque viejo de guiScale en Pantalla tiene que haber salido");
    }

    /** El Apply persiste options.txt (la pantalla no es OptionsSubScreen). (o_-) */
    @Test
    void elApplyGuardaOptionsTxt() throws Exception {
        String menu = leer(MENU);
        assertTrue(menu.contains("Minecraft.getInstance().options.save()"),
                "sin options.save() las opciones vanilla no sobreviven al reinicio");
        assertTrue(menu.contains("ModulosVendorOptions.granoBloques()"),
                "GRANO vive en Graficos");
        assertTrue(menu.contains("ModulosVendorOptions.vitrinaBloques()")
                        && menu.contains("ModulosVendorOptions.calmaBloques()")
                        && menu.contains("ModulosVendorOptions.ligeroBloques()")
                        && menu.contains("ModulosVendorOptions.ritmoBloques()")
                        && menu.contains("ModulosVendorOptions.pulsoBloques()")
                        && menu.contains("ModulosVendorOptions.mateBloques()"),
                "los modulos de rendimiento tienen que estar en Rendimiento");
        assertTrue(menu.contains("ModulosVendorOptions.brujulaBloques()"),
                "BRUJULA vive en Generacion del mundo");
    }

    /** Los modulos leen el valor efectivo y escriben en el archivo del motor. (o_-) */
    @Test
    void lasPerillasDeModulosEscribenEnElArchivoDelMotor() throws Exception {
        String src = leer(MODULOS);
        assertTrue(src.contains("EngineAutoConfig.writeUserValue"), "tiene que escribir en el archivo");
        assertTrue(src.contains("OrganelliumFlags.getBoolean") && src.contains("OrganelliumFlags.getInt")
                        && src.contains("OrganelliumFlags.getFloat"),
                "el getter tiene que leer el valor efectivo del motor");
        assertTrue(src.contains(ModulosVendorOptions.CLAVE_REINICIO),
                "todas avisan de que se aplican al reiniciar");
    }
}
