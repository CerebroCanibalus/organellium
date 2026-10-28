// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// ORACULO CPU DEL START. Trascripcion linea por linea (fuente: build/_extract) de
//   - LegacyRandomSource.next(bits)        LCG 48 bits: estado = estado*25214903917+11 & (2^48-1)
//   - BitRandomSource.nextInt(bound)       potencia de 2 por multiplicacion; si no, rechazo
//   - WorldgenRandom.setLargeFeatureWithSalt
//   - RandomSpreadStructurePlacement.getPotentialStructureChunk (+ RandomSpreadType.evaluate)
//
// ESTE FICHERO ES LA REFERENCIA DE PARIDAD: el kernel OpenCL es la misma aritmetica en
// `ulong`. El test JUnit `EstructurasLcgParityTest` lo compara contra las clases de
// vanilla (no contra si mismo), asi que si el test pasa, el algoritmo esta probado y lo
// unico que queda por probar del lado GPU es el transporte de datos. (mu_mu)
package team.visceral.organellium.worldgen.estructuras;

public final class EstructurasLcg {

    private static final long MULTIPLICADOR = 25214903917L;
    private static final long INCREMENTO = 11L;
    private static final long MASCARA_48 = 281474976710655L;

    /** Semilla de `setLargeFeatureWithSalt` (vanilla: constantes literales). */
    private static final long SAL_GRID_X = 341873128712L;
    private static final long SAL_GRID_Z = 132897987541L;

    private long estado;

    public EstructurasLcg() {
    }

    public EstructurasLcg(long semilla) {
        setSeed(semilla);
    }

    /** `LegacyRandomSource.setSeed`: (seed ^ MULT) & MASK. */
    public void setSeed(long semilla) {
        this.estado = (semilla ^ MULTIPLICADOR) & MASCARA_48;
    }

    /** `LegacyRandomSource.next(bits)`: estado avanza, se devuelven los `bits` altos. (^o^) */
    public int next(int bits) {
        this.estado = (this.estado * MULTIPLICADOR + INCREMENTO) & MASCARA_48;
        return (int) (this.estado >>> (48 - bits));
    }

    /** `BitRandomSource.nextInt(bound)`: copia exacta, incluido el rechazo y el overflow int. */
    public int nextInt(int bound) {
        if (bound <= 0) {
            throw new IllegalArgumentException("Bound must be positive");
        }
        if ((bound & (bound - 1)) == 0) {
            return (int) ((long) bound * (long) this.next(31) >> 31);
        }
        int i;
        int j;
        do {
            i = this.next(31);
            j = i % bound;
        } while (i - j + (bound - 1) < 0);
        return j;
    }

    /** `BitRandomSource.nextFloat`: (float)next(24) * 5.9604645E-8F. */
    public float nextFloat() {
        return (float) this.next(24) * 5.9604645E-8F;
    }

    public void setLargeFeatureWithSalt(long semillaNivel, int gridX, int gridZ, int salt) {
        long s = (long) gridX * SAL_GRID_X + (long) gridZ * SAL_GRID_Z + semillaNivel + (long) salt;
        setSeed(s);
    }

    /** `Math.floorDiv(a, b)` con b > 0. */
    public static int floorDiv(int a, int b) {
        int q = a / b;
        if (a % b != 0 && a < 0) {
            q--;
        }
        return q;
    }

    /**
     * El corazon de E2: la posicion potencial de la estructura para el chunk (cx, cz).
     *
     * @param spreadLineal true = LINEAR (`nextInt`), false = TRIANGULAR (`(a+b)/2`).
     * @return el chunk donde la estructura PUEDE nacer (no implica que nazca: falta el
     *         bioma, la altura y las piezas). (o_-)
     */
    public static long potencialStructureChunk(long semillaNivel, int cx, int cz,
                                              int spacing, int separation, boolean spreadLineal,
                                              int salt) {
        int gx = floorDiv(cx, spacing);
        int gz = floorDiv(cz, spacing);
        EstructurasLcg rng = new EstructurasLcg();
        rng.setLargeFeatureWithSalt(semillaNivel, gx, gz, salt);
        int k = spacing - separation;
        int dx = spread(rng, k, spreadLineal);
        int dz = spread(rng, k, spreadLineal);
        int x = gx * spacing + dx;
        int z = gz * spacing + dz;
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    /** `RandomSpreadType.evaluate`. */
    public static int spread(EstructurasLcg rng, int k, boolean lineal) {
        if (lineal) {
            return rng.nextInt(k);
        }
        return (rng.nextInt(k) + rng.nextInt(k)) / 2;
    }

    /**
     * `StructurePlacement.probabilityReducer` (FrequencyReductionMethod.DEFAULT).
     *
     * OJO, TRAMPA VERIFICADA EN EL EXTRACTO: vanilla pasa los argumentos
     * `shouldGenerate(seed, salt, chunkX, chunkZ, freq)` directamente a
     * `setLargeFeatureWithSalt(levelSeed, gridX, gridZ, salt)`, o sea que el `salt`
     * aterriza en el slot de `gridX` y el `chunkZ` en el de `salt`. No es un typo mio:
     * es la aritmetica real, y tiene que quedar identica. (x_x)
     */
    public static boolean probabilityReducer(long semillaNivel, int cx, int cz, int salt, float frecuencia) {
        EstructurasLcg rng = new EstructurasLcg();
        rng.setLargeFeatureWithSalt(semillaNivel, salt, cx, cz);
        return rng.nextFloat() < frecuencia;
    }
}