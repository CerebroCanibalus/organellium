// [DELTA] (2026-10-29) - Module: neoforge
//
// [W-GPU frontera] — LA SONDA QUE MIDE EL ESCALON DE LA FRONTERA DE BIOMA.
//
// QUE MIDE: la altura de la corona (`alturas[col]`, el bloque mas alto con sustancia negativa) es
// POR COLUMNA, y el bioma tambien se cuantiza por columna. En la frontera entre dos biomas, dos
// columnas VECINAS pueden tener alturas objetivo distintas => el terreno da un ESCALON de 1+ bloques
// en vertical, y eso es lo primero que ve el ojo. El dither cambia QUE BLOQUE se pinta, pero no
// quita el escalon: para eso esta la pieza V1-c (corona interpolada).
//
// POR QUE ES LO PRIMERO QUE SE CONSTRUYE: sin numero de partida, la campana de visuales seria fe.
// La reserva vieja citaba "pares>8 = 1..65 de 4096" pero esa cifra salio por otra via y **esta
// sonda no existia en el codigo** (verificado 2026-10-29). Sin instrumento no hay gate.
//
// L5 (probe effect): flag PROPIO, apagado por defecto, y se comprueba en una linea antes de tocar
// nada. Encenderla no cambia ni un bloque: solo cuenta.
//
// CONTRATO DE TEST: el contaje es una funcion PURA (`contar`) y no depende de la bandera. La
// bandera solo decide si se loguea. Asi el gate se prueba con un test y no con una corrida.
//
// El contrato de la franja (piezas V1-a/b/c) es que este numero llegue a CERO dentro de la franja
// y, con la corona interpolada, a cero GLOBAL. (o_-)
package team.visceral.organellium.worldgen.gpu;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sonda del escalon de altura en la frontera de bioma. Ver la cabecera del fichero.
 *
 * <p>Vive FUERA de cualquier mixin a proposito: un {@code static} no privado dentro de un mixin es
 * {@code InvalidMixinException} al arrancar (landmine 18). Aqui es una clase normal, asi que sus
 * estaticos son legales, pero se mantiene el patron por coherencia con {@code MonsterRoomSonda}.</p>
 */
public final class FronteraSonda {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-GPU");

    /**
     * Bandera propia. Se lee UNA vez: si esta apagada, {@link #medir} sale en la primera linea y el
     * coste en la ruta caliente es una lectura de estatico final. (μ_μ)
     */
    public static final boolean ON = Boolean.getBoolean("organellium.gpu.sonda.frontera");

    /** Cuantas celdas emiten linea. Mas alla de esto solo se acumula el total de la sesion. */
    private static final int MAX_CELDAS = 16;

    private static final AtomicInteger CELDAS = new AtomicInteger();
    private static final AtomicLong PARES_TOTAL = new AtomicLong();
    private static final AtomicLong SALTOS_TOTAL = new AtomicLong();

    private FronteraSonda() {
    }

    /**
     * Resultado del contaje de una celda.
     *
     * @param pares      pares de columnas vecinas AMBAS con corona (las comparables)
     * @param saltos     de esos pares, cuantos saltan mas de 1 bloque
     * @param maxSalto   el salto mayor visto (0 si no hubo)
     * @param sinCorona  columnas con {@code alturas[col] < 0} (no comparables)
     */
    public record Contaje(int pares, int saltos, int maxSalto, int sinCorona) {

        /** Fraccion de pares que saltan, en porcentaje. 0 si no hay pares. */
        public double pct() {
            return this.pares == 0 ? 0.0d : (100.0d * this.saltos) / this.pares;
        }
    }

    /**
     * Cuenta columnas cuya corona salta mas de 1 bloque respecto a su vecina. PURA: no loguea, no
     * mira la bandera, no toca estado. Es lo que prueba el test.
     *
     * <p>Se miran DOS direcciones (+x y +z) y no cuatro: un par cuenta una sola vez. Mirar las
     * cuatro duplicaria cada frontera interna y ademas pediria columnas fuera de la celda, que no
     * estan en {@code alturas}. Los bordes de la celda quedan fuera de la cuenta; como el criterio
     * es una FRACCION, el sesgo es el mismo en todas las celdas y no envenena la comparacion.</p>
     *
     * @param alturas altura de la corona por columna, en el orden {@code x + bx*z}; {@code -1} =
     *                columna sin corona (todos sus bloques con sustancia por debajo del umbral)
     * @param bx      ancho de la celda en columnas
     * @param bz      profundidad de la celda en columnas
     */
    public static Contaje contar(int[] alturas, int bx, int bz) {
        if (alturas == null || bx <= 1 || bz <= 1 || alturas.length < bx * bz) {
            return new Contaje(0, 0, 0, 0);
        }

        int pares = 0;
        int saltos = 0;
        int maxSalto = 0;
        int sinCorona = 0;

        for (int z = 0; z < bz; z++) {
            for (int x = 0; x < bx; x++) {
                int col = x + bx * z;
                int a = alturas[col];

                if (a < 0) {
                    sinCorona++;
                    continue;
                }

                // +x (solo si no es la ultima columna: fuera de la celda no hay dato)
                if (x + 1 < bx) {
                    int b = alturas[col + 1];

                    if (b >= 0) {
                        pares++;
                        int d = Math.abs(a - b);

                        if (d > 1) {
                            saltos++;
                        }

                        if (d > maxSalto) {
                            maxSalto = d;
                        }
                    }
                }

                // +z
                if (z + 1 < bz) {
                    int b = alturas[col + bx];

                    if (b >= 0) {
                        pares++;
                        int d = Math.abs(a - b);

                        if (d > 1) {
                            saltos++;
                        }

                        if (d > maxSalto) {
                            maxSalto = d;
                        }
                    }
                }
            }
        }

        return new Contaje(pares, saltos, maxSalto, sinCorona);
    }

    /**
     * Version de produccion: cuenta y loguea. Sale en la primera linea si la bandera esta apagada.
     *
     * @param baseX X del mundo de la primera columna (solo para el log)
     * @param baseZ Z del mundo de la primera columna (solo para el log)
     */
    public static void medir(int[] alturas, int bx, int bz, int baseX, int baseZ) {
        if (!ON) {
            return;
        }

        Contaje c = contar(alturas, bx, bz);
        PARES_TOTAL.addAndGet(c.pares());
        SALTOS_TOTAL.addAndGet(c.saltos());

        if (CELDAS.incrementAndGet() > MAX_CELDAS) {
            return;
        }

        // Un decimal a proposito: con celdas de 4x4 son 24 pares y un entero mentiria.
        LOGGER.info("[W-GPU frontera] celda=({},{}) pares={} saltos={} pct={}% maxSalto={} sinCorona={}",
                baseX, baseZ, c.pares(), c.saltos(),
                String.format("%.1f", c.pct()), c.maxSalto(), c.sinCorona());

        if (CELDAS.get() == MAX_CELDAS) {
            long p = PARES_TOTAL.get();
            long s = SALTOS_TOTAL.get();
            LOGGER.info("[W-GPU frontera] TOTAL primeras {} celdas: pares={} saltos={} pct={}%",
                    MAX_CELDAS, p, s,
                    String.format("%.2f", p == 0 ? 0.0d : (100.0d * s) / p));
        }
    }
}
