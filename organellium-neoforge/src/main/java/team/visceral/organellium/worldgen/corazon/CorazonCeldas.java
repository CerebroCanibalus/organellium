// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.corazon;

/**
 * [DELTA] I1: LA CELDA DEL CORAZON. Una sola geometria para los tres (el Corazon, la region del
 * lattice y el lote del dispatcher): <b>4x4 chunks alineados</b>.
 *
 * <p>POR QUE 4x4: el productor regional del coral produce 4x4 chunks ({@code REGION_AXIS}) y el
 * dispatcher agrupa en 4x4 ({@code BATCH_AXIS=2}) =&gt; si la celda fuese otra cosa, habria dos
 * geometrias y un halo de mas. Con la celda = la region, el lattice de la celda cubre la celda
 * EXACTA (el "+1" de las esquinas es el halo, y son las esquinas de la celda vecina) =&gt; sin
 * costuras.
 *
 * <p>LA ALINEACION: la celda se decide con {@code chunkX & 3} (y {@code & ~3} para el origen) =&gt;
 * <b>una sola celda por zona</b>, sin "casi la misma region" ni duenos cruzados. El desempate de
 * orden es la coordenada de la celda (determinista).
 */
public final class CorazonCeldas {

    /** Chunks por lado de la celda (= {@code REGION_AXIS} del productor del coral).
     *
     * <p>[DELTA] (2026-10-26) B2: configurable (`organellium.coral.celda.lado`, default 4 =
     * hoy). Potencia de 2 (la alineacion por mascara lo exige), maximo 8 (la mascara de
     * `CeldaSync` es de 64 bits). PENDIENTE para activar 8: cobertura multi-region del
     * lattice (ver `docs/plans/coral-fusion.md` §3); con 4 IDENTICO a siempre.
     */
    public static final int LADO = lado();

    private static int lado() {
        int l = Math.max(1, Integer.getInteger("organellium.coral.celda.lado", 4));
        if (Integer.bitCount(l) != 1 || l > 8) {
            return 4;
        }
        return l;
    }

    /** El desplazamiento del bit de celda (log2 de LADO, para `CeldaSync.bit`). */
    public static final int DESPLAZAMIENTO = Integer.numberOfTrailingZeros(LADO);

    /** La mascara de alineacion (4 = potencia de 2). */
    public static final int MASCARA = LADO - 1;

    private CorazonCeldas() {
    }

    /**
     * [DELTA] La celda (el origen en CHUNKS, ya alineado a 4).
     */
    public record Celda(int chunkX, int chunkZ) implements Comparable<Celda> {

        public int minBlockX() {
            return this.chunkX << 4;
        }

        public int minBlockZ() {
            return this.chunkZ << 4;
        }

        /** El lado en bloques de la celda (64). */
        public int ladoBloques() {
            return LADO << 4;
        }

        /** Si un chunk cae dentro de la celda. */
        public boolean contiene(int cx, int cz) {
            return cx >= this.chunkX && cx < this.chunkX + LADO
                    && cz >= this.chunkZ && cz < this.chunkZ + LADO;
        }

        /** La clave estable (para mapas y para el orden determinista). */
        public long clave() {
            return ((long) this.chunkX << 32) ^ (this.chunkZ & 0xFFFFFFFFL);
        }

        @Override
        public int compareTo(Celda otra) {
            int c = Integer.compare(this.chunkX, otra.chunkX);
            return c != 0 ? c : Integer.compare(this.chunkZ, otra.chunkZ);
        }

        @Override
        public String toString() {
            return "celda[" + this.chunkX + "," + this.chunkZ + "]";
        }
    }

    /** [DELTA] La celda de un chunk (alineada a 4: los 4x4 chunks comparten celda). */
    public static Celda de(int chunkX, int chunkZ) {
        return new Celda(chunkX & ~MASCARA, chunkZ & ~MASCARA);
    }

    /** [DELTA] La distancia de la celda al origen (en celdas), para la politica de ruta critica. */
    public static int distancia(Celda celda, int chunkX, int chunkZ) {
        Celda centro = de(chunkX, chunkZ);
        return Math.abs(celda.chunkX() - centro.chunkX()) / LADO
                + Math.abs(celda.chunkZ() - centro.chunkZ()) / LADO;
    }
}
