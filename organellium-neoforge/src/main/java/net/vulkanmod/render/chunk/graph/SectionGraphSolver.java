// [DELTA] CULLING 2.0 (2026-12-20) - F2: BFS puro sobre un snapshot inmutable.
package net.vulkanmod.render.chunk.graph;

import net.vulkanmod.render.culling.FrustumPlanes;

/**
 * [DELTA] CULLING 2.0 (2026-12-20) - El BFS del grafo de secciones como funcion pura.
 *
 * <p>Entrada: un {@link Snapshot} inmutable (posiciones, adyacencia, visibilidad, planos, niebla).
 * Salida: {@link Result} con las secciones visitadas y los motivos. Sin estado global, sin tocar
 * {@code RenderSection}: el hilo de render aplica el resultado mas tarde. (o_O)</p>
 *
 * <p>Reproduce el contrato del grafo viejo: BFS direccional (o espectador), tope opcional de
 * cambios de direccion, corte por niebla y por frustum, y la regla nueva de F1: seccion sin dato =
 * todas las caras. (o_-)</p>
 */
public final class SectionGraphSolver {

    public static final byte FLAG_COMPILED = 1;
    public static final byte FLAG_EMPTY = 2;
    public static final byte FLAG_HAS_BE = 4;
    public static final byte FLAG_DIRTY = 8;
    public static final byte FLAG_DIRTY_PLAYER = 16;

    private static final int DIRS = 6;

    private SectionGraphSolver() {
    }

    /** Snapshot inmutable de la rejilla para un BFS. (o_-) */
    public static final class Snapshot {
        public final int n;
        public final int startIndex;
        public final int[] x, y, z;
        public final int[] adj;          // n * 6, direcciones GraphDirections (-1 = sin vecino)
        public final long[] visibility;  // VisGraph por seccion
        public final byte[] flags;
        public final boolean directional;
        public final int directionLimit; // 0 = sin tope
        public final boolean unknownOpen;
        public final boolean fogActive;
        public final double fogLimitSq;
        public final double fogCamX, fogCamY, fogCamZ;
        public final boolean hasPlanes;
        public final float[] planes;
        public final double planeCamX, planeCamY, planeCamZ;
        public final int generation;
        /**
         * [DELTA] LUMINA PERF (2026-12-20): el snapshot reutiliza arrays del pool de SectionGraph;
         * `inUse` lo libera el worker al terminar (o al descartarlo por viejo). (o_-)
         */
        public volatile boolean inUse = true;

        public Snapshot(int n, int startIndex, int[] x, int[] y, int[] z, int[] adj,
                        long[] visibility, byte[] flags, boolean directional, int directionLimit,
                        boolean unknownOpen, boolean fogActive, double fogLimitSq,
                        double fogCamX, double fogCamY, double fogCamZ,
                        boolean hasPlanes, float[] planes,
                        double planeCamX, double planeCamY, double planeCamZ, int generation) {
            this.n = n;
            this.startIndex = startIndex;
            this.x = x;
            this.y = y;
            this.z = z;
            this.adj = adj;
            this.visibility = visibility;
            this.flags = flags;
            this.directional = directional;
            this.directionLimit = directionLimit;
            this.unknownOpen = unknownOpen;
            this.fogActive = fogActive;
            this.fogLimitSq = fogLimitSq;
            this.fogCamX = fogCamX;
            this.fogCamY = fogCamY;
            this.fogCamZ = fogCamZ;
            this.hasPlanes = hasPlanes;
            this.planes = planes;
            this.planeCamX = planeCamX;
            this.planeCamY = planeCamY;
            this.planeCamZ = planeCamZ;
            this.generation = generation;
        }
    }

