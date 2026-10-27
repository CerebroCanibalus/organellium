// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * [DELTA] EL AZAR POSICIONAL DE VANILLA, <b>SIN ASIGNAR</b>.
 *
 * <p><b>POR QUE EXISTE</b> (medido el 2026-10-23): el acuifero pide el centro de cada celda de su
 * rejilla (825 por celda de 16 chunks) y cada uno hacia
 * {@code random.at(gx, gy, gz)} = <b>un {@code LegacyRandomSource} NUEVO</b> (con su
 * {@code AtomicLong} y su {@code MarsagliaPolarGaussian}) solo para tres {@code nextInt}. Eso son
 * ~825 objetos por celda (mas los {@code SinglePointContext} de las densidades) en la fase que el
 * probe mide en 20-112 ms.
 *
 * <p>LA CUENTA (vanilla al pie de la letra, comprobada en
 * {@code build/_extract/.../LegacyRandomSource.java} y {@code BitRandomSource.java}):
 * <pre>
 *   estado inicial  = (semilla ^ 25214903917) &amp; (2^48 - 1)   [setSeed]
 *   next(bits)      = estado = estado * 25214903917 + 11  (mod 2^48);  (int)(estado &gt;&gt;&gt; (48 - bits))
 *   nextInt(bound)  = si bound es potencia de 2: (int)((long)bound * next(31) &gt;&gt; 31)
 *                     si no: do { i = next(31); j = i % bound; } while (i - j + (bound - 1) &lt; 0)
 *   at(x,y,z)       = new LegacyRandomSource(Mth.getSeed(x,y,z) ^ semilla)
 * </pre>
 *
 * <p><b>LA PUERTA</b>: {@code RngPosicionalTest} compara esta version contra el
 * {@code RandomSource} de verdad en 20.000 posiciones (los tres {@code nextInt} que usa el
 * acuifero). Si no son identicos, no se usa.
 *
 * <p>Y es el <b>requisito del kernel</b> ({@code docs/plans/acuifero-gpu.md}): en OpenCL no se puede
 * construir un objeto, asi que la rejilla solo puede ir a la GPU si esta cuenta es exacta y la
 * semilla del mundo viaja como argumento.
 */
public final class OrganelliumRngPosicional {

    private static final long MULTIPLICADOR = 25214903917L;
    private static final long INCREMENTO = 11L;
    private static final long MASCARA = 281474976710655L;

    private OrganelliumRngPosicional() {
    }

    /** [DELTA] Los tres {@code nextInt} del acuifero, a mano (mismo orden, misma semilla). */
    public static int[] centroDeCelda(long semilla, int gx, int gy, int gz) {
        Rng r = new Rng();
        r.reiniciar(semilla ^ Mth.getSeed(gx, gy, gz));
        int cx = gx * 16 + r.nextInt(10);
        int cy = gy * 12 + r.nextInt(9);
        int cz = gz * 16 + r.nextInt(10);
        return new int[]{cx, cy, cz};
    }

    /**
     * [DELTA] La semilla de un {@code PositionalRandomFactory} de vanilla, o {@code null} si el
     * factory no es el de vanilla (un mod puede aportar otro =&gt; se usa el camino de siempre).
     *
     * <p>Se lee por ACCESSTRANSFORMER (`LegacyPositionalRandomFactory seed`), no por reflexion:
     * jerarquia del proyecto AT &gt; evento &gt; mixin &gt; reflexion. El resultado se cachea por
     * identidad (el factory es uno por mundo).
     */
    public static Long semillaDe(PositionalRandomFactory factory) {
        if (factory == null) {
            return null;
        }
        synchronized (SEMILLAS) {
            if (SEMILLAS.containsKey(factory)) {
                return SEMILLAS.get(factory);
            }
            Long semilla = null;
            if (factory instanceof LegacyRandomSource.LegacyPositionalRandomFactory legacy) {
                semilla = legacy.seed;
            }
            SEMILLAS.put(factory, semilla);
            return semilla;
        }
    }

    private static final Map<PositionalRandomFactory, Long> SEMILLAS = new IdentityHashMap<>();

    /** [DELTA] El LCG de 48 bits, con el estado en un {@code long} (cero objetos). */
    public static final class Rng {
        private long estado;

        public void reiniciar(long semilla) {
            this.estado = (semilla ^ MULTIPLICADOR) & MASCARA;
        }

        public long estado() {
            return this.estado;
        }

        public int siguiente(int bits) {
            this.estado = (this.estado * MULTIPLICADOR + INCREMENTO) & MASCARA;
            return (int) (this.estado >>> (48 - bits));
        }

        public int nextInt(int limite) {
            if (limite <= 0) {
                throw new IllegalArgumentException("Bound must be positive");
            }
            if ((limite & (limite - 1)) == 0) {
                return (int) ((long) limite * (long) this.siguiente(31) >> 31);
            }
            int i;
            int j;
            do {
                i = this.siguiente(31);
                j = i % limite;
            } while (i - j + (limite - 1) < 0);
            return j;
        }
    }
}
