// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// Enganches de ciclo de vida del frente ESTRUCTURAS. Todo cuelga de banderas: con las
// banderas apagadas este fichero solo escribe UNA linea de log al arrancar (L9: el valor
// de cada bandera tiene que estar en el log, si no el A/B es adivinacion). (^o^)
//
// `ServerStartedEvent` corre en el hilo del servidor, que es el unico sitio donde se
// puede llamar a `isStructureChunk` sin carreras y donde el `StructureTemplateManager`
// ya tiene el data pack cargado.
package team.visceral.organellium.worldgen.estructuras;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.Organellium;

@EventBusSubscriber(modid = Organellium.MODID, bus = EventBusSubscriber.Bus.GAME)
public final class EstructurasEventos {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Estructuras");

    private EstructurasEventos() {
    }

    @SubscribeEvent
    public static void alArrancar(ServerStartedEvent evento) {
        MinecraftServer servidor = evento.getServer();
        LOGGER.info("[estructuras] banderas: {}", EstructurasFlags.describe());

        if (EstructurasFlags.plantillasVram()) {
            PlantillasVRAM.subir(servidor);
        }

        ServerLevel mundo = servidor.overworld();
        if (mundo == null) {
            return;
        }

        if (EstructurasFlags.gpuStart() || EstructurasFlags.paridad()) {
            // Con `paridad` encendida el gate corre SIEMPRE, aunque `gpu.start` este apagado:
            // asi se puede comprobar la paridad del transporte sin encender el camino que
            // consume el producto. Es el orden que pide el diseno (medir antes de usar).
            EstructurasParidad.correr(mundo, EstructurasFlags.radioParidad());
        }

        if (EstructurasFlags.gpuRefs()) {
            LOGGER.info("[refs] indice listo: {}", EstructurasIndice.resumen(mundo));
        }
    }

    @SubscribeEvent
    public static void alParar(ServerStoppedEvent evento) {
        EstructurasIndice.limpiar();
        PlantillasVRAM.soltar();
    }
}