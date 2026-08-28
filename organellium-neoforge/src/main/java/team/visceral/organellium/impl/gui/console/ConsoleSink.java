// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.gui.console;

import team.visceral.organellium.impl.gui.console.message.MessageLevel;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.NotNull;

public interface ConsoleSink {
    void logMessage(@NotNull MessageLevel level, @NotNull Component text, double duration);
}
