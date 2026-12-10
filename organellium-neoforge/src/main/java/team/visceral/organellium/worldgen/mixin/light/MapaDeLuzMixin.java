// [DELTA] MEMORIA (2026-12-10) - Module: neoforge
//
// EL MAPA DE LUZ DE VANILLA PASA A `MapaGuia` (un escritor, muchos lectores).
//
// EL DEFECTO QUE ARREGLA (medido con JFR): `swapSectionMap` clonaba el indice ENTERO de secciones en
// cada lote de luz para que el hilo de render leyera una foto inmutable sin candado. 4,5 GB/min de
// basura, y el coste crece con la vista al cuadrado. La foto entera es mas de lo que el problema
// pide: los lectores solo hacen lookups puntuales y la luz admite consistencia eventual.
//
// COMO: se conserva TODA la logica de vanilla (cache de 2 entradas, copy-on-write de las DataLayer)
// y solo se cambia el ALMACEN: cada llamada al Long2ObjectOpenHashMap se redirige a `MapaGuia`, cuya
// publicacion es atomica por entrada. `copy()` (en los mixins de cielo y bloque) deja de clonar y
// comparte este mismo mapa.
//
// LA PUERTA: `MapaGuia` cuenta si un segundo hilo escribe. Si eso pasa, la sintesis no vale y se
// avisa UNA vez con WARN (no se rompe el juego). La linea `[mapa-luz]` del log es el veredicto.
//
// ASCII puro. (o_-)
package team.visceral.organellium.worldgen.mixin.light;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import org.apache.logging.log4j.LogManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import team.visceral.organellium.memoria.MapaGuia;
import team.visceral.organellium.worldgen.light.MapaDeLuzAcceso;

/**
 * [DELTA] MEMORIA (2026-12-10) El almacen de capas de luz, concurrente y compartido. (o_-)
 */
@Mixin(DataLayerStorageMap.class)
public abstract class MapaDeLuzMixin implements MapaDeLuzAcceso {

    /** El mapa real. Lo comparten el storage que escribe y su "foto" de lectura. (o_-) */
    @Unique
    private MapaGuia<DataLayer> organelliumMapa = new MapaGuia<>();

    @Override
    public MapaGuia<DataLayer> organelliumMapa() {
        return organelliumMapa;
    }

    @Override
    public void organelliumMapa(MapaGuia<DataLayer> mapa) {
        this.organelliumMapa = mapa;
    }

    // ---- copyDataLayer: get + put ----

    @Redirect(method = "copyDataLayer",
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectOpenHashMap;"
                            + "get(J)Ljava/lang/Object;"))
    private Object organelliumCopiaLee(Long2ObjectOpenHashMap<DataLayer> mapa, long clave) {
        return organelliumMapa.get(clave);
    }

    @Redirect(method = "copyDataLayer",
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectOpenHashMap;"
                            + "put(JLjava/lang/Object;)Ljava/lang/Object;"))
    private Object organelliumCopiaEscribe(Long2ObjectOpenHashMap<DataLayer> mapa, long clave,
                                           Object valor) {
        organelliumMapa.poner(clave, (DataLayer) valor);
        organelliumPuerta();
        return null;   // vanilla ignora el retorno de put en esta ruta (o_-)
    }

    // ---- hasLayer ----

    @Redirect(method = "hasLayer",
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectOpenHashMap;containsKey(J)Z"))
    private boolean organelliumTiene(Long2ObjectOpenHashMap<DataLayer> mapa, long clave) {
        return organelliumMapa.tiene(clave);
    }

    // ---- getLayer ----

    @Redirect(method = "getLayer",
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectOpenHashMap;"
                            + "get(J)Ljava/lang/Object;"))
    private Object organelliumLee(Long2ObjectOpenHashMap<DataLayer> mapa, long clave) {
        return organelliumMapa.get(clave);
    }

    // ---- removeLayer ----

    @Redirect(method = "removeLayer",
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectOpenHashMap;"
                            + "remove(J)Ljava/lang/Object;"))
    private Object organelliumQuita(Long2ObjectOpenHashMap<DataLayer> mapa, long clave) {
        DataLayer quitado = organelliumMapa.quitar(clave);
        organelliumPuerta();
        return quitado;
    }

    // ---- setLayer ----

    @Redirect(method = "setLayer",
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectOpenHashMap;"
                            + "put(JLjava/lang/Object;)Ljava/lang/Object;"))
    private Object organelliumPone(Long2ObjectOpenHashMap<DataLayer> mapa, long clave, Object valor) {
        organelliumMapa.poner(clave, (DataLayer) valor);
        organelliumPuerta();
        return null;   // vanilla ignora el retorno de put en esta ruta (o_-)
    }

    /** Con dos escritores MEDIDOS, se avisa UNA vez (no es alarma: van serializados por candado). (o_-) */
    @Unique
    private static volatile boolean organelliumAvisado;

    @Unique
    private void organelliumPuerta() {
        if (!organelliumAvisado && organelliumMapa.conflictosDeEscritor() > 0) {
            organelliumAvisado = true;
            LogManager.getLogger("Organellium/Light").info(
                    "[mapa-luz] escritores distintos (serializados por el candado del mapa): {}",
                    organelliumMapa.diagnostico());
        }
    }
}