    /** Resultado: indices de nodos visibles/no vacios, con BE, sucios y motivos. (o_-) */
    public static final class Result {
        public final int generation;
        public final int[] visible;       // nodos no vacios visibles
        public final int[] blockEntities; // nodos con BE visibles
        public final int[] dirty;         // nodos sucios visibles (a reagendar)
        /** [DELTA] LUMINA PERF (2026-12-21): subconjunto de `dirty` con FLAG_DIRTY_PLAYER. (o_-) */
        public final int[] dirtyPlayer;
        public final boolean[] visited;   // todos los visitados (incl. vacios)
        /**
         * [DELTA] LUMINA PERF (2026-12-21): LOS VISITADOS EN ORDEN BFS (la `cola` del solver).
         * `visited` es un booleano indexado por seccion: recorrerlo obligaba al render thread a
         * barrer las 10.584 entradas cada frame. `order` trae SOLO los visitados (~3.500) y en el
         * MISMO orden que el recorrido sincrono viejo (el `sectionQueue` alimenta el sort de
         * translucidos, que mira las primeras secciones). (o_-)
         */
        public final int[] order;
        public final int visitadas, frustum, niebla, direccion, desconocidas, bloqueadas;
        public final int nonEmpty;

        Result(int generation, int[] visible, int[] blockEntities, int[] dirty, int[] dirtyPlayer,
               boolean[] visited,
               int[] order,
               int visitadas, int frustum, int niebla, int direccion, int desconocidas,
               int bloqueadas, int nonEmpty) {
            this.generation = generation;
            this.visible = visible;
            this.blockEntities = blockEntities;
            this.dirty = dirty;
            this.dirtyPlayer = dirtyPlayer;
            this.visited = visited;
            this.order = order;
            this.visitadas = visitadas;
            this.frustum = frustum;
            this.niebla = niebla;
            this.direccion = direccion;
            this.desconocidas = desconocidas;
            this.bloqueadas = bloqueadas;
            this.nonEmpty = nonEmpty;
        }
    }

