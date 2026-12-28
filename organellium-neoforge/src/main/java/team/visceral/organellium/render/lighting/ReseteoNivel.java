// [DELTA] LUMINA 2.0 P10b-2 (2026-11-18) - Module: neoforge
//
// EL UNICO DETECTOR DEL CAMBIO DE MUNDO / DIMENSION (puertas G16 y G19 del plan).
//
// ================== EL BUG QUE CIERRA ==================
//
// Cada pieza del motor guarda estado indexado por COORDENADAS: el sello de una seccion del anillo
// (`sectionStamp(sx,sy,sz)`), la clave de un brick, la cache de ocupacion por seccion, los tiles
// horneados, las columnas de emisores, las alturas de la escalera y las explosiones transitorias.
// Ninguna de esas claves lleva el MUNDO. Y hasta hoy cada clase detectaba el cambio como podia:
// `LadderEmitters` comparaba el `Level`, y todas las demas NO lo miraban.
//
// La consecuencia se ve en una sola frase: la seccion (0,0,0) del Nether hereda el sello, la grilla
// y la luz horneada de la (0,0,0) del Overworld. Eso no es "un poco peor que vanilla": es luz que no
// existe -y sombras que no existen- donde el mundo nuevo tiene una pared.
//
// ================== LA FORMA ==================
//
// UN SOLO DUENO. El primero que pasa por frame pregunta; si el `Level` o la dimension cambiaron,
// resetea TODO y lo dice en el log con los contadores de despues. El segundo que pregunte en el mismo
// frame recibe `false`: sin eso el mismo cambio se pagaria dos veces (dos lecturas de disco y dos
// marcados de 256 secciones).
//
// Y el orden importa: se olvida el directorio del cache ANTES de que nadie escriba en el, y se vacia
// la cache de ocupacion de CPU antes de que el campo la vuelva a llenar con el mundo nuevo.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import net.minecraft.world.level.Level;
import net.vulkanmod.Initializer;

/**
 * [DELTA] LUMINA 2.0 P10b-2 (2026-11-18) El cambio de mundo, en un solo sitio.
 *
 * <p>Sin dependencias de Vulkan ni de la GPU: solo estado de CPU. Las piezas que necesitan una imagen
 * o un command buffer se marcan aqui y se pagan en su propio tick (ver {@link BrickAtlasGpu}).</p>
 */
public final class ReseteoNivel {

    /** El `Level` del frame anterior. Identidad, NO igualdad: un mundo nuevo es un objeto nuevo. */
    private static Object nivelVisto;

    /** La dimension del frame anterior (para el log; dos dimensiones pueden compartir `Level`? no). */
    private static String dimVista = "";

    /** Cuantos reseteos se hicieron en la sesion (el numero que confirma que el detector vive). */
    private static long reseteos;

    /** La ultima linea publicada (para la telemetria de los tests y del log). */
    private static String ultimoResumen = "sin cambios";

    private ReseteoNivel() {
    }

    /**
     * PREGUNTA Y, SI TOCA, RESETEA. Lo llaman los dos sitios que pueden ver el cambio antes de que el
     * campo hornee nada ({@code VoxelOccupancyProbe.tick} y {@code LadderEmitters.tick}).
     *
     * @return {@code true} si ESTA llamada fue la que pago el reseteo
     */
    public static boolean comprobar(Level nivel) {
        if (nivel == null) {
            // Sin mundo (el arranque o la salida) no se resetea: el proximo mundo que llegue sera
            // distinto del `nivelVisto` y ese si dispara.
            return false;
        }
        String dim = nivel.dimension().location().toString();
        String dimAnterior = dimVista;
        if (!cambio(nivel, dim)) {
            return false;
        }
        resetear(dimAnterior, dim);
        return true;
    }

    /**
     * [DELTA] P10b-2: **LA DETECCION, SEPARADA DEL RESETEO A PROPOSITO.**
     *
     * <p>Es la unica parte con logica propia (identidad del nivel + nombre de la dimension) y la unica
     * que se puede probar sin un servidor: el test le pasa dos objetos y dos nombres y comprueba que
     * avisa UNA vez por cambio y no en cada frame. El reseteo toca clases que necesitan el cliente
     * (el directorio del cache, el disco), asi que no se llama desde la puerta.</p>
     */
    static boolean cambio(Object identidad, String dimension) {
        String d = dimension == null ? "" : dimension;
        if (identidad == nivelVisto && d.equals(dimVista)) {
            return false;
        }
        nivelVisto = identidad;
        dimVista = d;
        return true;
    }

