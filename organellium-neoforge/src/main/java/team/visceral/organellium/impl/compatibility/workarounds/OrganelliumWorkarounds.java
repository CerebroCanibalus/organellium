package team.visceral.organellium.impl.compatibility.workarounds;

import team.visceral.cytoplasm.compat.workarounds.Workarounds;
import team.visceral.organellium.impl.compatibility.environment.OSInfo;
import team.visceral.organellium.impl.compatibility.environment.probe.GraphicsAdapterInfo;
import team.visceral.organellium.impl.compatibility.environment.probe.GraphicsAdapterProbe;
import team.visceral.organellium.impl.compatibility.environment.probe.GraphicsAdapterVendor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static team.visceral.organellium.impl.Organellium.MODNAME;

/**
 * NeoForge-side workaround detector. The registry itself lives in Cytoplasm
 * ({@link team.visceral.cytoplasm.compat.workarounds.Workarounds}); this class supplies
 * the platform-specific {@link WorkaroundDetector} (oshi GPU probe, OS session type).
 */
// [DELTA] — F7: detector de plataforma → núcleo unificado en Cytoplasm.
public final class OrganelliumWorkarounds {
    private static final Logger LOGGER = LoggerFactory.getLogger(MODNAME + "-Workarounds");

    private OrganelliumWorkarounds() {
    }

    /**
     * Scans the system and applies any necessary workarounds in the shared registry.
     */
    public static void init() {
        Workarounds.init(OrganelliumWorkarounds::detect);

        var active = Workarounds.activeWorkarounds();
        if (!active.isEmpty()) {
            LOGGER.warn("Organellium has attempted to apply one or more workarounds to prevent crashes or other issues on your system: [{}]",
                    active.stream().map(Enum::name).collect(Collectors.joining(", ")));
            LOGGER.warn("This is not necessarily an issue, but it may result in certain features or optimizations being " +
                    "disabled. You can sometimes fix these issues by upgrading your graphics driver.");
        }
    }

    private static Set<Workarounds.Reference> detect() {
        var workarounds = EnumSet.noneOf(Workarounds.Reference.class);
        var operatingSystem = OSInfo.getOS();

        if (isUsingNvidiaGraphicsCard(operatingSystem, GraphicsAdapterProbe.getAdapters())) {
            workarounds.add(Workarounds.Reference.NVIDIA_THREADED_OPTIMIZATIONS);
        }

        if (operatingSystem == OSInfo.OS.LINUX) {
            var session = System.getenv("XDG_SESSION_TYPE");

            if (session == null) {
                LOGGER.warn("Unable to determine desktop session type because the environment variable XDG_SESSION_TYPE " +
                        "is not set! Your user session may not be configured correctly.");
            }

            if (Objects.equals(session, "wayland")) {
                // This will also apply under Xwayland, even though the problem does not happen there
                workarounds.add(Workarounds.Reference.NO_ERROR_CONTEXT_UNSUPPORTED);
            }
        }

        return workarounds;
    }

    private static boolean isUsingNvidiaGraphicsCard(OSInfo.OS operatingSystem, Collection<GraphicsAdapterInfo> adapters) {
        return (operatingSystem == OSInfo.OS.WINDOWS || operatingSystem == OSInfo.OS.LINUX) &&
                adapters.stream().anyMatch(adapter -> adapter.vendor() == GraphicsAdapterVendor.NVIDIA);
    }
}
