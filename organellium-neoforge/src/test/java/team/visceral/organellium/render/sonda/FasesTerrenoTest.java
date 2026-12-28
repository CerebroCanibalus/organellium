// [DELTA] LUMINA PERF (2026-12-21) - GATE DEL DETALLE DE `terreno` (split CPU + marcas GPU del opaco).
//
// POR QUE EXISTE: el pase de terreno se mide con dos instrumentos nuevos (F1/G0): el detalle CPU de
// `FasesFrame` (`muerta/opaca/translucida` + `bind/tabla/lista/fade`) y las marcas GPU
// `M_TERRENO_INICIO/FIN` del `FrameTimer` (`GPU opaco: antes/terreno/despues`). Si las constantes o
// los emisores se desalinean, la linea publica ceros o se cae una fase entera sin avisar. (o_-)
// ASCII puro.
package team.visceral.organellium.render.sonda;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import net.vulkanmod.vulkan.FrameTimer;
import org.junit.jupiter.api.Test;

class FasesTerrenoTest {

    private static final Path JAVA = Path.of("src/main/java");

    private static String leer(String rel) throws Exception {
        Path p = JAVA.resolve(rel);
        assertTrue(Files.exists(p), "no existe " + p);
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    /** 1) Cada cubo de detalle suma su tiempo por separado y `reiniciar` los deja a cero. (o_-) */
    @Test
    void elDetalleSumaPorCuboYSeReinicia() {
        FasesFrame.reiniciarParaTest();
        FasesFrame.sumaDetEn(FasesFrame.D_MUERTA, 1_500_000L);
        FasesFrame.sumaDetEn(FasesFrame.D_OPACA, 2_500_000L);
        FasesFrame.sumaDetEn(FasesFrame.D_TRANSLUCIDA, 700_000L);
        FasesFrame.sumaDetEn(FasesFrame.D_TABLA, 800_000L);
        FasesFrame.sumaDetEn(FasesFrame.D_BIND, 200_000L);

        assertEquals(1_500_000L, FasesFrame.detalleParaTest(FasesFrame.D_MUERTA), "muerta");
        assertEquals(2_500_000L, FasesFrame.detalleParaTest(FasesFrame.D_OPACA), "opaca");
        assertEquals(700_000L, FasesFrame.detalleParaTest(FasesFrame.D_TRANSLUCIDA), "translucida");
        assertEquals(800_000L, FasesFrame.detalleParaTest(FasesFrame.D_TABLA), "tabla");
        assertEquals(200_000L, FasesFrame.detalleParaTest(FasesFrame.D_BIND), "bind");
        assertEquals(0L, FasesFrame.detalleParaTest(FasesFrame.D_FADE), "sin dato = 0");

        FasesFrame.reiniciarParaTest();
        assertEquals(0L, FasesFrame.detalleParaTest(FasesFrame.D_OPACA), "reiniciar limpia los cubos");
        assertEquals(0L, FasesFrame.detalleParaTest(FasesFrame.D_TABLA), "reiniciar limpia los cubos");
    }

    /** 2) Las marcas GPU del opaco son consecutivas tras `M_PRE_CAMPO`, caben en el pool y tienen
     *  emisores en `WorldRenderer`/`TableDraw`; `FrameTimer` publica el sub-reparto. (o_-) */
    @Test
    void lasMarcasGpuDelOpacoYSuEmisorEstanCableados() throws Exception {
        assertEquals(FrameTimer.M_PRE_CAMPO + 1, FrameTimer.M_TERRENO_INICIO,
                "marca consecutiva tras M_PRE_CAMPO");
        assertEquals(FrameTimer.M_TERRENO_INICIO + 1, FrameTimer.M_TERRENO_FIN,
                "marcas consecutivas");
        assertTrue(FrameTimer.M_TERRENO_FIN < FrameTimer.MARCAS,
                "la ultima marca tiene que caber en `MARCAS`");

        String world = leer("net/vulkanmod/render/chunk/WorldRenderer.java");
        assertTrue(world.contains("FrameTimer.M_TERRENO_INICIO") && world.contains("FrameTimer.M_TERRENO_FIN"),
                "WorldRenderer tiene que escribir las dos marcas GPU del opaco");
        assertTrue(world.contains("FasesFrame.D_MUERTA") && world.contains("FasesFrame.D_OPACA")
                        && world.contains("FasesFrame.D_TRANSLUCIDA"),
                "WorldRenderer tiene que partir `terreno` en muerta/opaca/translucida");
        assertTrue(world.contains("TableDraw.reservar") && world.contains("TableDraw.despacharLote")
                        && world.contains("TableDraw.dibujar") && world.contains("FasesFrame.D_TABLA"),
                "WorldRenderer tiene que grabar el lote de tabla y medirlo en D_TABLA");
        String draws = leer("net/vulkanmod/render/chunk/buffer/DrawBuffers.java");
        assertTrue(draws.contains("FasesFrame.D_LISTA"), "DrawBuffers tiene que medir la lista de CPU");
        String timer = leer("net/vulkanmod/vulkan/FrameTimer.java");
        assertTrue(timer.contains("GPU opaco:") && timer.contains("subOpaco("),
                "FrameTimer tiene que publicar el sub-reparto de opaco");
    }
}