    /**
     * [DELTA] (2026-11-19) **UN REFRESCO A PETICION, CON LAS MISMAS PIEZAS QUE UN CAMBIO DE MUNDO.**
     *
     * <p>Lo que cambia el resultado de una seccion sin que cambie el mundo: el interruptor del tinte
     * del cristal (el color viaja en el alfa del albedo y el campo esta horneado). Tirar lo mismo que
     * tira un cambio de mundo es lo CORRECTO y no una comodidad: si se dejara el cache de disco o los
     * tiles, el campo "rehorneado" saldria identico y el A/B diria que el interruptor no hace
     * nada.</p>
     *
     * <p>NO cuenta como reseteo de nivel: el contador {@code reseteos} es el instrumento de G19 y
     * mezclarlo lo dejaria sin significado. (o_-)</p>
     */
    public static void refrescar(String motivo) {
        aplicar(dimVista, dimVista + " [refresco: " + motivo + "]", false, motivo);
    }

    /** Todo lo que hay que tirar cuando el mundo es otro. (o_-) */
    private static void resetear(String dimAnterior, String dimNueva) {
        aplicar(dimAnterior, dimNueva, true, null);
    }

    private static void aplicar(String dimAnterior, String dimNueva, boolean cuenta, String motivo) {
        String dimVieja = dimAnterior.isEmpty() ? "(ninguna)" : dimAnterior;
        // (1) EL DISCO: la carpeta del cache incluye la dimension. Si no se olvida, se sigue leyendo y
        // escribiendo en la del mundo anterior (luz de la dimension equivocada con los mismos numeros
        // de seccion: el bug que arreglo el 2026-11-15 y que ahora se cubre tambien aqui).
        OrganelliumFieldCache.olvidarDirectorio();
        // (2) LA CACHE DE CPU de la ocupacion: por seccion y por bloque. Tambien es de mundo.
        VoxelOccupancy.clear();
        // (3) LOS EMISORES POR SECCION: sellos del anillo invalidados y staging a cero.
        SectionEmitters.reiniciarMundo();
        // (4) LA GRILLA: sellos invalidados, staging a cero y la caja entera a releer en un frame.
        VoxelOccupancyBuffer.reiniciarMundo();
        // (5) EL CAMPO: cola de horneado, tiles, mascara, cache en vuelo, GI y rebote.
        OrganelliumField.reiniciarMundo();
        // (6) EL ATLAS DE BRICKS: las etiquetas se limpian en su tick (necesita command buffer).
        BrickAtlasGpu.reiniciarMundo();
        // (7) LAS TRANSITORIAS: una TNT del otro mundo no ilumina este.
        TransientLightSources.reiniciarMundo();
        // [DELTA] S3 (2026-11-20): (8) era LA ESCALERA (`LadderEmitters.reiniciarMundo`). Ya no
        // existe: sus columnas, su arbol de agregados y sus alturas se han borrado con ella.
        if (cuenta) {
            // [DELTA] LUMINA PERF (2026-12-21): mundo nuevo => el muestreo espera a que lo visible
            // este horneado antes de sustituir la luz de vanilla (ver `muestreoActivo`). (o_-)
            OrganelliumField.marcarArranque();
            reseteos++;
        }
        // Los contadores son de DESPUES del reseteo: es lo que prueba que quedo a cero (G19).
        String detalle = "emisores=" + SectionEmitters.totalInBox()
                + " grilla=" + VoxelOccupancy.cachedSections() + " secciones"
                + " viejas=" + SectionEmitters.staleInBox(VoxelOccupancyBuffer.originSx(),
                        VoxelOccupancyBuffer.originSy(), VoxelOccupancyBuffer.originSz())
                + " " + OrganelliumField.resumenReset()
                + " bricks=" + BrickPool.ocupados() + "/" + BrickPool.capacidad()
                + " transitorias=" + TransientLightSources.count();
        ultimoResumen = (motivo == null ? "reseteo #" + reseteos : "refresco")
                + ": " + dimVieja + " -> " + dimNueva + " (" + detalle + ")";
        // UNA linea por cambio de mundo. No es spam (un jugador cambia de dimension cada mucho) y es
        // el instrumento de G19: sin contadores, "se reseteo" y "no se reseteo nada" se ven igual.
        Initializer.LOGGER.info("[LUMINA] {}: {} -> {} ; {}. "
                        + "Siguiente: las secciones de la caja se rehornean (presupuesto de P9)",
                motivo == null ? "cambio de nivel" : "refresco", dimVieja, dimNueva, detalle);
    }

    /** El estado del detector, para la telemetria: cuantos reseteos y cual fue el ultimo. (o_-) */
    public static String stats() {
        return "nivel: reseteos=" + reseteos + " ultimo=" + ultimoResumen;
    }

    /** Cuantos reseteos se pagaron (lo usa la sonda y el test de humo). (o_-) */
    public static long reseteos() {
        return reseteos;
    }
}
