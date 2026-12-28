// [DELTA] CULLING 2.0 (2026-12-20) - F4/F5: puerta de las politicas de dominio (BE y particulas).
package net.vulkanmod.render.culling;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import team.visceral.organellium.render.be.Vitrina;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CullPolicyTest {

    @ParameterizedTest
    @CsvSource({
            "12, 96, 1.0, 192",
            "12, 96, 0.5, 96",
            "2, 96, 1.0, 96",
            "40, 96, 1.0, 512",
            "12, 300, 1.0, 300",
            "12, 96, 0.0, 96",
            "24, 96, 2.0, 512"
    })
    void beDistanciaDerivadaDeLaVista(int vista, int configurada, float factor, int esperado) {
        assertEquals(esperado, Vitrina.distanciaEfectiva(vista, configurada, factor));
    }

    @Test
    void laSeccionDeEntidadSeBuscaConLaYRelativaDeLaRejilla() throws Exception {
        // Regresion 2026-12-20: `SectionGrid.getSectionAtSectionPos` espera Y relativa a
        // minBuildHeight (0..gridHeight-1); pasarle la Y de seccion del mundo (p.ej. 6 para y=100)
        // caia en otra seccion (o en null) y ocultaba TODAS las entidades en el frustum.
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/net/vulkanmod/render/culling/EntityCulling.java"));
        org.junit.jupiter.api.Assertions.assertFalse(src.contains("getSectionAtSectionPos("),
                "EntityCulling no debe usar getSectionAtSectionPos con Y de seccion del mundo");
        assertTrue(src.contains("getSectionAtBlockPos("),
                "EntityCulling debe resolver la seccion con getSectionAtBlockPos (resta minBuildHeight)");
    }

    @Test
    void presupuestoDeParticulasConHisteresis() {
        ParticleCull.Presupuesto p = new ParticleCull.Presupuesto(100, 400);
        assertEquals(100, p.ajustar(0), "sin cola se queda en la base");
        assertEquals(150, p.ajustar(500), "sube x1,5 con cola");
        int baja1 = p.ajustar(0);
        int baja2 = p.ajustar(0);
        assertTrue(baja1 < 150 && baja1 > 100, "baja de a poco");
        assertTrue(baja2 < baja1 && baja2 >= 100, "vuelve con calma a la base");
        for (int i = 0; i < 30; i++) {
            p.ajustar(10_000);
        }
        assertEquals(400, p.actual(), "respeta el techo");
        for (int i = 0; i < 200; i++) {
            p.ajustar(0);
        }
        assertEquals(100, p.actual(), "vuelve exactamente a la base");
        ParticleCull.Presupuesto apagado = new ParticleCull.Presupuesto(0, 100);
        assertEquals(0, apagado.ajustar(1000), "base 0 = sin presupuesto");
    }
}
