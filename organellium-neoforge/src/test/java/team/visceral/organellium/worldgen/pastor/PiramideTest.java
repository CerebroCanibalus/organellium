// [DELTA] (2026-10-28) SONDA de la PIRAMIDE (ADR-0021 v2): vuelca la tabla de dependencias REAL.
//
// POR QUE: el diseno de la ola por centro necesita SABER, no suponer:
//   - `accumulatedDependencies().asList()` del paso a FULL = la tabla que usa `ChunkLevel` para la
//     escalera de tickets (indice = distancia Chebyshev, valor = status exigido a esa distancia).
//   - `getAccumulatedRadiusOf(S)` = radio al que `scheduleLayer` aplica el status S
//     (`getRadiusForLayer`) -> el TAMANO REAL de cada capa, de ahi sale la concurrencia maxima.
//   - `directDependencies().asList()` de cada paso = lo que `WorldGenRegion.getChunk` exige por
//     distancia desde el chunk que se genera (la fuente del "Requested chunk unavailable").
// Se escribe a build/piramide.txt porque el stdout de los tests va capturado en el XML. (o_o)
package team.visceral.organellium.worldgen.pastor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;

class PiramideTest {

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
    }

    @Test
    void volcarTablaDeDependencias() throws IOException {
        StringBuilder sb = new StringBuilder();
        ChunkStep full = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FULL);

        sb.append("== PIRAMIDE (GENERATION) ==\n");
        sb.append("RADIUS_AROUND_FULL=").append(ChunkLevel.RADIUS_AROUND_FULL_CHUNK)
                .append(" MAX_LEVEL=").append(ChunkLevel.MAX_LEVEL).append('\n');
        sb.append("FULL accumulated by radius: ").append(full.accumulatedDependencies().asList()).append('\n');
        sb.append("FULL accumulated radius: ").append(full.accumulatedDependencies().getRadius()).append('\n');

        for (ChunkStatus status : ChunkStatus.getStatusList()) {
            ChunkStep paso = ChunkPyramid.GENERATION_PYRAMID.getStepTo(status);
            sb.append(String.format("%-20s idx=%2d  directR=%d  accRad(FULL)=%2d  byStatus=%2d  capa=%-3d  direct=%s%n",
                    status.getName(),
                    status.getIndex(),
                    paso.directDependencies().getRadius(),
                    full.getAccumulatedRadiusOf(status),
                    ChunkLevel.byStatus(status),
                    areaDeCapa(full.getAccumulatedRadiusOf(status)),
                    paso.directDependencies().asList()));
        }

        sb.append("\n== ESCALERA de tickets (nivel -> status permitido) ==\n");
        for (int k = 0; k <= ChunkLevel.RADIUS_AROUND_FULL_CHUNK + 2; k++) {
            ChunkStatus s = ChunkLevel.generationStatus(33 + k);
            sb.append("nivel ").append(33 + k).append(" (33+").append(k).append(") -> ")
                    .append(s == null ? "null" : s.getName()).append('\n');
        }

        System.out.println(sb);
        Files.writeString(Path.of("build", "piramide.txt"), sb.toString());
    }

    /** (2r+1)^2 = cuantas posiciones toca una capa de radio r. (mu_mu) */
    private static int areaDeCapa(int r) {
        return (2 * r + 1) * (2 * r + 1);
    }
}