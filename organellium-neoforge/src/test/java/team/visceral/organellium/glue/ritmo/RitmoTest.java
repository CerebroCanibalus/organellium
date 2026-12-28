// [DELTA] RITMO (2026-12-19) - LA PUERTA DE LA CADENCIA Y EL SUAVIZADO SINGLEPLAYER.
//
// QUE VIGILA: que la cadencia tenga sus dos lados (cliente espera/suelta permiso, servidor espera
// permiso y avisa al terminar), que el partial tick se recupere, que animacion tenga sus tres
// piezas (intervalo de ServerEntity, squish de Slime, cuerpo de mobs), que las reglas y gates
// cubran ambos dominios y que la maquina de estados pura haga lo que dice. (o_-)
package team.visceral.organellium.glue.ritmo;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RitmoTest {

    private static final Path GLUE = Path.of("src/main/java/team/visceral/organellium/glue/mixin/ritmo");
    private static final Path RENDER = Path.of("src/main/java/team/visceral/organellium/render/mixin/ritmo");
    private static final Path CONFIG = Path.of("src/main/java/team/visceral/organellium/mixin/MixinConfig.java");
    private static final Path PLUGIN = Path.of("src/main/java/team/visceral/organellium/mixin/MixinPlugin.java");

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "");
    }

    @Test
    void laCadenciaTieneSusDosLadosYElPartialTick() throws Exception {
        String cliente = leer(RENDER.resolve("MinecraftRitmoMixin.java"));
        String servidor = leer(GLUE.resolve("MinecraftServerRitmoMixin.java"));
        String integrado = leer(RENDER.resolve("IntegratedServerRitmoMixin.java"));
        String reloj = leer(RENDER.resolve("DeltaTrackerTimerRitmoMixin.java"));
        assertTrue(cliente.contains("Ritmo.activarCadencia()") && cliente.contains("Ritmo.permitirSiguienteTickServidor()"),
                "el cliente activa la cadencia y suelta el permiso al terminar su tick");
        assertTrue(cliente.contains("Ritmo.debeEsperar()"), "el cliente respeta la espera");
        assertTrue(cliente.contains("ritmo$recuperar"), "el cliente recupera el partial tick al final del tick");
        assertTrue(servidor.contains("waitUntilNextTick") && servidor.contains("Ritmo.tryStartServerTick()"),
                "el servidor espera el permiso del cliente");
        assertTrue(servidor.contains("nextTickTimeNanos = Util.getNanos()"), "el reloj del servidor se sincroniza");
        assertTrue(integrado.contains("method = \"tickServer\"") && integrado.contains("Ritmo.servidorTerminoTick()"),
                "el servidor integrado avisa directo (sin paquete de red)");
        assertTrue(reloj.contains("implements ITimerRitmo") && reloj.contains("deltaTickResidual"),
                "el cronometro implementa la recuperacion del partial tick");
    }

    @Test
    void laAnimacionTieneSusTresPiezas() throws Exception {
        String entidad = leer(GLUE.resolve("ChunkMapTrackedEntityRitmoMixin.java"));
        String slime = leer(GLUE.resolve("SlimeRitmoMixin.java"));
        String cuerpo = leer(RENDER.resolve("BodyRotationControlRitmoMixin.java"));
        assertTrue(entidad.contains("ServerEntity;<init>") && entidad.contains("isSingleplayer()")
                        && entidad.contains("!srv.isPublished()"),
                "updateInterval=1 solo en singleplayer real");
        assertTrue(slime.contains("@WrapWithCondition") && slime.contains("oSquish:F"),
                "el squish de slime tiene que interpolarse");
        assertTrue(cuerpo.contains("clientTick") && cuerpo.contains("rotateIfNecessary")
                        && cuerpo.contains("rotateHeadTowardsFront"),
                "el cuerpo del mob sigue a la cabeza cada tick con curva suave");
    }

    @Test
    void reglasYGatesCubrenAmbosDominios() throws Exception {
        String cfg = leer(CONFIG);
        String render = cfg.substring(cfg.indexOf("RENDER_RULES = {"), cfg.indexOf("};", cfg.indexOf("RENDER_RULES = {")));
        String glue = cfg.substring(cfg.indexOf("GLUE_RULES = {"), cfg.indexOf("};", cfg.indexOf("GLUE_RULES = {")));
        assertTrue(render.contains("\"ritmo\""), "regla ritmo en render");
        assertTrue(glue.contains("\"ritmo\""), "regla ritmo en glue");
        String plugin = leer(PLUGIN);
        for (String fqn : new String[] {
                "glue.mixin.ritmo.BlockableEventLoopRitmoAccessor",
                "glue.mixin.ritmo.MinecraftServerRitmoMixin",
                "glue.mixin.ritmo.ChunkMapTrackedEntityRitmoMixin",
                "glue.mixin.ritmo.SlimeRitmoMixin",
                "render.mixin.ritmo.MinecraftRitmoMixin",
                "render.mixin.ritmo.DeltaTrackerTimerRitmoMixin",
                "render.mixin.ritmo.IntegratedServerRitmoMixin",
                "render.mixin.ritmo.BodyRotationControlRitmoMixin" }) {
            assertTrue(plugin.contains(fqn), "falta el gate de " + fqn);
        }
    }

    @Test
    void laMaquinaDeEstadosPuraHaceLoQueDice() {
        try {
            Ritmo.desactivarCadencia();
            assertFalse(Ritmo.clienteManda(), "fuera de singleplayer no manda el cliente");
            assertTrue(Ritmo.tryStartServerTick(), "sin cadencia el servidor arranca cuando quiere");

            Ritmo.activarCadencia();
            assertTrue(Ritmo.clienteManda(), "activar pone al cliente al mando");
            assertTrue(Ritmo.tryStartServerTick(), "activar deja un permiso al servidor");
            assertFalse(Ritmo.tryStartServerTick(), "sin cliente no hay segundo permiso");
            Ritmo.servidorTerminoTick();
            assertEquals(0, Ritmo.esperados(), "el fin de tick del servidor descuenta lo esperado");
            assertFalse(Ritmo.debeEsperar(), "sin ticks pendientes no se espera");

            Ritmo.permitirSiguienteTickServidor();
            assertTrue(Ritmo.esperados() >= 1, "el cliente encola el permiso del servidor");
            Ritmo.permitirSiguienteTickServidor();
            Ritmo.permitirSiguienteTickServidor();
            assertTrue(Ritmo.esperados() <= 2, "los permisos encolados tienen tope");
            assertEquals(4L * 50_000_000L, Ritmo.maxEsperaNanos(50_000_000L),
                    "la espera maxima son 4 ticks");
        } finally {
            Ritmo.desactivarCadencia();
        }
    }
}
