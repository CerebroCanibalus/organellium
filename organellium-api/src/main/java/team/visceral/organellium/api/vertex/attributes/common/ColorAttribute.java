// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/api/vertex/attributes/common/ColorAttribute.java
// Organellium module: api
package team.visceral.organellium.api.vertex.attributes.common;

import org.lwjgl.system.MemoryUtil;

public class ColorAttribute {
    public static void set(long ptr, int color) {
        MemoryUtil.memPutInt(ptr + 0, color);
    }

    public static int get(long ptr) {
        return MemoryUtil.memGetInt(ptr);
    }
}
