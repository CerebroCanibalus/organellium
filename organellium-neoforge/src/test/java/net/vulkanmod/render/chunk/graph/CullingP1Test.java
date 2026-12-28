// [DELTA] LUMINA PERF (2026-12-21) - GATE DE P1: CULLING 2.0 (`setup` 0.29 -> 0.08 ms).
//
// POR QUE EXISTE: P1 quito 4 cosas del hilo de render en `setupRenderer`:
//   1. el bucle de 10.584 secciones que copiaba `visibility`/banderas al snapshot cada frame
//      (ahora `SectionGrid.graphVis`/`graphFlags`/`graphFrame` son un espejo plano que los setters
//      de `RenderSection` mantienen);
//   2. el `LinkedHashSet<RenderSection>` `pendingRebuilds` (hasta 6.500 entradas) y los 3 barridos
//      de `rebuildQueue` por frame (ahora una cola plana de indices con tope y parada O(1) bajo
//      presion de vuelta);
//   3. el recorrido de las 10.584 banderas `visited` (ahora el solver devuelve `order` en orden
//      BFS, que ademas restaura el orden del `sectionQueue` viejo);
//   4. el octree del frustum (solo lo lee el BFS sincrono).
// La puerta fija el contrato para que vuelva si alguien lo deshace. (o_-)
package net.vulkanmod.render.chunk.graph;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.build.task.CompiledSection;
import org.junit.jupiter.api.Test;

class CullingP1Test {

    private static final Path JAVA = Path.of("src/main/java");
    private static final Path GRAFO = JAVA.resolve("net/vulkanmod/render/chunk/graph/SectionGraph.java");

