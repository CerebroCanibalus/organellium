// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/gui/console/message/Message.java
// Organellium module: neoforge
package team.visceral.organellium.render.gui.console.message;

import net.minecraft.network.chat.Component;

public record Message(MessageLevel level, Component text, double duration) {

}
