// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/api/vertex/attributes/common/NormalAttribute.java
// Organellium module: api
package team.visceral.organellium.api.vertex.attributes.common;

import org.lwjgl.system.MemoryUtil;

public class NormalAttribute {
    public static void set(long ptr, int normal) {
        MemoryUtil.memPutInt(ptr + 0, normal);
    }

    public static int get(long ptr) {
        return MemoryUtil.memGetInt(ptr);
    }
}
