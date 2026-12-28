// [DELTA] TAMIZ T3 VERTICE16 (2026-12-25) - Module: neoforge
package team.visceral.organellium.render.chunk;

/**
 * [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): CODEC DEL VERTICE DE TERRENO DE 16 B (128 bits).
 *
 * <p>Primer recorte de T3: el formato comprimido actual ocupa 20 B por vertice (posicion 4 shorts
 * 8 B + color 4 B + UV0 4 B + UV2 mid/material 4 B). Aqui se define el empaquetado de 16 B en
 * CUATRO uints (128 bits) que conserva la semantica del terreno con cuantizacion acotada:</p>
 * <pre>
 *   x,y,z        12 bits c/u  -> rejilla 1/128 de bloque (0..31.99; el 0..16 de seccion entra)
 *   lightBlock    4 bits (nibble de vanilla, igual que hoy)
 *   lightSky      4 bits (idem)
 *   waveCode      4 bits (animacion de ola, igual que hoy)
 *   heightWeight  4 bits (peso de altura de ola, igual que hoy)
 *   color RGB     5+6+5 bits  (alpha del vertice asumido 1.0 = 0xFF; el cutout lo da la textura)
 *   uv0 U,V       12 bits c/u (paso 1/4095; error maximo 1/8190)
 *   midU,midV     10 bits c/u (paso 1/1023; error maximo 1/2046)
 *   materialId    2 bits (0/1 hoy)
 *   greedy flag   1 bit + repU-1 3 bits + repV-1 3 bits (layout de `GreedySeccion`)
 *   reservado     7 bits a cero
 * </pre>
 *
 * <p>El codec deja la activacion en el mesher/shaders para el siguiente paso (requiere cambios
 * en `TerrainBufferBuilder`, `VertexFormat`, `GreedySeccion` y los 5 vertex shaders de terreno);
 * esta clase y sus tests fijan el contrato de bits ANTES de tocar el camino caliente. (o_-)</p>
 */
public final class Vertice16 {

    public static final int BYTES = 16;
    public static final float POS_MUL = 128.0f;
    public static final float UV_MUL = 4095.0f;
    public static final float MID_MUL = 1023.0f;

    public static final int MAX_REP = 8;

    /** Vista decodificada del vertice de 16 B (en unidades de bloque/UV). (o_-) */
    public record Decodificado(float x, float y, float z, int blockLight, int skyLight,
                               int waveCode, int heightWeight, int colorRgb, int alpha,
                               float u, float v, float midU, float midV, int materialId,
                               boolean greedy, int repU, int repV) {
    }

    private Vertice16() {
    }

    /**
     * Empaqueta el vertice en 4 uints (16 B). `colorRgba` es el color vanilla RGBA de
     * `ColorUtil.RGBA.pack` (byte 0 = R, 1 = G, 2 = B; se guardan R5G6B5 y alpha 255).
     * `greedy`/`repU`/`repV` siguen el contrato de `GreedySeccion` (rep 1..8; 0 = quad
     * normal). (o_-)
     */
    public static void pack(int[] out, float x, float y, float z, int blockLight, int skyLight,
                            int waveCode, int heightWeight, int colorRgba, float u, float v,
                            float midU, float midV, int materialId, boolean greedy, int repU,
                            int repV) {
        if (out.length < 4) {
            throw new IllegalArgumentException("salida necesita 4 uints");
        }

        int qx = cuantiza(x * POS_MUL, 4095);
        int qy = cuantiza(y * POS_MUL, 4095);
        int qz = cuantiza(z * POS_MUL, 4095);
        int r = colorRgba & 0xFF;
        int g = (colorRgba >> 8) & 0xFF;
        int b = (colorRgba >> 16) & 0xFF;
        int r5 = cuantiza(r / 255.0f * 31.0f, 31);
        int g6 = cuantiza(g / 255.0f * 63.0f, 63);
        int b5 = cuantiza(b / 255.0f * 31.0f, 31);
        int qu = cuantiza(u * UV_MUL, 4095);
        int qv = cuantiza(v * UV_MUL, 4095);
        int qmu = cuantiza(midU * MID_MUL, 1023);
        int qmv = cuantiza(midV * MID_MUL, 1023);
        int repU3 = greedy ? Math.max(1, Math.min(MAX_REP, repU)) - 1 : 0;
        int repV3 = greedy ? Math.max(1, Math.min(MAX_REP, repV)) - 1 : 0;

        out[0] = 0;
        out[1] = 0;
        out[2] = 0;
        out[3] = 0;
        pon(out, 0, 12, qx);
        pon(out, 12, 12, qy);
        pon(out, 24, 12, qz);
        pon(out, 36, 4, blockLight & 0xF);
        pon(out, 40, 4, skyLight & 0xF);
        pon(out, 44, 4, waveCode & 0xF);
        pon(out, 48, 4, heightWeight & 0xF);
        pon(out, 52, 5, r5);
        pon(out, 57, 6, g6);
        pon(out, 63, 5, b5);
        pon(out, 68, 12, qu);
        pon(out, 80, 12, qv);
        pon(out, 92, 10, qmu);
        pon(out, 102, 10, qmv);
        pon(out, 112, 2, materialId & 3);
        pon(out, 114, 1, greedy ? 1 : 0);
        pon(out, 115, 3, repU3);
        pon(out, 118, 3, repV3);
    }

