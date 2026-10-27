// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.parity;

/**
 * [Cytoplasm] Emisión de literales hexadecimales C99/OpenCL con round-trip
 * EXACTO de bits (Double.toHexString / Float.toHexString). Usada por el
 * compilador DF->CL y por cualquier generador de código que necesite
 * constantes de punto flotante sin pérdida.
 */
public final class HexLiteral {

    private HexLiteral() {
    }

    /** Literal C99 hex-float para double: 0x1.8p1 estilo. Round-trip exacto. */
    public static String c99(double v) {
        if (!Double.isNaN(v) && !Double.isInfinite(v)) {
            return Double.toHexString(v);
        }
        throw new IllegalArgumentException("literal no finito: " + v);
    }

    /** Literal C99 hex-float para float con sufijo f. Round-trip exacto. */
    public static String c99(float v) {
        if (!Float.isNaN(v) && !Float.isInfinite(v)) {
            return Float.toHexString(v) + "f";
        }
        throw new IllegalArgumentException("literal no finito: " + v);
    }

    /**
     * Literal compacto: enteros "chicos" en decimal (más legible en kernels),
     * todo lo demás en hex-float exacto. Un double es "entero chico" si
     * floor(v)==v y cabe con margen seguro.
     */
    public static String smart(double v) {
        if (!Double.isNaN(v) && !Double.isInfinite(v)
                && v == Math.floor(v) && Math.abs(v) < 1e15) {
            return Double.toString(v);
        }
        return c99(v);
    }
}