    public static Result solve(Snapshot s) {
        final int n = s.n;
        final int[] cola = new int[Math.max(1, n)];
        int qHead = 0;
        int qTail = 0;

        final boolean[] seen = new boolean[n];
        final byte[] sourceDirs = new byte[n];
        final byte[] directions = new byte[n];
        final byte[] directionChanges = new byte[n];
        final byte[] steps = new byte[n];
        final int[] mainDir = new int[n];

        final int[] visible = new int[Math.max(1, n)];
        final int[] blockEntities = new int[Math.max(1, n)];
        final int[] dirty = new int[Math.max(1, n)];
        final int[] dirtyPlayer = new int[Math.max(1, n)];
        int vCount = 0, beCount = 0, dCount = 0, dpCount = 0;

        int cVisitadas = 0, cFrustum = 0, cNiebla = 0, cDireccion = 0;
        int cDesconocidas = 0, cBloqueadas = 0;

        if (s.startIndex >= 0 && s.startIndex < n) {
            seen[s.startIndex] = true;
            mainDir[s.startIndex] = 7;
            sourceDirs[s.startIndex] = (byte) (1 << 7);
            directions[s.startIndex] = (byte) 0xFF;
            directionChanges[s.startIndex] = 0;
            steps[s.startIndex] = 0;
            cola[qTail++] = s.startIndex;
        }

        final int maxChanges = s.directionLimit <= 0 ? Integer.MAX_VALUE : s.directionLimit - 1;

        while (qHead < qTail) {
            int node = cola[qHead++];
            cVisitadas++;

            // frustum / niebla (mismo orden que SectionGraph.notInFrustum). (o_-)
            if (s.fogActive) {
                double dx = (s.x[node] + 8.0) - s.fogCamX;
                double dy = (s.y[node] + 8.0) - s.fogCamY;
                double dz = (s.z[node] + 8.0) - s.fogCamZ;
                if (dx * dx + dy * dy + dz * dz > s.fogLimitSq) {
                    cNiebla++;
                    continue;
                }
            }
            if (s.hasPlanes && !FrustumPlanes.visible(s.planes,
                    (float) (s.x[node] - s.planeCamX),
                    (float) (s.y[node] - s.planeCamY),
                    (float) (s.z[node] - s.planeCamZ),
                    (float) (s.x[node] + 16 - s.planeCamX),
                    (float) (s.y[node] + 16 - s.planeCamY),
                    (float) (s.z[node] + 16 - s.planeCamZ))) {
                cFrustum++;
                continue;
            }

            if (s.directional && directionChanges[node] > maxChanges) {
                cDireccion++;
                continue;
            }

            byte flags = s.flags[node];
            boolean compiled = (flags & FLAG_COMPILED) != 0;
            boolean empty = (flags & FLAG_EMPTY) != 0;

            if (!empty) {
                visible[vCount++] = node;
                if ((flags & FLAG_HAS_BE) != 0) {
                    blockEntities[beCount++] = node;
                }
            }
            if ((flags & FLAG_DIRTY) != 0) {
                dirty[dCount++] = node;
                if ((flags & FLAG_DIRTY_PLAYER) != 0) {
                    dirtyPlayer[dpCount++] = node;
                }
            }

            byte dirs = visibilityDirs(s, node, sourceDirs[node]);
            if (!compiled) {
                if (s.unknownOpen) {
                    if (dirs != (byte) 0xFF) {
                        dirs = (byte) 0xFF; // F1: seccion sin dato = todas las caras. (o_-)
                    }
                    cDesconocidas++;
                } else {
                    cBloqueadas++;
                }
            }

            if (s.directional) {
                dirs = (byte) (dirs & directions[node]);
            } else {
                // camino espectador: adjDirs reales (vecinos existentes) & direcciones. (o_-)
                int adjMask = 0;
                for (int dir = 0; dir < DIRS; dir++) {
                    if (s.adj[node * DIRS + dir] >= 0) {
                        adjMask |= 1 << dir;
                    }
                }
                dirs = (byte) (adjMask & directions[node]);
            }

            for (int dir = 0; dir < DIRS; dir++) {
                if ((dirs & (1 << dir)) == 0) {
                    continue;
                }
                int rel = s.adj[node * DIRS + dir];
                if (rel < 0) {
                    continue;
                }
                int opposite = dir ^ 1;
                boolean added = false;
                if (!seen[rel]) {
                    seen[rel] = true;
                    mainDir[rel] = dir;
                    sourceDirs[rel] = (byte) (1 << dir);
                    final byte st = (byte) (steps[node] + 1);
                    directionChanges[rel] = (byte) (st < 10 ? 0 : 127);
                    steps[rel] = st;
                    directions[rel] = (byte) (directions[node] & ~(1 << opposite));
                    cola[qTail++] = rel;
                    added = true;
                }
                sourceDirs[rel] |= (byte) (1 << dir);
                boolean increase = (sourceDirs[node] & (1 << dir)) == 0 && !empty;
                byte dc = increase ? (byte) (directionChanges[node] + 1) : directionChanges[node];
                if (dc < directionChanges[rel]) {
                    directionChanges[rel] = dc;
                }
            }
        }

        return new Result(s.generation,
                java.util.Arrays.copyOf(visible, vCount),
                java.util.Arrays.copyOf(blockEntities, beCount),
                java.util.Arrays.copyOf(dirty, dCount),
                java.util.Arrays.copyOf(dirtyPlayer, dpCount),
                seen,
                java.util.Arrays.copyOf(cola, qTail),
                cVisitadas, cFrustum, cNiebla, cDireccion, cDesconocidas, cBloqueadas,
                vCount);
    }

    private static byte visibilityDirs(Snapshot s, int node, byte sourceDirs) {
        int sources = sourceDirs & 0xFF;
        if ((sources & (1 << 7)) != 0) {
            return (byte) 0xFF; // nodo inicial: todas las caras. (o_-)
        }
        byte dirs = 0;
        long vis = s.visibility[node];
        for (int dir = 0; dir < 6; dir++) {
            if ((sources & (1 << dir)) == 0) {
                continue;
            }
            int opposite = dir ^ 1;
            dirs |= (byte) (vis >>> (opposite << 3));
        }
        return dirs;
    }
}
