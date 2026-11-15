// [DELTA] (2026-11-14) - Module: neoforge
//
// LA PUERTA DEL MEDIDOR DE FRAME (`Perfil`).
//
// QUE PRUEBA: (1) la aritmetica del histograma de percentiles, que es lo unico con logica no obvia; y
// (2) que la sonda esta ENGANCHADA donde dice el documento — el cierre de frame y las cinco piezas.
// Esa segunda parte es textual a proposito: el 2026-11-14 un binding nuevo en un compute se quedo sin
// su descriptor y la pieza simplemente NO CORRIA sin que ningun test dijera nada (landmine 119).
//
// Lo que NO puede probar: que los numeros sean los de TU maquina. Para eso hay que correr el cliente
// (`master-test.bat perfil`) y leer la tabla.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.sonda;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PerfilTest {

    private static final Path RAIZ = Path.of("src/main/java");

    @Test
    void elPercentilSaleDelHistograma() {
        int[] hist = new int[256];
        // Todos los frames entre 3,00 y 3,25 ms (bin 12): los tres percentiles caen ahi.
        hist[12] = 100;
        assertEquals(3.125f, Perfil.percentil(hist, 100, 0.50f), 0.001f);
        assertEquals(3.125f, Perfil.percentil(hist, 100, 0.95f), 0.001f);
        assertEquals(3.125f, Perfil.percentil(hist, 100, 0.99f), 0.001f);
    }

    @Test
    void elPercentilSeparaLaCola() {
        int[] hist = new int[256];
        // 90 frames rapidos (bin 0 = 0,00-0,25 ms) y 10 lentos (bin 100 = 25,00-25,25 ms).
        hist[0] = 90;
        hist[100] = 10;
        assertEquals(0.125f, Perfil.percentil(hist, 100, 0.50f), 0.001f, "la mediana esta en la masa rapida");
        assertEquals(0.125f, Perfil.percentil(hist, 100, 0.89f), 0.001f);
        assertEquals(25.125f, Perfil.percentil(hist, 100, 0.95f), 0.001f, "p95 ya cae en la cola lenta");
        assertEquals(25.125f, Perfil.percentil(hist, 100, 0.99f), 0.001f);
    }

    @Test
    void sinFramesElPercentilEsCero() {
        assertEquals(0f, Perfil.percentil(new int[256], 0, 0.5f), 0.0001f);
    }

    @Test
    void laSondaEstaEnganchadaDondeDiceElDocumento() throws Exception {
        // [DELTA] (2026-11-14) El enganche vive en `VulkanDynLightFeed` (AFTER_SKY, una vez por frame) y
        // NO en `DefaultMainPass`: ese fichero es del track RENDER-VULKAN y no se commitea (landmine 47).
        String feed = leer("team/visceral/organellium/render/lighting/VulkanDynLightFeed.java");
        assertTrue(feed.contains("Perfil.frame()"),
                "el feed no llama a Perfil.frame(): la sonda no publicaria NADA");
        assertTrue(feed.contains("Stage.AFTER_SKY"),
                "el enganche tiene que estar en AFTER_SKY (una vez por frame)");

        String campo = leer("team/visceral/organellium/render/lighting/OrganelliumField.java");
        for (String pieza : new String[]{"CAMPO", "HORNEADO", "SPLAT", "BLUR", "ESCALERA"}) {
            assertTrue(campo.contains("Perfil." + pieza),
                    "la pieza " + pieza + " no esta medida en OrganelliumField");
        }

        String terreno = leer("team/visceral/organellium/render/chunk/DefaultChunkRenderer.java");
        assertTrue(terreno.contains("Perfil.TERRENO"),
                "el submit del terreno no esta medido: el 'resto' se comeria su tiempo");
    }

    private static String leer(String relativo) throws Exception {
        Path p = RAIZ.resolve(relativo.replace('/', java.io.File.separatorChar));
        assertTrue(Files.exists(p), "no existe " + p + " (el test corre en el modulo organellium-neoforge)");
        return Files.readString(p);
    }
}