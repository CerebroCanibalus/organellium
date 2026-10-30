// [DELTA] (2026-10-30) - Module: neoforge
//
// DUENO UNICO DE LA NIEBLA. Una funcion, dos consumidores, los mismos tres numeros.
//
// EL BUG QUE ARREGLA: habia dos nieblas con el mismo rango (409..522) pero puestas en sitios
// distintos, y el rango empezaba DESPUES del borde de los chunks. Los chunks se dejan de dibujar a
// 192 bloques con factor de niebla 0 => su silueta se veia nitida contra el LOD. Una niebla no
// puede tapar un corte que empieza mas alla del corte.
//
// COMO LO HACE DISTANT HORIZONS: la banda de fundido esta CENTRADA en el borde de los chunks, no en
// el borde del LOD. Cuando el chunk se acaba ya esta medio disuelto y el LOD continua la misma curva
// desde el mismo valor. Aqui: `desde = 0,60 * bordeChunks`, `hasta = extensionReal`.
//
// QUIEN LEE ESTO:
//   - `LodFog` (ViewportEvent.RenderFog) -> niebla del terreno REAL de vanilla.
//   - `LodRenderer` -> uniformes del LOD (`setLodFog`).
// Si alguno se calcula por su cuenta, la costura vuelve. (o_-)
package team.visceral.organellium.render.lod;

/**
 * [DELTA] (2026-10-30) Niebla compartida del terreno real y del LOD.
 *
 * <p>Se actualiza UNA vez por frame (desde {@code LodRenderer.sincronizar}) y se lee desde los dos
 * consumidores. El color sale del color de niebla VANILLA del frame, que es el unico que casa con el
 * cielo: es lo que cierra la trampa 39, donde {@code setLodFog(..., r, g, b)} aceptaba color y no lo
 * usaba nadie.</p>
 */
public final class Niebla {

    /** Fraccion del radio de chunks donde empieza el fundido. Ver la cabecera. */
    private static final float FRACCION_DESDE = 0.60f;

    private static volatile float desde;
    private static volatile float hasta;
    private static volatile float rojo = 1.0f;
    private static volatile float verde = 1.0f;
    private static volatile float azul = 1.0f;

    private Niebla() {
    }

    /**
     * Recalcula la banda. {@code bordeBloques} es donde acaban los chunks reales y
     * {@code hastaBloques} donde acaba la geometria del LOD.
     */
    public static void actualizar(float bordeBloques, float hastaBloques) {
        float borde = Math.max(16.0f, bordeBloques);
        float fin = Math.max(borde, hastaBloques);

        // La banda CONTENGA el borde de los chunks: si `desde` cae mas alla, el corte se ve.
        desde = borde * FRACCION_DESDE;
        hasta = Math.max(desde + 32.0f, fin);

        try {
            var color = net.vulkanmod.api.CalderaBridge.getFogColor();
            rojo = color.getFloat(0);
            verde = color.getFloat(4);
            azul = color.getFloat(8);
        } catch (Throwable t) {
            // Sin puente (tests, servidor) se queda el blanco: no se propaga.
            rojo = 1.0f;
            verde = 1.0f;
            azul = 1.0f;
        }
    }

    public static float desde() {
        return desde;
    }

    public static float hasta() {
        return hasta;
    }

    public static float rojo() {
        return rojo;
    }

    public static float verde() {
        return verde;
    }

    public static float azul() {
        return azul;
    }

    /** Hay banda que aplicar? (falso mientras no se haya construido ningun anillo) */
    public static boolean activa() {
        return desde > 0.0f && hasta > desde;
    }

    /**
     * [DELTA] (2026-10-30) Puerta de diseno: la banda tiene que CONTENER el borde de los chunks.
     *
     * <p>Es la unica condicion que impide el corte nitido. Se expone para que el test la mida sin
     * replicar la formula. (x_x)</p>
     */
    public static boolean contieneBorde(float bordeBloques) {
        return desde < bordeBloques && hasta > bordeBloques;
    }
}
