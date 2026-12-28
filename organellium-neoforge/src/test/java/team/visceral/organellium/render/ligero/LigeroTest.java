// [DELTA] LIGERO (2026-12-19) - LA PUERTA DE LA MEMO DE RECURSOS.
//
// QUE VIGILA: que la memo viva en `FallbackResourceManager.getResource` (HEAD + RETURN), que en el
// acierto se reusen `createStackMetadataFinder` y `createResource` de vanilla, que sea concurrente
// (los loaders van en paralelo), que la regla `ligero` y los gates existan, y que el resumen de
// contadores se publique al empezar la recarga siguiente. (o_-)
package team.visceral.organellium.render.ligero;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LigeroTest {

    private static final Path MIXINS = Path.of("src/main/java/team/visceral/organellium/render/mixin/ligero");
    private static final Path CONFIG = Path.of("src/main/java/team/visceral/organellium/mixin/MixinConfig.java");
    private static final Path PLUGIN = Path.of("src/main/java/team/visceral/organellium/mixin/MixinPlugin.java");

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "");
    }

    @Test
    void laMemoViveEnElGetResourceYReusaLaFabricaVanilla() throws Exception {
        String mixin = leer(MIXINS.resolve("FallbackResourceManagerLigeroMixin.java"));
        assertTrue(mixin.contains("method = \"getResource\", at = @At(\"HEAD\")"),
                "la lectura de la memo va al entrar");
        assertTrue(mixin.contains("method = \"getResource\", at = @At(\"RETURN\")"),
                "el aprendizaje va al salir");
        assertTrue(mixin.contains("@Invoker(\"createStackMetadataFinder\")"),
                "el acierto arma la misma pila de metadata que vanilla");
        assertTrue(mixin.contains("@Invoker(\"createResource\")"),
                "el acierto arma el Resource con la fabrica de vanilla");
        assertTrue(mixin.contains("ConcurrentHashMap"), "la memo tiene que ser concurrente");
        assertTrue(mixin.contains("opt.get().source()"), "el pack ganador se aprende de Resource.source()");
        String acceso = leer(MIXINS.resolve("FallbackResourceManagerPackEntryLigeroAccessor.java"));
        assertTrue(acceso.contains("FallbackResourceManager$PackEntry"), "accessor de la entrada de la pila");
        String reloj = leer(MIXINS.resolve("ReloadableResourceManagerLigeroMixin.java"));
        assertTrue(reloj.contains("createReload") && reloj.contains("Ligero.logResumen()"),
                "una linea por recarga con lo de la anterior");
    }

    @Test
    void reglaYGatesCubrenElPaquete() throws Exception {
        String cfg = leer(CONFIG);
        String render = cfg.substring(cfg.indexOf("RENDER_RULES = {"), cfg.indexOf("};", cfg.indexOf("RENDER_RULES = {")));
        assertTrue(render.contains("\"ligero\""), "falta la regla ligero en RENDER_RULES");
        String plugin = leer(PLUGIN);
        for (String clase : new String[] { "FallbackResourceManagerLigeroMixin",
                "FallbackResourceManagerPackEntryLigeroAccessor", "ReloadableResourceManagerLigeroMixin" }) {
            assertTrue(plugin.contains("render.mixin.ligero." + clase), "falta el gate de " + clase);
        }
    }

    @Test
    void elFlagNaceEncendidoYPublicaLinea() throws Exception {
        String src = leer(Path.of("src/main/java/team/visceral/organellium/render/ligero/Ligero.java"));
        assertTrue(src.contains("OrganelliumFlags.getBoolean(CLAVE, true)"), "default ON");
        assertEquals("organellium.ligero", Ligero.CLAVE);
        assertTrue(src.contains("[ligero]"), "linea de log");
        Ligero.logResumen();
    }
}
