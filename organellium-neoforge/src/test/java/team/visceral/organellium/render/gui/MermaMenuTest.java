// [DELTA] MERMA (2026-12-23) - Module: neoforge
//
// PUERTA DE LAS OPCIONES DE MERMA: degradado ARRIBA de vision, cada distancia cableada a su
// clave, y en multijugador remoto manda el servidor (MERMA no se enciende y el cliente no recorta
// el paquete de informacion al anillo cercano). (o_-)
package team.visceral.organellium.render.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MermaMenuTest {

    private static final Path MENU = Path.of(
            "src/main/java/team/visceral/organellium/render/gui/OrganelliumVendorMenu.java");
    private static final Path OPCIONES = Path.of(
            "src/main/java/team/visceral/organellium/render/gui/MermaVendorOptions.java");
    private static final Path DISTANCIA = Path.of(
            "src/main/java/team/visceral/organellium/render/DistanciaVista.java");
    private static final Path TICK = Path.of(
            "src/main/java/team/visceral/organellium/glue/DistanciaVistaTick.java");
    private static final Path MERMA = Path.of(
            "src/main/java/team/visceral/organellium/render/merma/Merma.java");
    private static final Path OPTIONS_MIXIN = Path.of(
            "src/main/java/team/visceral/organellium/render/mixin/merma/MermaOptionsMixin.java");
    private static final Path GAME_MIXIN = Path.of(
            "src/main/java/team/visceral/organellium/render/mixin/merma/GameRendererMermaMixin.java");
    private static final Path GESTOR = Path.of(
            "src/main/java/team/visceral/organellium/render/merma/MermaGestor.java");
    private static final Path PRESETS = Path.of(
            "src/main/java/net/vulkanmod/config/PerformancePresetApplier.java");

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "");
    }

    @ParameterizedTest(name = "local={0} auto={1} on={2} chunks={3} -> {4}")
    @CsvSource({
            "false, true, false, 128, false",
            "false, true, true, 128, false",
            "true, true, false, 32, false",
            "true, true, false, 33, true",
            "true, true, true, 2, true",
            "true, false, false, 128, false"
    })
    void soloSeEnciendeEnMundoLocalYPorEncimaDe32(boolean local, boolean auto, boolean on,
                                                  int chunks, boolean esperado) {
        assertEquals(esperado,
                team.visceral.organellium.render.merma.Merma.debeActivar(local, auto, on, chunks),
                "debeActivar(mundoLocal, modoAuto, modoOn, chunks)"); // (o_-)
    }

    @Test
    void degradadoVaArribaDeVisionYUsaLasClavesDeSuOpcion() throws Exception {
        String menu = leer(MENU);
        int iDeg = menu.indexOf("MermaVendorOptions.degradadoOpcion()");
        int iVis = menu.indexOf("MermaVendorOptions.visionOpcion()");
        assertTrue(iDeg > 0 && iVis > 0, "las dos opciones de MERMA tienen que estar en el menu");
        assertTrue(iDeg < iVis, "la distancia de degradado va ARRIBA de la distancia de vision");
        assertTrue(menu.contains("world[1]"), "la distancia de simulacion sigue en el bloque");

        String op = leer(OPCIONES);
        assertTrue(op.contains("CLAVE_NOMBRE_DEGRADADO"), "etiqueta de degradado");
        assertTrue(op.contains("CLAVE_NOMBRE_VISION"), "etiqueta de vision");
        assertTrue(op.contains("DEGRADADO_MIN, DEGRADADO_MAX, DEGRADADO_PASO"),
                "degradado: 4..32 paso 4");
        assertTrue(op.contains("organellium.merma.cerca"), "degradado escribe organellium.merma.cerca");
        assertTrue(op.contains("DistanciaVista::aplicarDesdeMenu"), "vision aplica por DistanciaVista");
        assertTrue(op.contains("redondearVision(DistanciaVista.vistaActual())"),
                "vision lee el valor efectivo redondeado al multiplo");
        assertTrue(op.contains("setActivationFn"), "en multijugador remoto el degradado se desactiva");

        String dv = leer(DISTANCIA);
        assertTrue(dv.contains("organellium.render.distancia"), "horizonte >32 guardado en el flag");
        assertTrue(dv.contains("public static void aplicarDesdeMenu"), "aplicarDesdeMenu");
        assertTrue(dv.contains("public static int vistaActual"), "vistaActual"); // (o_-)
    }

    @Test
    void enMultijugadorRemotoMandaElServidor() throws Exception {
        String tick = leer(TICK);
        assertTrue(tick.contains("getSingleplayerServer() != null"), "el tick decide mundo local");
        assertTrue(tick.contains("actualizarSolicitada(local ?"), "solo activa en mundo local");
        assertTrue(tick.contains("if (local)"), "aplicarFlag solo en mundo local");

        String merma = leer(MERMA);
        assertTrue(merma.contains("actualizarSolicitada(int chunks, boolean mundoLocal)"));
        assertTrue(merma.contains("mundoLocal && (modoOn"), "sin mundo local no se enciende");

        String mixin = leer(OPTIONS_MIXIN);
        assertTrue(mixin.contains("getSingleplayerServer() != null"), "mixin mira mundo local");
        assertTrue(mixin.contains("VistaServidor.MAX"), "byte con signo: tope 125");
        assertTrue(mixin.contains("Merma.limitarServidor(v)"), "solo en mundo local recorta al anillo");
        // [DELTA] MERMA (2026-12-23) HOTFIX: el clamp NO puede depender de `activa()` (que solo se
        // enciende con jugador dentro): al entrar a un mundo con vista 124 guardada, el servidor
        // integrado la aceptaba en su primer tick y reventaba ChunkTaskPriorityQueue. (x_x)
        assertTrue(mixin.contains("if (local)"), "mundo local: siempre por limitarServidor (sin activa())");
        assertTrue(!mixin.contains("Merma.activa()"), "el mixin de informacion no espera a activa()");
        assertTrue(merma.contains("public static boolean lejos(int pedido)"), "lejos() por intencion");
        assertTrue(merma.contains("if (!lejos(pedido))"), "limitarServidor usa lejos(), no activa()");
        assertEquals(team.visceral.organellium.render.merma.Merma.cerca(),
                team.visceral.organellium.render.merma.Merma.limitarServidor(124),
                "vista 124 sin jugador dentro: el servidor se recorta al anillo cercano");
        assertEquals(12, team.visceral.organellium.render.merma.Merma.limitarServidor(12),
                "vista <= 32 queda intacta");
        assertTrue(team.visceral.organellium.render.VistaServidor.radio() <= 32,
                "radio del servidor en modo MERMA = vanilla 32: "
                        + team.visceral.organellium.render.VistaServidor.radio());

        String game = leer(GAME_MIXIN);
        assertTrue(game.contains("getSingleplayerServer() == null"), "niebla/plano lejano solo en local");

        String gestor = leer(GESTOR);
        assertTrue(gestor.contains("mc.getSingleplayerServer() == null"),
                "MERMA no dibuja en servidor remoto");
        assertTrue(gestor.contains("public static void detenerParaSalida()"),
                "cierre ordenado de los hilos de MERMA antes de cerrar OpenCL");
        assertTrue(gestor.contains("cerrando"), "el hilo merma-gen sale por cerrando");

        String presets = leer(PRESETS);
        assertTrue(presets.contains("DistanciaVista.olvidarGuardado()"),
                "un preset limpia el horizonte >32"); // (o_-)
    }

    @Test
    void laOpcionDeDegradadoSeConstruyeYElTopeAvisaAlPasarDe512Chunks() throws Exception {
        net.vulkanmod.config.option.Option<Integer> deg = MermaVendorOptions.degradadoOpcion();
        assertTrue(deg.getName().getString().contains(MermaVendorOptions.CLAVE_NOMBRE_DEGRADADO),
                "la etiqueta tiene que ser la clave de traduccion");
        int v = deg.getNewValue();
        assertTrue(v >= MermaVendorOptions.DEGRADADO_MIN && v <= MermaVendorOptions.DEGRADADO_MAX,
                "el valor leido queda dentro de 4..32: " + v);
        assertEquals(4, MermaVendorOptions.DEGRADADO_PASO, "paso del deslizador");
        assertEquals(1024, MermaVendorOptions.VISION_MAX, "tope de la distancia de vision");
        assertEquals(512, MermaVendorOptions.VISION_AVISO, "umbral de aviso de alto consumo");
        // [DELTA] MERMA (2026-12-24) OPCIONES: vista en multiplos de 16 (16..1024). (o_-)
        assertEquals(16, MermaVendorOptions.VISION_PASO, "paso del deslizador de vision");
        assertEquals(16, MermaVendorOptions.VISION_MIN, "minimo de vision = un paso");
        assertEquals(0, MermaVendorOptions.VISION_MAX % MermaVendorOptions.VISION_PASO,
                "tope divisible por el paso");
        assertEquals(128, MermaVendorOptions.redondearVision(124), "124 -> 128");
        assertEquals(192, MermaVendorOptions.redondearVision(194), "194 -> 192");
        assertEquals(16, MermaVendorOptions.redondearVision(12), "12 vanilla -> 16 (sin tocar el valor)");
        assertEquals(1024, MermaVendorOptions.redondearVision(1024), "tope intacto");

        String op = leer(OPCIONES);
        assertTrue(op.contains("VISION_MIN, VISION_MAX, VISION_PASO"),
                "el deslizador usa el paso de 16 chunks");
        assertTrue(op.contains("VISION_AVISO"), "el umbral 512 tiene que estar en la opcion");
        assertTrue(op.contains("CLAVE_VALOR_ALTO"), "valor del deslizador con aviso");
        assertTrue(op.contains("CLAVE_AVISO_VISION"), "tooltip con aviso de alto consumo");
        String merma = leer(MERMA);
        assertTrue(merma.contains("VISTA_MAX = 1024"), "tope 1024 chunks");
        assertTrue(merma.contains("VISTA_AVISO = 512"), "umbral 512 chunks");
        assertTrue(merma.contains("VISTA_AVISO && !avisadoAlto"),
                "log de aviso una vez al pasar de 512"); // (o_-)
    }
}
