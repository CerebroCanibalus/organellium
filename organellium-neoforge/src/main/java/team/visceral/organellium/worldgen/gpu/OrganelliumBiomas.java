// [DELTA] (2026-10-29) - Module: neoforge
//
// V1: EL PESO DE FRONTERA DE BIOMA. El fundamento de las tres piezas de la transicion.
//
// QUE ES: para cada columna, cuanto "pertenece" al bioma vecino. 0 = nada (interior del bioma),
// 255 = frontera plena. Eso es lo que necesitan:
//   - V1-a (blending de superficie): mezclar los dos SurfaceRule por ese peso;
//   - V1-b (dither de bloque): elegir el bloque del vecino con esa probabilidad;
//   - V1-c (corona interpolada): interpolar la altura entre los dos objetivos.
//
// POR QUE NO SE GUARDA EL VECINO POR COLUMNA EN UN MAPA: `hostPorColumna` YA cachea el bioma por
// `(quart, y>>2)`. Consultar el vecino a +-4 bloques cae casi siempre en la MISMA clave de cache,
// asi que el vecino y el peso salen casi gratis. Sin ese cache serian 4 resoluciones de bioma por
// columna (20-30 us cada una x 4096 columnas = inviable).
//
// ESTE FICHERO NO CAMBIA NADA POR SI SOLO: solo calcula y expone. Las piezas que lo CONSUMEN son
// las que cambian el mundo, y cada una lleva su bandera. Asi el fundamento se puede probar sin
// encender nada. (o_-)
package team.visceral.organellium.worldgen.gpu;

/**
 * Peso de frontera de bioma. Ver la cabecera del fichero.
 */
public final class OrganelliumBiomas {

    /**
     * Ancho de la franja en bloques. **0 = APAGADO** (default): con 0 no se calcula nada y el
     * mundo sale exactamente igual que antes de esta campana. (mu_mu)
     *
     * <p>[DELTA] (2026-10-29) LEE VIGENTE, no al cargar la clase. Es la ley L18: una bandera
     * guardada en `static final` no la puede cambiar nadie despues (ni el test de paridad, ni el
     * jugador), y entonces el test mide el default y cree que midio la mejora. (x_x)</p>
     */
    public static int franja() {
        return Math.max(0, Integer.getInteger("organellium.biomas.franja", 0));
    }

    /** Paso de muestreo del vecino: el bioma se cuantiza cada 4 bloques en vanilla. */
    public static final int PASO = 4;

    /**
     * [DELTA] (2026-10-29) V1-c: suavizar la corona en la franja. **APAGADO por defecto**: cambia
     * la altura del terreno, o sea que cambia el mundo, y no se enciende sin medir. (mu_mu)
     */
    public static boolean corona() {
        return Boolean.getBoolean("organellium.biomas.corona");
    }

    /**
     * [DELTA] (2026-10-29) V1-a/b: elegir el bloque del bioma vecino por hash con probabilidad =
     * peso. **APAGADO por defecto**, misma razon. (mu_mu)
     *
     * <p>OJO: es INDEPENDIENTE de {@link #franja()}. Con franja&gt;0 y dither=false solo se mide la
     * frontera (y se suaviza la corona si {@link #corona()}); el bloque no se mezcla. Son dos
     * piezas con dos interruptores, no una con dos nombres. (o_-)</p>
     */
    public static boolean dither() {
        return Boolean.getBoolean("organellium.biomas.dither");
    }

    private OrganelliumBiomas() {
    }

    /**
     * Peso de frontera a partir de cuantos de los 4 vecinos tienen OTRO bioma.
     *
     * <p>PURA: es lo que prueba el test. La rampa es lineal en el numero de vecinos distintos, que
     * es una aproximacion barata a la distancia a la frontera: con un solo vecino distinto estas a
     * un lado del borde, con cuatro estas rodeado.</p>
     *
     * @param distintos cuantos de los 4 vecinos (N, S, E, O) tienen un bioma distinto (0..4)
     * @return 0 si no hay frontera, hasta 255 si esta rodeado
     */
    public static int peso(int distintos) {
        if (distintos <= 0) {
            return 0;
        }
        if (distintos >= 4) {
            return 255;
        }
        return (distintos * 255) / 4;
    }

