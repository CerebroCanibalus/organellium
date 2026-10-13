// [DELTA] Organellium (2026-10-13) - Module: neoforge (debug)
// Repro automatico de la banda naranja del atardecer. Con
// -Dorganellium.debug.sunsetShot=true, al entrar al mundo fija una serie de horas
// de atardecer en el servidor integrado y saca una captura por cada una en
// run/screenshots/sunset_<hora>.png (para ver el glow del Sol tal como lo dibuja
// el backend Vulkan, sin depender de que nadie apriete F2). Default OFF: no hace nada.
package team.visceral.organellium.impl.debug;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.server.MinecraftServer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import team.visceral.organellium.impl.Organellium;

@EventBusSubscriber(modid = Organellium.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.GAME)
public final class SunsetProbe {

    private static final Logger LOGGER = LogManager.getLogger("Organellium");
    private static final boolean ENABLED = Boolean.getBoolean("organellium.debug.sunsetShot");

    // 12000 = atardecer exacto; barre hacia la noche para agarrar el punto donde
    // la banda se queda fija.
    private static final long[] TIMES = {12000L, 12200L, 12400L, 12600L, 12800L, 13000L, 13200L};
    private static final int WORLD_SETTLE = 60;
    private static final int SHOT_SETTLE = 40;

    private static int index = -1;
    private static int settle;
    private static int loaded;
    private static boolean done;

    private SunsetProbe() {
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (!ENABLED) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        MinecraftServer server = mc.getSingleplayerServer();
        if (mc.level == null || mc.player == null || server == null) {
            loaded = 0;
            return;
        }

        if (++loaded < WORLD_SETTLE) {
            return;
        }

        if (done) {
            return;
        }

        if (index < 0) {
            index = 0;
            applyTime(server, index);
            settle = SHOT_SETTLE;
            LOGGER.info("[SunsetProbe] atardecer 0 (t={})", TIMES[0]);
            return;
        }

        if (settle > 0) {
            settle--;
            return;
        }

        String name = "sunset_" + TIMES[index] + ".png";
        Screenshot.grab(mc.gameDirectory, name, mc.getMainRenderTarget(), c -> {});
        LOGGER.info("[SunsetProbe] captura {}", name);

        index++;
        if (index >= TIMES.length) {
            done = true;
            LOGGER.info("[SunsetProbe] fin ({} capturas)", TIMES.length);
            return;
        }
        applyTime(server, index);
        settle = SHOT_SETTLE;
    }

    private static void applyTime(MinecraftServer server, int i) {
        long t = TIMES[i];
        server.execute(() -> server.overworld().setDayTime(t));
    }
}
