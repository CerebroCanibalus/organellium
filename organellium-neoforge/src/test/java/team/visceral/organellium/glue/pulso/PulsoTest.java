// [DELTA] PUNTUAL (2026-12-19) - LA PUERTA DEL ORDEN DEL TRACKER.
//
// QUE VIGILA: que el tracker se cancele en ServerChunkCache, se llame al FINAL de ServerLevel,
// que exista el invoker de ChunkMap.tick, que la regla `pulso` cubra el paquete, que el gate
// `?organellium.pulso` este en el plugin y que el default sea encendido. (o_-)
package team.visceral.organellium.glue.pulso;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PulsoTest {

    private static final Path MIXINS = Path.of("src/main/java/team/visceral/organellium/glue/mixin/pulso");
    private static final Path CONFIG = Path.of("src/main/java/team/visceral/organellium/mixin/MixinConfig.java");
    private static final Path PLUGIN = Path.of("src/main/java/team/visceral/organellium/mixin/MixinPlugin.java");

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "");
    }

    @Test
    void elTrackerSaleDeChunkCacheYEntraAlFinalDelNivel() throws Exception {
        String cache = leer(MIXINS.resolve("ServerChunkCachePulsoMixin.java"));
        String nivel = leer(MIXINS.resolve("ServerLevelPulsoMixin.java"));
        String acceso = leer(MIXINS.resolve("ChunkMapPulsoAccessor.java"));
        assertTrue(cache.contains("target = \"Lnet/minecraft/server/level/ChunkMap;tick()V\""),
                "hay que interceptar la llamada de siempre del tracker");
        assertTrue(cache.contains("@Redirect"), "la llamada se redirige (y se salta con el modulo activo)");
        assertTrue(nivel.contains("method = \"tick(Ljava/util/function/BooleanSupplier;)V\""),
                "el mixin tiene que enganchar ServerLevel.tick");
        assertTrue(nivel.contains("at = @At(\"TAIL\")"), "el tracker va al FINAL del tick del nivel");
        assertTrue(nivel.contains("pulso$tick()"), "tiene que invocar el tracker con el invoker");
        assertTrue(acceso.contains("@Invoker(\"tick\")"), "invoker de ChunkMap.tick");
    }

    @Test
    void laReglaYElGateCubrenElPaquete() throws Exception {
        String cfg = leer(CONFIG);
        String glue = cfg.substring(cfg.indexOf("GLUE_RULES = {"), cfg.indexOf("};", cfg.indexOf("GLUE_RULES = {")));
        assertTrue(glue.contains("\"pulso\""), "falta la regla pulso en GLUE_RULES");
        String plugin = leer(PLUGIN);
        for (String clase : new String[] { "ChunkMapPulsoAccessor", "ServerChunkCachePulsoMixin",
                "ServerLevelPulsoMixin" }) {
            assertTrue(plugin.contains("glue.mixin.pulso." + clase), "falta el gate de " + clase);
        }
        assertEquals(3, contar(plugin, "\"?organellium.pulso\""), "tres mixins con el mismo kill-switch");
    }

    @Test
    void elFlagNaceEncendido() throws Exception {
        String src = leer(Path.of("src/main/java/team/visceral/organellium/glue/pulso/Pulso.java"));
        assertTrue(src.contains("OrganelliumFlags.getBoolean(CLAVE, true)"), "default ON");
        assertEquals("organellium.pulso", Pulso.CLAVE);
        assertTrue(src.contains("[pulso]"), "linea de log L9");
    }

    private static int contar(String texto, String aguja) {
        int n = 0;
        int i = 0;
        while ((i = texto.indexOf(aguja, i)) >= 0) {
            n++;
            i += aguja.length();
        }
        return n;
    }
}
