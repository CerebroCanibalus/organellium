// [DELTA] LUMINA PERF (2026-12-21) - GATE DE LA SONDA `[fases]` (dueno de la CPU restante).
//
// POR QUE EXISTE: la sonda reparte el frame entre marcas consecutivas y cierra contra `CPU-busy`
// sustituyendo solo el tramo `submit` por su CPU real (el submit bloquea en la espera de GPU).
// Si esa aritmetica se rompe, el `sin_dueno` miente y se optimiza lo que no toca. Aqui se fija
// con relojes inyectados y numeros conocidos, y se comprueba que los mixins estan en un paquete
// con regla de `MixinConfig` (sin regla no se aplican en silencio). (o_-)
package team.visceral.organellium.render.sonda;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class FasesFrameTest {

    private static final Path JAVA = Path.of("src/main/java");

    private static String leer(String rel) throws Exception {
        Path p = JAVA.resolve(rel);
        assertTrue(Files.exists(p), "no existe " + p);
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    /** 1) Cada tramo se lleva el tiempo entre su marca y la siguiente; el ciclo cierra en INICIO. (o_-) */
    @Test
    void losTramosSeLlevanElTiempoEntreMarcas() {
        FasesFrame.reiniciarParaTest();
        long t = 1_000_000_000L;                    // base: 1 s (evita el 0 centinela)
        FasesFrame.marcaEn(FasesFrame.INICIO, t);
        t += 2_000_000L;                            // arranque = 2 ms
        FasesFrame.marcaEn(FasesFrame.G_RENDER_INICIO, t);
        t += 1_000_000L;                            // render_prologo = 1 ms
        FasesFrame.marcaEn(FasesFrame.G_LEVEL_INICIO, t);
        t += 3_000_000L;                            // camara_frustum = 3 ms
        FasesFrame.marcaEn(FasesFrame.LR_INICIO, t);
        t += 500_000L;                              // nucleo_pre = 0.5 ms
        FasesFrame.marcaEn(FasesFrame.LR_FIN, t);
        t += 100_000L;                              // dispatch_after_level = 0.1 ms
        FasesFrame.marcaEn(FasesFrame.G_LEVEL_FIN, t);
        t += 4_000_000L;                            // gui = 4 ms
        FasesFrame.marcaEn(FasesFrame.G_RENDER_FIN, t);
        t += 250_000L;                              // post_render = 0.25 ms
        FasesFrame.marcaEn(FasesFrame.FIN, t);
        long fin = t;
        t += 9_000_000L;                            // update_display = 9 ms
        FasesFrame.marcaEn(FasesFrame.INICIO, t);

        assertEquals(2_000_000L, FasesFrame.sumaParaTest(FasesFrame.INICIO),
                "arranque = INICIO -> G_RENDER_INICIO");
        assertEquals(1_000_000L, FasesFrame.sumaParaTest(FasesFrame.G_RENDER_INICIO),
                "render_prologo = G_RENDER_INICIO -> G_LEVEL_INICIO");
        assertEquals(3_000_000L, FasesFrame.sumaParaTest(FasesFrame.G_LEVEL_INICIO),
                "camara_frustum = G_LEVEL_INICIO -> LR_INICIO");
        assertEquals(500_000L, FasesFrame.sumaParaTest(FasesFrame.LR_INICIO),
                "nucleo_pre = LR_INICIO -> LR_FIN");
        assertEquals(4_000_000L, FasesFrame.sumaParaTest(FasesFrame.G_LEVEL_FIN),
                "gui = G_LEVEL_FIN -> G_RENDER_FIN");
        assertEquals(250_000L, FasesFrame.sumaParaTest(FasesFrame.G_RENDER_FIN),
                "post_render = G_RENDER_FIN -> FIN");
        assertEquals(9_000_000L, FasesFrame.sumaParaTest(FasesFrame.FIN),
                "update_display = FIN -> INICIO siguiente");
        assertEquals(1L, FasesFrame.framesParaTest(),
                "el primer INICIO abre el ciclo y el segundo cuenta un frame");
    }

    /** 2) La CPU estimada cambia SOLO el tramo submit (pared -> CPU) e ignora lo de fuera. (o_-) */
    @Test
    void laCpuEstimadaSustituyeSoloElSubmit() {
        long[] suma = new long[FasesFrame.N];
        suma[FasesFrame.INICIO] = 2_000_000L;          // 1 ms/frame (x2 frames)
        suma[FasesFrame.SUBMIT_INICIO] = 20_000_000L;  // 10 ms/frame de pared (incluye espera de GPU)
        suma[FasesFrame.SUBMIT_FIN] = 2_000_000L;      // 1 ms/frame
        suma[FasesFrame.CAPA_INICIO] = 6_000_000L;     // 3 ms/frame de terreno: DENTRO, cuenta entero
        suma[FasesFrame.FIN] = 10_000_000L;            // 5 ms/frame FUERA de CPU-busy: no cuenta
        suma[FasesFrame.PREINIT_INICIO] = 8_000_000L;  // 4 ms/frame FUERA: tampoco cuenta
        float est = FasesFrame.cpuEstimadoMs(suma, 2L, 4_000_000L); // submit CPU real = 2 ms/frame
        assertEquals(7.0f, est, 0.0001f,
                "(1 + 10 + 1 + 3 - 10 + 2) ms/frame = 7.0; lo de fuera (FIN, PREINIT) no suma");
        assertEquals(0f, FasesFrame.cpuEstimadoMs(suma, 0L, 4_000_000L), "sin frames no hay media");
        assertEquals(1.5f, FasesFrame.msPorFrame(3_000_000L, 2L), 0.0001f, "3 ms / 2 frames");
    }

    /** 3) Una pausa (>1 s entre marcas) reinicia la ventana como en Perfil. (o_-) */
    @Test
    void unaPausaReiniciaLaVentana() {
        FasesFrame.reiniciarParaTest();
        long t = 1_000_000_000L;
        FasesFrame.marcaEn(FasesFrame.INICIO, t);
        FasesFrame.marcaEn(FasesFrame.G_RENDER_INICIO, t + 5_000_000L);
        assertEquals(5_000_000L, FasesFrame.sumaParaTest(FasesFrame.INICIO), "tramo normal");
        FasesFrame.marcaEn(FasesFrame.LR_INICIO, t + 2_000_000_000L); // pausa de 2 s
        assertEquals(0L, FasesFrame.sumaParaTest(FasesFrame.INICIO),
                "la pausa descarta la ventana: no puede contarse como trabajo del frame");
    }

    /** 4) Los mixins estan en paquete con regla (si no, MixinPlugin los apaga) y cubren las fronteras. (o_-) */
    @Test
    void losMixinsTienenReglaYCubrenLasFronteras() throws Exception {
        String cfg = leer("team/visceral/organellium/mixin/MixinConfig.java");
        assertTrue(cfg.contains("\"sonda\""),
                "falta la regla 'sonda' en RENDER_RULES: MixinPlugin descarta el paquete sin regla");
        String timer = leer("team/visceral/organellium/render/mixin/sonda/FasesFrameTimerMixin.java");
        assertTrue(timer.contains("FasesFrame.INICIO") && timer.contains("FasesFrame.FIN"),
                "FrameTimer tiene que marcar INICIO y FIN de CPU-busy");
        String renderer = leer("team/visceral/organellium/render/mixin/sonda/FasesRendererMixin.java");
        assertTrue(renderer.contains("SUBMIT_INICIO") && renderer.contains("PREINIT_INICIO"),
                "Renderer separa preInit, beginFrame y submit");
        String feed = leer("team/visceral/organellium/render/lighting/VulkanDynLightFeed.java");
        assertTrue(feed.contains("FasesFrame.etapa(") && feed.contains("FasesFrame.HOOK_FIN"),
                "las etapas y el cierre del hook AFTER_SKY tienen que marcar en la sonda");
    }
}
