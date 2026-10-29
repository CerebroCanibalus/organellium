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
     */
    public static final int FRANJA = Math.max(0, Integer.getInteger("organellium.biomas.franja", 0));

    /** Paso de muestreo del vecino: el bioma se cuantiza cada 4 bloques en vanilla. */
    public static final int PASO = 4;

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
     * ¿Esta encendida la franja? Si no, `hostPorColumna` no paga ni una consulta de mas.
     */
    public static boolean encendido() {
        return FRANJA > 0;
    }
}
