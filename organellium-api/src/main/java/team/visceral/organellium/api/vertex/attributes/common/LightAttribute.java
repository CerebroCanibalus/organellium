// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/api/vertex/attributes/common/LightAttribute.java
// Organellium module: api
package team.visceral.organellium.api.vertex.attributes.common;

import org.lwjgl.system.MemoryUtil;

public class LightAttribute {
    public static void set(long ptr, int light) {
        MemoryUtil.memPutInt(ptr + 0, light);
    }

    public static int get(long ptr) {
        return MemoryUtil.memGetInt(ptr);
    }
}