    /**
     * [DELTA] (2026-10-29) HASH POSICIONAL DEL DITHER. Tiene que dar EL MISMO numero en Java y en
     * OpenCL, o los dos caminos pintan fronteras distintas y el mundo cambia segun el motor (el bug
     * que costo 16.384 divergencias en V2).
     *
     * <p>Se usan enteros de 32 bits con desbordamiento, que es identico en Java (int) y en C (int).
     * Nada de `long` ni de coma flotante: ahi las reglas de conversion no son las mismas.</p>
     *
     * <p>Multiplicadores: dos primos grandes y un desplazamiento final. No pretende ser
     * criptografico; pretende que dos columnas vecinas no den el mismo byte.</p>
     */
    public static int hash(int x, int y, int z) {
        int h = x * 374761393 + y * 668265263 + z * 1274126177;
        h = (h ^ (h >>> 13)) * 1103515245;
        return h ^ (h >>> 16);
    }

    /** Byte del hash (0..255) que se compara con el peso. */
    public static int hashByte(int x, int y, int z) {
        return hash(x, y, z) & 0xFF;
    }

    /**
     * ¿Esta encendida la franja? Si no, `hostPorColumna` no paga ni una consulta de mas.
     */
    public static boolean encendido() {
        return franja() > 0;
    }

    /**
     * [DELTA] (2026-10-29) V1-c: SUAVIZADO DE LA CORONA EN LA FRANJA.
     *
     * <p>El dither cambia QUE BLOQUE se pinta, pero no quita el escalon de altura: dos columnas
     * vecinas con coronas distintas siguen dando un salto vertical de 1+ bloques, y eso es lo
     * primero que ve el ojo. Aqui la corona de una columna de frontera se promedia con sus vecinas,
     * ponderando por el peso, para que la transicion sea una rampa y no un escalon.</p>
     *
     * <p>PURA y con copia: se lee del array ORIGINAL y se escribe en una copia, porque suavizar
     * in-place hace que el resultado dependa del ORDEN de recorrido (la columna de la izquierda ya
     * suavizada entraria en el promedio de la siguiente) y el mundo dejaria de ser determinista por
     * un detalle de iteracion. (x_x)</p>
     *
     * @param alturas corona por columna, orden {@code x + bx*z}; se MODIFICA
     * @param peso    peso de frontera por columna (0..255)
     * @return cuantas columnas se tocaron (para la sonda)
     */
    public static int suavizarCorona(int[] alturas, int bx, int bz, byte[] peso) {
        if (alturas == null || peso == null || bx <= 1 || bz <= 1) {
            return 0;
        }

        int nCols = bx * bz;

        if (alturas.length < nCols || peso.length < nCols) {
            return 0;
        }

        int[] original = alturas.clone();
        int tocadas = 0;

        for (int z = 0; z < bz; z++) {
            for (int x = 0; x < bx; x++) {
                int col = x + bx * z;
                int w = peso[col] & 0xFF;

                if (w == 0) {
                    continue;
                }

                int suma = original[col];
                int n = 1;

                // Vecinas dentro de la celda (los bordes de la celda no se cruzan: no hay dato).
                if (x > 0) {
                    suma += original[col - 1];
                    n++;
                }
                if (x + 1 < bx) {
                    suma += original[col + 1];
                    n++;
                }
                if (z > 0) {
                    suma += original[col - bx];
                    n++;
                }
                if (z + 1 < bz) {
                    suma += original[col + bx];
                    n++;
                }

                int media = Math.round((float) suma / n);

                // Se mezcla por el peso: en el borde de la franja (peso bajo) casi no se mueve; en
                // el centro (peso alto) tiende a la media. Asi el cambio entra suave. (o_-)
                int nuevo = original[col] + Math.round((media - original[col]) * (w / 255.0f));

                if (nuevo != original[col]) {
                    alturas[col] = nuevo;
                    tocadas++;
                }
            }
        }

        return tocadas;
    }
}