    /** Buffer por hilo para `packTo` sin allocar por vertice. (o_-) */
    private static final ThreadLocal<int[]> BUFFER = ThreadLocal.withInitial(() -> new int[4]);

    /** Empaqueta y escribe los 4 uints little-endian en `ptr` (stride 16 B). (o_-) */
    public static void packTo(long ptr, float x, float y, float z, int blockLight, int skyLight,
                              int waveCode, int heightWeight, int colorRgba, float u, float v,
                              float midU, float midV, int materialId, boolean greedy, int repU,
                              int repV) {
        int[] out = BUFFER.get();
        pack(out, x, y, z, blockLight, skyLight, waveCode, heightWeight, colorRgba, u, v,
                midU, midV, materialId, greedy, repU, repV);
        org.lwjgl.system.MemoryUtil.memPutInt(ptr, out[0]);
        org.lwjgl.system.MemoryUtil.memPutInt(ptr + 4, out[1]);
        org.lwjgl.system.MemoryUtil.memPutInt(ptr + 8, out[2]);
        org.lwjgl.system.MemoryUtil.memPutInt(ptr + 12, out[3]);
    }

    public static Decodificado unpack(int[] in) {
        if (in.length < 4) {
            throw new IllegalArgumentException("entrada necesita 4 uints");
        }

        int qx = campo(in, 0, 12);
        int qy = campo(in, 12, 12);
        int qz = campo(in, 24, 12);
        int block = campo(in, 36, 4);
        int sky = campo(in, 40, 4);
        int wave = campo(in, 44, 4);
        int height = campo(in, 48, 4);
        int r5 = campo(in, 52, 5);
        int g6 = campo(in, 57, 6);
        int b5 = campo(in, 63, 5);
        int qu = campo(in, 68, 12);
        int qv = campo(in, 80, 12);
        int qmu = campo(in, 92, 10);
        int qmv = campo(in, 102, 10);
        int material = campo(in, 112, 2);
        boolean greedy = campo(in, 114, 1) != 0;
        int repU = campo(in, 115, 3) + 1;
        int repV = campo(in, 118, 3) + 1;

        int r = Math.round(r5 / 31.0f * 255.0f);
        int g = Math.round(g6 / 63.0f * 255.0f);
        int b = Math.round(b5 / 31.0f * 255.0f);
        int rgb = (r << 16) | (g << 8) | b;

        return new Decodificado(qx / POS_MUL, qy / POS_MUL, qz / POS_MUL, block, sky, wave,
                height, rgb, 255, qu / UV_MUL, qv / UV_MUL, qmu / MID_MUL, qmv / MID_MUL,
                material, greedy, greedy ? repU : 1, greedy ? repV : 1); // (o_-)
    }

    private static void pon(int[] out, int offset, int width, int value) {
        long mascara = (1L << width) - 1L;
        long v = value & mascara;
        int idx = offset >>> 5;
        int bit = offset & 31;
        long actual = (out[idx] & 0xFFFFFFFFL) & ~(mascara << bit);
        actual |= v << bit;
        out[idx] = (int) actual;
        if (bit + width > 32) {
            int resto = bit + width - 32;
            long mascaraAlta = (1L << resto) - 1L;
            long alto = (out[idx + 1] & 0xFFFFFFFFL) & ~mascaraAlta;
            alto |= v >>> (32 - bit);
            out[idx + 1] = (int) alto;
        }
    }

    private static int campo(int[] in, int offset, int width) {
        long w = in[offset >>> 5] & 0xFFFFFFFFL;
        int bit = offset & 31;
        if (bit + width > 32) {
            w |= ((long) in[(offset >>> 5) + 1] & 0xFFFFFFFFL) << 32;
        }
        return (int) ((w >>> bit) & ((1L << width) - 1L));
    }

    private static int cuantiza(float value, int max) {
        int v = Math.round(value);

        return v < 0 ? 0 : (v > max ? max : v);
    }
}