    private static String leer(Path p) throws Exception {
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    private static String bloque(String src, String desde, String hasta) {
        int a = src.indexOf(desde);
        assertTrue(a >= 0, "no esta: " + desde);
        int b = src.indexOf(hasta, a);
        assertTrue(b > a, "no esta despues de " + desde + ": " + hasta);
        return src.substring(a, b);
    }

    /** 1) El espejo plano se escribe en CADA setter que cambia el estado volatil. (o_-) */
    @Test
    void elEspejoPlanoSeActualizaEnCadaSetter() {
        RenderSection s = new RenderSection(0, 0, 0, 16);
        long[] vis = new long[1];
        byte[] flags = new byte[1];
        int[] frames = new int[]{-1};
        s.bindGraphMirror(vis, flags, frames, 0);
        assertEquals(SectionGraphSolver.FLAG_EMPTY | SectionGraphSolver.FLAG_DIRTY, flags[0],
                "estado inicial: vacia y sucia (mismo byte que producia el bucle viejo)");

        s.setVisibility(0x0123456789ABCDEFL);
        assertEquals(0x0123456789ABCDEFL, vis[0], "visibility va al espejo (o_-)");

        s.setCompiledSection(new CompiledSection());
        assertTrue((flags[0] & SectionGraphSolver.FLAG_COMPILED) != 0, "compilada (o_-)");

        s.setCompletelyEmpty(false);
        assertTrue((flags[0] & SectionGraphSolver.FLAG_EMPTY) == 0, "deja de estar vacia (o_-)");

        s.setContainsBlockEntities(true);
        assertTrue((flags[0] & SectionGraphSolver.FLAG_HAS_BE) != 0, "BE (o_-)");

        s.setNotDirty();
        assertTrue((flags[0] & SectionGraphSolver.FLAG_DIRTY) == 0, "limpia (o_-)");
        assertTrue((flags[0] & SectionGraphSolver.FLAG_DIRTY_PLAYER) == 0, "y sin jugador (o_-)");

        s.setDirty(true);
        assertTrue((flags[0] & SectionGraphSolver.FLAG_DIRTY) != 0, "sucia (o_-)");
        assertTrue((flags[0] & SectionGraphSolver.FLAG_DIRTY_PLAYER) != 0, "sucia por jugador (o_-)");

        s.setLastFrame(42);
        assertEquals(42, frames[0], "lastFrame va al espejo plano (o_-)");
        assertEquals(42, s.getLastFrame(), "y getLastFrame lee de ahi (o_-)");
    }

    /** 2) El solver devuelve `order` (BFS) y `dirtyPlayer` (subconjunto de `dirty`). (o_-) */
    @Test
    void elSolverDevuelveOrdenBfsYSuciosDeJugador() {
        int n = 4;
        int[] x = {0, 16, 32, 16};
        int[] y = {0, 0, 0, 16};
        int[] z = {0, 0, 0, 0};
        int[] adj = new int[n * 6];
        java.util.Arrays.fill(adj, -1);
        adj[0 * 6 + 5] = 1;      // 0 --EAST--> 1
        adj[1 * 6 + 4] = 0;
        adj[1 * 6 + 5] = 2;      // 1 --EAST--> 2
        adj[2 * 6 + 4] = 1;
        adj[1 * 6 + 1] = 3;      // 1 --UP----> 3
        adj[3 * 6 + 0] = 1;
        long[] vis = {-1L, -1L, -1L, -1L};
        byte[] flags = {
                SectionGraphSolver.FLAG_COMPILED | SectionGraphSolver.FLAG_EMPTY
                        | SectionGraphSolver.FLAG_DIRTY,
                SectionGraphSolver.FLAG_COMPILED,
                SectionGraphSolver.FLAG_COMPILED | SectionGraphSolver.FLAG_EMPTY,
                SectionGraphSolver.FLAG_COMPILED | SectionGraphSolver.FLAG_DIRTY
                        | SectionGraphSolver.FLAG_DIRTY_PLAYER};
        SectionGraphSolver.Snapshot snap = new SectionGraphSolver.Snapshot(n, 0, x, y, z, adj, vis, flags,
                false, 0, true, false, 0, 0, 0, 0, false, new float[24], 0, 0, 0, 9);
        SectionGraphSolver.Result r = SectionGraphSolver.solve(snap);
        assertEquals("[0, 1, 3, 2]", java.util.Arrays.toString(r.order),
                "order es la cola BFS: 0 -> 1 -> (dir 0..5) 3 UP -> 2 EAST (o_-)");
        assertArrayEquals(new int[]{0, 3}, r.dirty, "dirty sigue igual (o_-)");
        assertArrayEquals(new int[]{3}, r.dirtyPlayer, "dirtyPlayer solo los del jugador (o_-)");
        assertTrue(r.visited[0] && r.visited[3], "visited booleano se conserva para los tests (o_-)");
    }

    /** 3) Sin LinkedHashSet ni re-barrido de la rejilla; frustum solo en el camino sincrono. (o_-) */
    @Test
    void sinHashSetNiBarridoDeRejillaYFrustumSoloSincrono() throws Exception {
        String grafo = leer(GRAFO);
        String codigo = grafo.replaceAll("(?m)//.*$", "");
        assertFalse(codigo.contains("LinkedHashSet<RenderSection>"), "pendingRebuilds era el HashSet (o_-)");
        assertTrue(codigo.contains("private final int[] pendCola;"), "cola plana de indices (o_-)");
        assertTrue(codigo.contains("this.encolarDirty(dirty)"), "el pase de encolado es por `dirty` (o_-)");
        String retry = bloque(codigo, "private void retryPendingRebuilds()", "private boolean notInFrustum");
        assertTrue(retry.contains("!this.taskDispatcher.canSchedule()"),
                "bajo presion de vuelta el reintento es O(1) (o_-)");
        String update = bloque(codigo, "public void update(Camera camera", "private boolean launchAsync");
        int iLaunch = update.indexOf("launchAsync(");
        int iFrustum = update.indexOf("updateFrustumVisibility(");
        assertTrue(iLaunch >= 0 && iFrustum > iLaunch,
                "el octree del frustum va DESPUES del retorno async: solo lo lee el BFS sincrono (o_-)");
        String launch = bloque(codigo, "private boolean launchAsync", "private static int idx");
        assertTrue(launch.contains("this.sectionGrid.graphVis") && launch.contains("this.sectionGrid.graphFlags"),
                "launchAsync lee el espejo plano, no rearma arrays (o_-)");
        assertFalse(launch.contains("pool.flags["), "el snapshot ya no tiene arrays propios de estado (o_-)");
        String seccion = leer(JAVA.resolve("net/vulkanmod/render/chunk/RenderSection.java"));
        for (String setter : new String[]{"setNotDirty()", "setVisibility(long", "setCompletelyEmpty(boolean",
                "setContainsBlockEntities(boolean", "setDirty(boolean", "setCompiledSection(CompiledSection"}) {
            String cuerpo = bloque(seccion, setter, "}");
            assertTrue(cuerpo.contains("syncGraphMirror()"), setter + " tiene que sincronizar el espejo (o_-)");
        }
    }

    /** 4) La visibilidad se escribe ANTES de la bandera COMPILED (estado intermedio = abierto). (o_-) */
    @Test
    void laVisibilidadVaAntesQueLaBanderaCompiled() throws Exception {
        String compilado = leer(JAVA.resolve("net/vulkanmod/render/chunk/build/task/CompileResult.java"));
        int iVis = compilado.indexOf("renderSection.setVisibility(");
        int iComp = compilado.indexOf("renderSection.setCompiledSection(");
        assertTrue(iVis >= 0 && iComp > iVis,
                "visibilidad primero: asi el worker nunca ve `compiled` con la visibilidad vieja (o_-)");
        String seccion = leer(JAVA.resolve("net/vulkanmod/render/chunk/RenderSection.java"));
        String sync = bloque(seccion, "private void syncGraphMirror()", "public int xOffset()");
        int iFlags = sync.indexOf("this.graphFlags[this.graphIdx] = f;");
        int iVis2 = sync.indexOf("this.graphVis[this.graphIdx] = this.visibility;");
        assertTrue(iFlags >= 0 && iVis2 > iFlags,
                "syncGraphMirror escribe flags y despues visibilidad (orden seguro, ver CompileResult) (o_-)");
        // El byte de banderas sigue las constantes de SectionGraphSolver: no copias locales. (o_-)
        assertTrue(seccion.contains("SectionGraphSolver.FLAG_COMPILED")
                && seccion.contains("SectionGraphSolver.FLAG_DIRTY_PLAYER"));
    }
}
