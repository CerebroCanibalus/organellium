// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/platform/windows/api/version/LanguageCodePage.java
// Organellium module: neoforge
package team.visceral.organellium.common.platform.windows.api.version;

import org.lwjgl.system.MemoryUtil;

public record LanguageCodePage(int languageId, int codePage) {
    static final int STRIDE = Integer.BYTES;

    static LanguageCodePage decode(long address) {
        var value = MemoryUtil.memGetInt(address);

        int languageId = value & 0xFFFF;
        int codePage = (value & 0xFFFF0000) >> 16;

        return new LanguageCodePage(languageId, codePage);
    }
}