// [DELTA] LUMINA PERF (2026-12-21): DISTANCIA DE VISTA MAS ALLA DEL TOPE VANILLA (32 chunks).
//
// POR QUE EXISTE: el slider de vanilla es `OptionInstance.IntRange(2, 32)` y `OptionInstance.set`
// valida contra ese rango (un 48 se rechaza y vuelve al inicial). Nuestro motor (TAMIZ + LUMINA)
// esta hecho para "cantidad absurda de terreno" y quiere medirse a 48/64. La opcion del jugador
// (`organellium.render.distancia`, 0 = vanilla) se aplica por tick en `DistanciaVistaTick`; aqui
// vive la escritura directa del campo (AT sobre `OptionInstance.value`) y el aviso al servidor
// integrado/cliente (`broadcastOptions` manda ClientInformation.viewDistance = byte).
// El LADO SERVIDOR (clamp de ChunkMap y PlayerTicketTracker) lo sube VistaServidor + sus dos mixins.
// [DELTA] MERMA (2026-12-22): con la vista pedida > 32 el limite de 128 ya no viaja por la red:
// el cliente pide 128 para SU niebla/proyeccion y MERMA dibuja el terreno lejano desde el mismo
// generador; al servidor solo le llega el anillo cercano (`Merma.limitarServidor`). (o_-)
// ASCII puro. (o_-)
package team.visceral.organellium.render;

import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.render.merma.Merma;

public final class DistanciaVista {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium");

    /**
     * Tope propio = 128 con MERMA (el cliente lo usa para niebla/proyeccion; el anillo cercano del
     * servidor lo decide `Merma.cerca`). El tope de RED antiguo (sin MERMA) sigue siendo 125 por el
     * byte con signo y el centinela `(byte)(max+2)` del BFS; ver `VistaServidor.MAX`. (o_-)
     */
    public static final int MAX = Merma.VISTA_MAX;

    private static int ultimaAplicada = -1;
    private static Object ultimaConexion;

    private DistanciaVista() {
    }

    /**
     * Fuerza la distancia de vista del cliente. <= 32 va por el `set` normal (dispara el aviso de
     * vanilla); > 32 escribe el campo directo (pasa el validador del slider) y avisa al servidor. (o_-)
     */
    public static boolean forzar(Minecraft mc, int distancia) {
        if (mc == null || mc.options == null) {
            return false;
        }
        int v = Math.max(2, Math.min(MAX, distancia));
        // [DELTA] MERMA (2026-12-23) OPCIONES: MERMA solo se enciende en mundo local (servidor
        // integrado); en multijugador remoto manda el servidor. (o_-)
        Merma.actualizarSolicitada(v, mc.getSingleplayerServer() != null);
        OptionInstance<Integer> rd = mc.options.renderDistance();
        boolean cambiado = false;
        if (rd.get() != v) {
            cambiado = true;
            if (v <= 32) {
                rd.set(v);
            } else {
                rd.value = v;
                if (mc.levelRenderer != null) {
                    mc.levelRenderer.needsUpdate();
                }
            }
        }
        Object conexion = mc.getConnection();
        if (conexion != null && (cambiado || conexion != ultimaConexion)) {
            ultimaConexion = conexion;
            mc.options.broadcastOptions();
        }
        if (ultimaAplicada != v) {
            ultimaAplicada = v;
            LOGGER.info("[vista] distancia de vista forzada a {} chunks (vanilla tope 32, nuestro tope {})",
                    v, MAX);
        }
        return cambiado;
    }

    /** Lee `organellium.render.distancia` (0 = vanilla) y lo aplica si hace falta. (o_-) */
    public static void aplicarFlag(Minecraft mc) {
        if (mc == null || mc.getSingleplayerServer() == null) {
            // En un servidor remoto manda el servidor: la opcion del cliente se ignora. (o_-)
            return;
        }
        int v = team.visceral.organellium.glue.config.OrganelliumFlags
                .getInt("organellium.render.distancia", 0);
        if (v > Merma.VISTA_VANILLA) {
            forzar(mc, v);
        }
    }

    /**
     * [DELTA] MERMA (2026-12-23) OPCIONES: valor que ensena la "Distancia de vision" del menu.
     * Si hay horizonte guardado (>32) manda el; si no, la opcion vanilla. (o_-)
     */
    public static int vistaActual() {
        int f = team.visceral.organellium.glue.config.OrganelliumFlags
                .getInt("organellium.render.distancia", 0);
        if (f > Merma.VISTA_VANILLA) {
            return Math.min(MAX, f);
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                return Math.max(2, Math.min(MAX, mc.options.renderDistance().get()));
            }
        } catch (Throwable t) {
            // sin cliente (tests): valor neutro. (o_-)
        }
        return Merma.VISTA_VANILLA;
    }

    /**
     * [DELTA] MERMA (2026-12-23) OPCIONES: aplica la "Distancia de vision" del menu.
     * <= 32 va por la opcion vanilla y limpia el flag guardado; > 32 guarda el valor y fuerza la
     * vista con `forzar` (el deslizador de vanilla no pasa de 32). (o_-)
     */
    public static void aplicarDesdeMenu(int distancia) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.options == null) {
            return;
        }
        int v = Math.max(2, Math.min(MAX, distancia));
        if (v <= Merma.VISTA_VANILLA) {
            escribirFlag(0);
            mc.options.renderDistance().set(v);
            Merma.actualizarSolicitada(v, mc.getSingleplayerServer() != null);
        } else {
            escribirFlag(v);
            forzar(mc, v);
        }
        mc.options.broadcastOptions();
    }

    /** [DELTA] MERMA (2026-12-23): un preset de rendimiento manda; olvida el horizonte >32. (o_-) */
    public static void olvidarGuardado() {
        escribirFlag(0);
    }

    private static void escribirFlag(int valor) {
        try {
            team.visceral.organellium.glue.config.EngineAutoConfig.writeUserValue(
                    "organellium.render.distancia", Integer.toString(Math.max(0, valor)));
        } catch (Throwable t) {
            LOGGER.warn("[vista] no pude guardar organellium.render.distancia: {}", t.toString());
        }
    }
}
